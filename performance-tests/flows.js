import http from 'k6/http';
import { check, sleep } from 'k6';
import execution from 'k6/execution';
import { Counter, Rate, Trend } from 'k6/metrics';

export const environment = __ENV.TEST_ENV || 'local';
const defaultBase = environment === 'aws-test' ? 'https://d3ovydgp2s4zbn.cloudfront.net' : '';
export const base = (__ENV.BASE_URL || defaultBase).replace(/\/+$/, '');
const defaultSimulator = environment === 'aws-test' ? base : '';
export const simulator = (__ENV.SIMULATOR_URL || defaultSimulator).replace(/\/+$/, '');
const runId = `perf-${Date.now()}`;
let activeJourney = 'preparation';
let activeStage = 'setup';
let requestSequence = 0;
export const latency = new Trend('api_latency', true);
export const loginLatency = new Trend('login_latency', true);
export const completed = new Rate('business_completed');
export const started = new Counter('business_started');
export const finished = new Counter('business_finished');
export const successes = new Counter('business_successes');
export const journeyDuration = new Trend('business_duration', true);
export const linkReady = new Trend('checkout_link_ready', true);
export const outcomeVisible = new Trend('checkout_outcome_visible', true);
export const raceAccepted = new Counter('race_accepted');
export const raceRejected = new Counter('race_rejected');

function requireCheck(label, condition, phase = 'measure') {
  if (!check(Boolean(condition), { [label]: (ok) => ok }, { phase })) throw new Error(label);
}

export function validateTarget(fixture) {
  const local = /^http:\/\/(?:localhost|127\.0\.0\.1):\d{1,5}$/;
  const remote = /^https:\/\/[A-Za-z0-9.-]+(?::\d{1,5})?$/;
  const validOrigin = environment === 'local' ? local : remote;
  if (!['local', 'aws-test'].includes(environment) || __ENV.ALLOW_TEST_WRITES !== '1'
      || !validOrigin.test(base) || !validOrigin.test(simulator)
      || (environment === 'local' && (base.endsWith(':8081') || base === simulator))
      || fixture.environment !== environment || fixture.baseUrl !== base || fixture.simulatorUrl !== simulator) {
    throw new Error('Use an authorized isolated QA target and a fixture manifest belonging to that exact target.');
  }
}

function request(name, method, path, { token, body, key, expected = [200], phase = 'measure', origin = base } = {}) {
  const requestId = `${runId}-${execution.vu.idInTest}-${name}-${++requestSequence}`;
  const headers = { Accept: 'application/json', 'X-Request-Id': requestId };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (key) headers['Idempotency-Key'] = key;
  return { method, url: origin + path, body: body === undefined ? null : JSON.stringify(body),
    params: { headers, tags: { name, phase, journey: activeJourney, stage: activeStage }, redirects: 0, timeout: '8s', responseCallback: http.expectedStatuses(...expected) },
    name, expected, phase, requestId };
}

function response(req, res) {
  if (req.phase === 'measure' && res.status >= 200 && res.status < 300) {
    latency.add(res.timings.duration, { name: req.name, stage: activeStage });
  }
  if (req.name === 'login' && res.status === 200) loginLatency.add(res.timings.duration);
  if (!req.expected.includes(res.status)) {
    console.warn(`${req.name} HTTP ${res.status} requestId=${req.requestId}`);
  }
  requireCheck(`${req.name}: expected HTTP status`, req.expected.includes(res.status), req.phase);
  let body;
  try { body = res.json(); } catch (_) { /* Check below records invalid JSON. */ }
  requireCheck(`${req.name}: JSON response`, body !== undefined && body !== null, req.phase);
  return { status: res.status, headers: res.headers, body, data: body.data };
}

export function call(name, method, path, options = {}) {
  const req = request(name, method, path, options);
  return response(req, http.request(req.method, req.url, req.body, req.params));
}

function batch(requests) {
  return http.batch(requests.map(({ method, url, body, params }) => ({ method, url, body, params })))
    .map((res, index) => response(requests[index], res));
}

const api = '/api/v1';
const validPage = (body) => Array.isArray(body?.data) && Number.isSafeInteger(body.meta?.totalItems);
const lines = (cart) => cart?.groups?.flatMap((group) => group.items || []);
const money = (value) => Number.isSafeInteger(value) && value >= 0;

export function login(email, accountType, password) {
  const data = call('login', 'POST', `${api}/identity/auth/login`, {
    body: { email, password, accountType }, phase: 'setup',
  }).data;
  requireCheck('login: access token', typeof data?.accessToken === 'string' && data.accessToken.length > 0, 'setup');
  sleep(Number(__ENV.AUTH_PAUSE_SECONDS || 0.15));
  return data.accessToken;
}

export function simulatorReady() {
  if (environment === 'local') {
    const res = call('simulator_health', 'GET', '/__sim/health', { phase: 'setup', origin: simulator });
    requireCheck('simulator: PostgreSQL QA is ready', res.body.status === 'UP' && res.body.storage === 'postgres', 'setup');
    return;
  }
  // Public CloudFront exposes only customer payment paths, not the simulator control API.
  const probe = http.get(`${simulator}/pay/perf-probe-${crypto.randomUUID()}`, {
    tags: { name: 'simulator_public_probe', phase: 'setup' }, redirects: 0, timeout: '8s',
    responseCallback: http.expectedStatuses(404),
  });
  requireCheck('simulator: public payment route renders the expected simulator page', probe.status === 404
    && String(probe.headers['Content-Type'] || '').includes('text/html')
    && typeof probe.body === 'string' && probe.body.includes('Không tìm thấy phiên thanh toán giả lập'), 'setup');
}

export function inventory(token, product, phase = 'verify') {
  const items = call('inventory', 'GET', `${api}/orders/seller/inventory?productIds=${product.id}`, { token, phase }).data;
  const item = items?.find((row) => row.productId === product.id);
  requireCheck('inventory: nonnegative and consistent', item && money(item.onHandQuantity) && money(item.reservedQuantity)
    && money(item.availableQuantity) && item.onHandQuantity === item.reservedQuantity + item.availableQuantity, phase);
  return item;
}

export function browse(product) {
  const categories = call('categories', 'GET', `${api}/categories`).data;
  requireCheck('categories: populated', Array.isArray(categories) && categories.length > 0);
  const catalog = call('catalog', 'GET', `${api}/products?size=20`).body;
  requireCheck('catalog: page', validPage(catalog) && catalog.data.length > 0);
  const search = call('search', 'GET', `${api}/products?size=20&q=${encodeURIComponent(product.name)}`).body;
  requireCheck('search: fixture found', validPage(search) && search.data.some((item) => item.productId === product.id));
  const detail = call('product_detail', 'GET', `${api}/products/${product.id}`).data;
  requireCheck('product detail: identity, price and stock', detail?.productId === product.id && money(detail.availableQuantity)
    && money(detail.priceVnd) && detail.priceVnd > 0 && Boolean(detail.seller?.sellerId));
  const reviews = call('product_reviews', 'GET', `${api}/products/${product.id}/reviews?size=10`).body;
  requireCheck('reviews: page and rating count', validPage(reviews) && money(reviews.summary?.ratingCount));
  const related = call('related', 'GET', `${api}/products/${product.id}/related`).data;
  requireCheck('related: array', Array.isArray(related));
}

function cartView(customer) {
  const cart = call('cart', 'GET', `${api}/cart`, { token: customer.token }).data;
  const items = lines(cart);
  requireCheck('cart: valid summary and items', Array.isArray(items) && cart.summary?.lineCount === items.length
    && cart.summary?.totalQuantity === items.reduce((total, item) => total + item.quantity, 0));
  return cart;
}

export function account(customer) {
  const cart = cartView(customer);
  const summary = call('cart_summary', 'GET', `${api}/cart/summary`, { token: customer.token }).data;
  requireCheck('cart summary: matches cart', summary?.lineCount === cart.summary.lineCount && summary?.totalQuantity === cart.summary.totalQuantity);
  const addresses = call('addresses', 'GET', `${api}/identity/customers/me/addresses`, { token: customer.token }).data;
  requireCheck('address: fixture owned by customer', addresses?.some((address) => address.addressId === customer.addressId));
  const orders = call('orders', 'GET', `${api}/orders/me?size=20`, { token: customer.token }).body;
  requireCheck('orders: page', validPage(orders));
}

function setCartQuantity(customer, product, quantity) {
  const existing = lines(cartView(customer)).find((item) => item.productId === product.id);
  let cart;
  if (existing) {
    cart = call('cart_update', 'PATCH', `${api}/cart/items/${existing.cartItemId}`, { token: customer.token, body: { quantity } }).data;
  } else {
    cart = call('cart_add', 'POST', `${api}/cart/items`, { token: customer.token, body: { productId: product.id, quantity } }).data;
  }
  const item = lines(cart)?.find((row) => row.productId === product.id);
  requireCheck('cart write: quantity and selectable', item?.quantity === quantity && item.selectable === true && Boolean(item.cartItemId));
  return item.cartItemId;
}

export function cartWrite(customer, product) {
  setCartQuantity(customer, product, 1);
  const lineId = setCartQuantity(customer, product, 2);
  const cart = cartView(customer);
  requireCheck('cart read after write', lines(cart).some((item) => item.cartItemId === lineId && item.quantity === 2));
}

export function current(customer, phase = 'measure') {
  return call('checkout_current', 'GET', `${api}/orders/checkout-sessions/current`, { token: customer.token, phase }).data;
}

export function prepareQuote(customer, product, source = 'BUY_NOW', phase = 'measure') {
  requireCheck('customer: no pending checkout', current(customer, phase) === null, phase);
  const lineId = source === 'CART' ? setCartQuantity(customer, product, 1) : null;
  const body = source === 'CART' ? { source, cartItemIds: [lineId] }
    : { source, buyNowItem: { productId: product.id, quantity: 1 } };
  const preview = call('preview', 'POST', `${api}/orders/checkout/preview`, { token: customer.token, body, phase }).data;
  const order = preview?.orders?.[0];
  const item = order?.items?.[0];
  requireCheck('preview: buyable fixture, valid address, quote and totals', preview?.canPlaceOrder === true
    && preview.isSimulated === true && preview.source === source && Boolean(preview.quoteToken)
    && preview.defaultAddress?.addressId === customer.addressId && preview.issues?.length === 0 && preview.blockers?.length === 0
    && preview.orders.length === 1 && order.items.length === 1 && Boolean(order.seller?.sellerId)
    && item.productId === product.id && item.quantity === 1 && money(item.unitPriceVnd) && item.unitPriceVnd > 0
    && item.lineTotalVnd === item.unitPriceVnd && order.orderTotalVnd === item.lineTotalVnd
    && money(preview.shippingFeeVnd) && preview.totalAmountVnd === order.orderTotalVnd + preview.shippingFeeVnd, phase);
  return { body: { quoteToken: preview.quoteToken, addressId: customer.addressId }, key: crypto.randomUUID(),
    source, amount: preview.totalAmountVnd, lineId };
}

export function pay(customer, quote, expected = [200, 202]) {
  return call('pay', 'POST', `${api}/orders/checkout/pay`, { token: customer.token, body: quote.body, key: quote.key, expected });
}

function verifyCreated(data, quote) {
  requireCheck('pay: new simulated checkout, amount and order', Boolean(data?.checkoutSessionId) && data.isSimulated === true
    && data.status === 'AWAITING_PAYMENT' && data.source === quote.source && data.totalAmountVnd === quote.amount
    && data.orders?.length === 1 && Boolean(data.orders[0].orderId) && data.orders[0].checkoutSessionId === data.checkoutSessionId);
}

function poll(name, customer, sessionId, ready) {
  const deadline = Date.now() + Number(__ENV.POLL_TIMEOUT_SECONDS || 45) * 1000;
  do {
    const data = call(name, 'GET', `${api}/orders/checkout-sessions/${sessionId}`, { token: customer.token }).data;
    requireCheck(`${name}: matching session`, data?.checkoutSessionId === sessionId);
    if (ready(data)) return data;
    if (data.status !== 'AWAITING_PAYMENT') break;
    sleep(2);
  } while (Date.now() < deadline);
  requireCheck(`${name}: expected state before deadline`, false);
}

export function finishPayment(customer, quote, created, payStarted, outcome, replay = false) {
  verifyCreated(created, quote);
  const sessionId = created.checkoutSessionId;
  const linked = created.paymentUrl ? created : poll('poll_link', customer, sessionId, (data) => Boolean(data.paymentUrl));
  linkReady.add(Date.now() - payStarted, { stage: activeStage, journey: activeJourney });
  const path = typeof linked.paymentUrl === 'string' && linked.paymentUrl.startsWith(simulator + '/pay/')
    ? linked.paymentUrl.slice(simulator.length) : '';
  requireCheck('payment link: exact authorized Simulator origin and path', linked.isSimulated === true && /^\/pay\/[\w-]+$/.test(path));
  const confirm = { origin: simulator, body: { status: outcome } };
  const confirmStarted = Date.now();
  const result = call('simulator_confirm', 'POST', path + '/confirm', confirm).body;
  requireCheck('simulator: confirmation recorded', result.status === outcome && Boolean(result.paymentId));
  const final = poll('poll_outcome', customer, sessionId, (data) => outcome === 'SUCCESS'
    ? data.status === 'PAID' : data.status === 'CLOSED' && data.closeReason === 'PAYMENT_FAILED');
  outcomeVisible.add(Date.now() - confirmStarted, { stage: activeStage, journey: activeJourney });
  requireCheck('checkout: terminal status and amount', final.paymentStatus === outcome && final.totalAmountVnd === quote.amount
    && final.paymentUrl == null && final.orders?.length === created.orders.length
    && final.orders[0].orderId === created.orders[0].orderId);
  const payment = call('payment_read', 'GET', `${api}/payments/by-checkout/${sessionId}`, { token: customer.token }).data;
  requireCheck('payment: same logical payment and amount', payment?.paymentId === result.paymentId
    && payment.checkoutSessionId === sessionId && payment.amountVnd === quote.amount
    && payment.status === outcome && payment.isSimulated === true);
  if (replay) {
    const repeat = call('confirm_replay', 'POST', path + '/confirm', confirm).body;
    requireCheck('simulator: repeated confirmation reuses payment', repeat.paymentId === result.paymentId && repeat.status === outcome && repeat.alreadyFinalized === true);
  }
  if (outcome === 'SUCCESS') {
    const order = call('order_detail', 'GET', `${api}/orders/me/${created.orders[0].orderId}`, { token: customer.token }).data;
    requireCheck('order: paid and associated with checkout', order?.orderId === created.orders[0].orderId
      && order.checkoutSessionId === sessionId && order.status === 'PAID' && order.totalAmountVnd === created.orders[0].totalAmountVnd);
  } else {
    requireCheck('order: payment failed', final.orders[0].status === 'PAYMENT_FAILED');
  }
  if (quote.lineId) {
    const deadline = Date.now() + 25000;
    do {
      const item = lines(cartView(customer)).find((row) => row.cartItemId === quote.lineId);
      if (outcome === 'SUCCESS' ? !item : item?.quantity === 1) return;
      sleep(2);
    } while (Date.now() < deadline);
    requireCheck('cart: purchased line removed or failed line retained', false);
  }
}

export function purchase(customer, product, source, outcome, sellerToken = null) {
  // Seller inventory comparison is exact only in the single-user baseline.
  const before = sellerToken ? inventory(sellerToken, product) : null;
  const quote = prepareQuote(customer, product, source);
  const payStarted = Date.now();
  const result = pay(customer, quote);
  finishPayment(customer, quote, result.data, payStarted, outcome);
  if (before) {
    const after = inventory(sellerToken, product);
    requireCheck('baseline: correct stock consumption/release', after.onHandQuantity === before.onHandQuantity - (outcome === 'SUCCESS' ? 1 : 0)
      && after.reservedQuantity === before.reservedQuantity && after.availableQuantity === before.availableQuantity - (outcome === 'SUCCESS' ? 1 : 0));
  }
}

export function racePurchase(customer, quote) {
  const start = Date.now();
  const res = pay(customer, quote, [200, 202, 409]);
  if (res.status === 409) {
    requireCheck('race loser: expected stock conflict', res.body.error?.code === 'CHECKOUT_ITEMS_INVALID');
    requireCheck('race loser: no checkout', current(customer) === null);
    raceRejected.add(1);
    return;
  }
  raceAccepted.add(1);
  finishPayment(customer, quote, res.data, start, 'SUCCESS');
}

export function duplicatePurchase(customer, quote) {
  const start = Date.now();
  const req = () => request('pay_duplicate', 'POST', `${api}/orders/checkout/pay`, {
    token: customer.token, body: quote.body, key: quote.key, expected: [200, 202],
  });
  const [first, second] = batch([req(), req()]);
  requireCheck('duplicate Pay: single checkout and explicit replay', Boolean(first.data?.checkoutSessionId)
    && second.data?.checkoutSessionId === first.data.checkoutSessionId
    && (first.headers['Idempotent-Replayed'] === 'true' || second.headers['Idempotent-Replayed'] === 'true'));
  const conflict = call('pay_conflict', 'POST', `${api}/orders/checkout/pay`, { token: customer.token, key: quote.key,
    body: { ...quote.body, addressId: crypto.randomUUID() }, expected: [409] });
  requireCheck('changed payload: idempotency conflict', conflict.body.error?.code === 'IDEMPOTENCY_KEY_REUSED');
  finishPayment(customer, quote, first.data, start, 'SUCCESS', true);
}

export function journey(name, action, stage = 'steady') {
  const tags = { journey: name, stage };
  const start = Date.now();
  activeJourney = name;
  activeStage = stage;
  started.add(1, tags);
  let ok = false;
  try {
    action();
    successes.add(1, tags);
    ok = true;
  } catch (error) {
    console.warn(`journey=${name} failed: ${error.message}`);
  } finally {
    completed.add(ok, tags);
    finished.add(1, tags);
    journeyDuration.add(Date.now() - start, tags);
    activeJourney = 'preparation';
    activeStage = 'setup';
  }
}

export function verifyInventoryAfterRace(token, raceProduct, replayProduct) {
  const race = inventory(token, raceProduct);
  const replay = inventory(token, replayProduct);
  requireCheck('race: all stock sold once, no residual hold', race.onHandQuantity === 0 && race.reservedQuantity === 0 && race.availableQuantity === 0, 'verify');
  requireCheck('idempotency: exactly one item sold', replay.onHandQuantity === 0 && replay.reservedQuantity === 0 && replay.availableQuantity === 0, 'verify');
}
