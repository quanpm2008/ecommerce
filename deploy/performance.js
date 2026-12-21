import http from 'k6/http';
import execution from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const base = (__ENV.PERF_BASE_URL || 'http://127.0.0.1:8081').replace(/\/+$/, '');
const profile = __ENV.PERF_PROFILE || 'smoke';
const flow = __ENV.PERF_FLOW || 'catalog';
const source = __ENV.PERF_CHECKOUT_SOURCE || 'both';
const missing = '00000000-0000-0000-0000-000000000000';
const api = '/api/v1';
const isObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value);
const nonNegativeInt = (value) => Number.isSafeInteger(value) && value >= 0;
const validCount = (value) => nonNegativeInt(value?.lineCount) && nonNegativeInt(value?.totalQuantity)
  && value.totalQuantity >= value.lineCount;
const page = (body) => Array.isArray(body?.data) && nonNegativeInt(body?.meta?.totalItems);

function previewCheck(source, selected) {
  return (body, fixtures) => {
    const data = body?.data;
    if (data?.source !== source || data.canPlaceOrder !== true || typeof data.quoteToken !== 'string' || !data.quoteToken
        || !data.defaultAddress?.addressId || data.issues?.length !== 0 || data.blockers?.length !== 0
        || !Array.isArray(data.orders) || !nonNegativeInt(data.shippingFeeVnd)) return false;
    const wanted = selected(fixtures);
    const seen = new Set();
    const sellers = new Set();
    let total = data.shippingFeeVnd;
    for (const order of data.orders) {
      const seller = order.seller?.sellerId;
      if (!seller || sellers.has(seller) || !order.items?.length) return false;
      sellers.add(seller);
      let subtotal = 0;
      for (const item of order.items) {
        if (seen.has(item.productId) || wanted[item.productId] !== item.quantity
            || !nonNegativeInt(item.unitPriceVnd) || item.unitPriceVnd === 0
            || item.lineTotalVnd !== item.quantity * item.unitPriceVnd) return false;
        seen.add(item.productId);
        subtotal += item.lineTotalVnd;
      }
      if (subtotal !== order.orderTotalVnd) return false;
      total += subtotal;
    }
    return seen.size === Object.keys(wanted).length && total === data.totalAmountVnd;
  };
}

const id = (value) => encodeURIComponent(value);
const get = (path, valid, p95, token) => ({ path, valid, p95, token });
const dataArray = (body) => Array.isArray(body?.data);
const dataObject = (body) => isObject(body?.data);
const cartPath = '/cart';
const previewPath = '/orders/checkout/preview';
const routes = {
  categories: get('/categories', (b) => dataArray(b) && b.data.length > 0, 350),
  catalog: get('/products?size=20', (b) => page(b) && b.data.length > 0, 500),
  search_hit: get((f) => '/products?size=20&q=' + id(f.search), (b) => page(b) && b.data.length > 0, 500),
  search_empty: get('/products?size=20&q=zz-perf-fixture-no-match-98b1', (b) => page(b) && b.data.length === 0, 500),
  product_detail: get((f) => '/products/' + id(f.product), (b, f) => b?.data?.productId === f.product
    && nonNegativeInt(b.data.availableQuantity) && b.data.priceVnd > 0 && Boolean(b.data.seller?.sellerId), 1000),
  product_reviews: get((f) => '/products/' + id(f.product) + '/reviews?size=10',
    (b) => page(b) && nonNegativeInt(b.summary?.ratingCount), 1000),
  related: get((f) => '/products/' + id(f.product) + '/related', dataArray, 600),
  provinces: get('/identity/regions/provinces', (b) => dataArray(b) && b.data.length > 0, 400),
  wards: get((f) => '/identity/regions/provinces/' + id(f.province) + '/wards', dataArray, 400),
  cart_summary: get('/cart/summary', (b) => validCount(b?.data), 1000, 'customer'),
  cart: get(cartPath, (b) => Array.isArray(b?.data?.groups) && validCount(b.data.summary), 1500, 'customer'),
  addresses: get('/identity/customers/me/addresses', dataArray, 1000, 'customer'),
  orders: get('/orders/me?size=20', page, 1500, 'customer'),
  unread: get('/notifications/me/unread-count', (b) => nonNegativeInt(b?.data?.unreadCount), 1000, 'customer'),
  checkout_current: get('/orders/checkout-sessions/current',
    (b) => b?.data === null || Boolean(b?.data?.checkoutSessionId), 1200, 'customer'),
  checkout_session: get((f) => '/orders/checkout-sessions/' + id(f.session),
    (b, f) => b?.data?.checkoutSessionId === f.session && typeof b.data.status === 'string', 1500, 'customer'),
  admin_orders: get('/orders/admin/orders?size=20', page, 1500, 'admin'),
  admin_order_stats: get((f) => '/orders/admin/stats?' + f.dates, (b) => isObject(b?.data?.countByStatus)
    && nonNegativeInt(b.data.overdueSellerCount) && nonNegativeInt(b.data.expiredCheckoutCount), 1500, 'admin'),
  admin_payment_summary: get((f) => '/payments/admin/summary?' + f.dates, dataObject, 1500, 'admin'),
  admin_finance_summary: get('/finance/admin/summary', dataObject, 1500, 'admin'),
  preview_buy_now: { ...get(previewPath, previewCheck('BUY_NOW', (f) => ({ [f.product]: 1 })), 1000, 'customer'),
    body: (f) => ({ source: 'BUY_NOW', buyNowItem: { productId: f.product, quantity: 1 } }) },
  preview_cart: { ...get(previewPath, previewCheck('CART', (f) => f.cartQuantities), 1000, 'customer'),
    body: (f) => ({ source: 'CART', cartItemIds: f.cartItemIds }) },
  product_not_found: { ...get('/products/' + missing, (b) => Boolean(b?.error?.code), 500), status: 404 },
  cart_unauthenticated: { ...get('/cart/summary', (b) => b?.error?.code === 'UNAUTHENTICATED', 500), status: 401 },
  invalid_preview: { ...get(previewPath, (b) => b?.error?.code === 'VALIDATION_ERROR', 700, 'customer'), status: 400,
    body: (f) => ({ source: 'BUY_NOW', buyNowItem: { productId: f.product, quantity: 0 } }) },
};

const catalog = ['categories', 'catalog', 'search_hit', 'product_detail', 'related', 'product_reviews', 'provinces', 'wards'];
const customer = ['cart_summary', 'cart', 'addresses', 'orders', 'unread', 'checkout_current'];
if (__ENV.PERF_CHECKOUT_SESSION_ID) customer.push('checkout_session');
const checkout = {
  both: ['preview_buy_now', 'preview_cart'], buy_now: ['preview_buy_now'], cart: ['preview_cart'],
}[source];
const admin = ['admin_orders', 'admin_order_stats', 'admin_payment_summary', 'admin_finance_summary'];
if (!checkout) throw new Error('PERF_CHECKOUT_SOURCE must be both, buy_now or cart');
const plans = {
  catalog,
  customer,
  checkout,
  admin,
  mixed: ['catalog', 'search_hit', 'product_detail', 'product_detail', 'related',
    'cart_summary', 'cart', 'unread', 'orders', ...checkout, ...customer.filter((name) => name === 'checkout_session')],
};
if (!Object.hasOwn(plans, flow)) throw new Error('PERF_FLOW must be catalog, customer, checkout, admin or mixed');
if (!['smoke', 'load', 'stress'].includes(profile)) throw new Error('PERF_PROFILE must be smoke, load or stress');
const fixedVus = __ENV.PERF_VUS !== undefined || profile === 'stress';
const cases = [...plans[flow]];
if (profile === 'smoke' && !fixedVus) {
  if (flow === 'catalog' || flow === 'mixed') cases.push('search_empty', 'product_not_found', 'cart_unauthenticated');
  if (flow === 'checkout' || flow === 'mixed') cases.push('invalid_preview');
}
const measured = [...new Set(cases)];
const previews = measured.filter((name) => name.startsWith('preview_'));
if (previews.length && !measured.includes('addresses')) measured.push('addresses');

const validLatency = new Trend('api_valid_duration', true);
const validSamples = new Counter('api_valid_samples');
const failures = new Rate('api_failed');
const serverErrors = new Counter('api_5xx');
const rateLimited = new Counter('api_429');
const transportErrors = new Counter('api_transport_errors');
const invalidBodies = new Counter('api_invalid_body');
const blocked = new Counter('checkout_blocked_200');
const checkoutPage = new Trend('checkout_page_ready', true);
const checkoutPageFailed = new Rate('checkout_page_failed');
const thresholds = { api_failed: ['rate==0'] };
for (const name of measured) {
  thresholds['api_failed{name:' + name + '}'] = [profile === 'smoke' ? 'rate==0' : 'rate<0.01'];
  thresholds['api_valid_duration{name:' + name + '}'] = [
    __ENV.PERF_STRICT_LATENCY === '1' ? 'p(95)<' + routes[name].p95 : 'p(95)<8000',
  ];
  thresholds['api_valid_samples{name:' + name + '}'] = ['count>0'];
}
if (profile === 'load') {
  thresholds.api_failed = ['rate<0.01'];
  thresholds.dropped_iterations = ['count==0'];
}
for (const name of previews) {
  thresholds['checkout_page_failed{name:' + name + '}'] = [profile === 'smoke' ? 'rate==0' : 'rate<0.01'];
  thresholds['checkout_page_ready{name:' + name + '}'] = [
    __ENV.PERF_STRICT_LATENCY === '1' ? 'p(95)<1500' : 'p(95)<8500',
  ];
}

function positiveInt(value, fallback, key) {
  const number = Number(value ?? fallback);
  if (!Number.isSafeInteger(number) || number < 1) throw new Error(key + ' must be a positive integer');
  return number;
}

const target = positiveInt(__ENV.PERF_RATE_PER_10S, 30, 'PERF_RATE_PER_10S');
const stage = __ENV.PERF_STAGE_DURATION || '60s';
const thinkTime = Number(__ENV.PERF_THINK_SECONDS ?? 1);
if (!Number.isFinite(thinkTime) || thinkTime < 0) throw new Error('PERF_THINK_SECONDS must be non-negative');
export const options = {
  discardResponseBodies: true,
  systemTags: ['status', 'method', 'name', 'scenario', 'expected_response', 'error_code'],
  summaryTrendStats: ['count', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds,
  scenarios: fixedVus
    ? { concurrent: { executor: 'constant-vus', vus: positiveInt(__ENV.PERF_VUS, 100, 'PERF_VUS'),
      duration: __ENV.PERF_DURATION || '60s', gracefulStop: '20s' } }
    : profile === 'smoke'
    ? { smoke: { executor: 'shared-iterations', vus: 1,
      iterations: positiveInt(__ENV.PERF_ITERATIONS, 3, 'PERF_ITERATIONS'), maxDuration: '10m' } }
    : { ramp: {
      executor: 'ramping-arrival-rate', timeUnit: '10s',
      startRate: 1, preAllocatedVUs: 12, maxVUs: 40, gracefulStop: '20s',
      stages: [
        { duration: stage, target: Math.max(1, Math.ceil(target / 3)) },
        { duration: stage, target: Math.max(1, Math.ceil(2 * target / 3)) },
        { duration: stage, target },
        { duration: stage, target },
        { duration: '15s', target: 0 },
      ],
    } },
};

function fixtureGet(path, run, token) {
  const headers = { 'X-Request-Id': run + '-setup' };
  if (token) headers.Authorization = 'Bearer ' + token;
  const result = http.get(base + api + path, { headers, responseType: 'text', timeout: '10s', redirects: 0, tags: { name: 'fixture' } });
  if (result.status !== 200) throw new Error('Fixture ' + path.split('?')[0] + ' returned HTTP ' + result.status);
  return result.json('data');
}

export function setup() {
  const run = 'perf-' + Date.now();
  const customerToken = __ENV.PERF_CUSTOMER_TOKEN;
  const adminToken = __ENV.PERF_ADMIN_TOKEN;
  const session = __ENV.PERF_CHECKOUT_SESSION_ID;
  if (measured.some((name) => routes[name].token === 'customer') && !customerToken) throw new Error('Set PERF_CUSTOMER_TOKEN');
  if (flow === 'admin' && !adminToken) throw new Error('Set PERF_ADMIN_TOKEN');
  const fixtures = { run, session };
  if (flow === 'catalog' || flow === 'mixed' || previews.includes('preview_buy_now')) {
    const products = fixtureGet('/products?size=20', run);
    const product = Array.isArray(products) && (__ENV.PERF_PRODUCT_ID
      ? products.find((p) => p.productId === __ENV.PERF_PRODUCT_ID)
      : products.find((p) => p.stockStatus === 'IN_STOCK') || products[0]);
    fixtures.product = __ENV.PERF_PRODUCT_ID || product?.productId;
    fixtures.search = __ENV.PERF_SEARCH_TERM || product?.productName;
    if (!fixtures.product) throw new Error('No product fixture. Set PERF_PRODUCT_ID.');
    if (measured.includes('search_hit') && !fixtures.search) throw new Error('Set PERF_SEARCH_TERM to a term with results.');
  }
  if (flow === 'catalog') {
    const provinces = fixtureGet('/identity/regions/provinces', run);
    fixtures.province = provinces?.[0]?.code;
    if (!fixtures.province) throw new Error('No province fixture');
  }
  if (previews.includes('preview_cart')) {
    const cart = fixtureGet(cartPath, run, customerToken);
    const lines = cart?.groups?.flatMap((group) => group.items).filter((item) => item.selectable);
    if (!lines?.length) throw new Error('Add a sellable, in-stock item to the test customer cart.');
    fixtures.cartItemIds = lines.map((item) => item.cartItemId);
    fixtures.cartQuantities = Object.fromEntries(lines.map((item) => [item.productId, item.quantity]));
  }
  if (flow === 'admin') {
    const date = (offset) => new Date(Date.now() + (7 * 3600 - offset * 86400) * 1000).toISOString().slice(0, 10);
    fixtures.dates = 'from=' + id(__ENV.PERF_FROM || date(6)) + '&to=' + id(__ENV.PERF_TO || date(0));
  }
  console.log('Run ' + run + ' | ' + profile + '/' + flow + ' | ' + cases.join(', '));
  return fixtures;
}

function request(name, fixtures, trace = name) {
  const route = routes[name];
  const token = route.token === 'customer' ? __ENV.PERF_CUSTOMER_TOKEN : route.token === 'admin' ? __ENV.PERF_ADMIN_TOKEN : null;
  const requestId = [fixtures.run, execution.scenario.iterationInTest, trace].join('-');
  const headers = { 'X-Request-Id': requestId };
  if (token) headers.Authorization = 'Bearer ' + token;
  if (route.body) headers['Content-Type'] = 'application/json';
  return {
    method: route.body ? 'POST' : 'GET',
    url: base + api + (typeof route.path === 'function' ? route.path(fixtures) : route.path),
    body: route.body ? JSON.stringify(route.body(fixtures)) : null,
    params: { headers, redirects: 0, responseType: 'text', timeout: '8s', tags: { name },
      responseCallback: http.expectedStatuses(route.status || 200) },
  };
}

const logged = new Set();
function verify(name, fixture, res, req) {
  const route = routes[name];
  const statusOk = res.status === (route.status || 200);
  let body;
  try { body = res.json(); } catch (_) { /* Invalid or empty JSON is a contract failure. */ }
  const blockedInPreview = name.startsWith('preview_') && res.status === 200 && body?.data?.canPlaceOrder === false;
  let contractOk = false;
  if (statusOk) {
    try { contractOk = route.valid(body, fixture); } catch (_) { /* Malformed nested data is also a contract failure. */ }
  }
  const ok = statusOk && contractOk;
  const tags = { name };
  failures.add(!ok, tags);
  serverErrors.add(Number(res.status >= 500), tags);
  rateLimited.add(Number(res.status === 429), tags);
  transportErrors.add(Number(res.status === 0), tags);
  invalidBodies.add(Number(statusOk && !contractOk && !blockedInPreview), tags);
  blocked.add(Number(blockedInPreview), tags);
  validSamples.add(Number(ok), tags);
  if (ok) validLatency.add(res.timings.duration, tags);
  check(res, { 'expected HTTP status': () => statusOk, 'response satisfies contract': () => ok }, tags);
  if (!ok) {
    const fault = blockedInPreview ? 'preview blocked' : statusOk ? 'invalid body' : 'unexpected status';
    const signature = name + ' ' + res.status + ' ' + fault;
    if (!logged.has(signature)) {
      logged.add(signature);
      console.warn(signature + ' requestId=' + req.params.headers['X-Request-Id']);
    }
  }
  return ok ? body : null;
}

function exercise(name, fixtures) {
  const req = request(name, fixtures);
  if (name.startsWith('preview_')) {
    // The frontend requests the quote and the address book together.
    const addresses = request('addresses', fixtures, name + '-addresses');
    const start = Date.now();
    const [previewRes, addressRes] = http.batch([req, addresses]);
    const elapsed = Date.now() - start;
    const preview = verify(name, fixtures, previewRes, req);
    const book = verify('addresses', fixtures, addressRes, addresses);
    const ok = Boolean(preview && book?.data.some((address) => address?.addressId === preview.data.defaultAddress.addressId));
    check(null, { 'preview default address exists in address book': () => ok }, { name });
    checkoutPageFailed.add(!ok, { name });
    if (ok) checkoutPage.add(elapsed, { name });
    return;
  }
  verify(name, fixtures, http.request(req.method, req.url, req.body, req.params), req);
}

export default function (fixtures) {
  if (profile === 'load' || fixedVus) {
    exercise(cases[execution.scenario.iterationInTest % cases.length], fixtures);
    if (fixedVus) sleep(thinkTime);
    return;
  }
  for (const name of new Set(cases)) {
    exercise(name, fixtures);
    sleep(0.3);
  }
}
