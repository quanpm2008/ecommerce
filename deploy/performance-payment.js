import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import { Trend } from 'k6/metrics';

const origin = (value) => value?.replace(/\/$/, '');
const gateway = origin(__ENV.PERF_QA_GATEWAY);
const simulator = origin(__ENV.PERF_QA_SIMULATOR);
const bearer = __ENV.PERF_CUSTOMER_TOKEN;
const outcome = __ENV.PERF_PAYMENT_OUTCOME || 'SUCCESS';
const source = __ENV.PERF_CHECKOUT_SOURCE || 'buy_now';
const local = /^http:\/\/(?:localhost|127\.0\.0\.1):\d{1,5}$/;
const run = 'perf-pay-' + Date.now();
const linkDelay = new Trend('checkout_link_ready', true);
const outcomeDelay = new Trend('checkout_outcome_visible', true);

export const options = {
  scenarios: { purchase: { executor: 'shared-iterations', vus: 1, iterations: 1, maxDuration: '4m' } },
  thresholds: { checks: ['rate==1'], http_req_failed: ['rate==0'] },
  summaryTrendStats: ['count', 'min', 'max'],
};

function requireStep(label, condition) {
  if (!check(condition, { [label]: (passed) => passed })) fail(label);
}

function call(name, base, path, { body, key, auth = true, statuses = [200] } = {}) {
  const requestId = run + '-' + name + '-' + Date.now();
  const headers = { 'X-Request-Id': requestId, Accept: 'application/json' };
  if (auth) headers.Authorization = 'Bearer ' + bearer;
  if (body) headers['Content-Type'] = 'application/json';
  if (key) headers['Idempotency-Key'] = key;
  const res = http.request(body ? 'POST' : 'GET', base + path, body ? JSON.stringify(body) : null, {
    headers, tags: { name }, redirects: 0, timeout: '12s', responseCallback: http.expectedStatuses(...statuses),
  });
  console.log(name + ' HTTP ' + res.status + ' ' + Math.round(res.timings.duration) + 'ms requestId=' + requestId);
  requireStep(name + ' HTTP hợp lệ', statuses.includes(res.status));
  return res;
}

function poll(sessionId, name, ready) {
  const deadline = Date.now() + 45000;
  do {
    const session = call(name, gateway, '/api/v1/orders/checkout-sessions/' + sessionId).json('data');
    requireStep('Poll trả đúng phiên', session?.checkoutSessionId === sessionId);
    if (ready(session)) return session;
    if (session.status !== 'AWAITING_PAYMENT') break;
    sleep(2);
  } while (Date.now() < deadline);
  requireStep(name + ' đạt trạng thái kỳ vọng trong thời gian chờ', false);
}

export function setup() {
  if (__ENV.PERF_ALLOW_QA_WRITES !== '1' || !local.test(gateway) || gateway.endsWith(':8081')
      || !local.test(simulator) || gateway === simulator || !bearer) {
    throw new Error('Cần Gateway QA loopback trên cổng riêng, Simulator QA, token QA và PERF_ALLOW_QA_WRITES=1.');
  }
  const product = __ENV.PERF_PRODUCT_ID;
  const lines = (__ENV.PERF_CART_ITEM_IDS || '').split(',').map((id) => id.trim()).filter(Boolean);
  if (!['SUCCESS', 'FAILED'].includes(outcome) || !['buy_now', 'cart'].includes(source)
      || (source === 'buy_now' ? !product : lines.length === 0)) {
    throw new Error('Chọn SUCCESS hoặc FAILED và truyền PERF_PRODUCT_ID (buy_now) hoặc PERF_CART_ITEM_IDS (cart).');
  }
  return { product, lines };
}

export default function ({ product, lines }) {
  const health = call('simulator_health', simulator, '/__sim/health', { auth: false });
  requireStep('Simulator QA sẵn sàng', health.json('status') === 'UP');
  const current = call('current_checkout', gateway, '/api/v1/orders/checkout-sessions/current');
  requireStep('Tài khoản QA chưa có phiên chờ', current.json('data') === null);
  const body = source === 'cart' ? { source: 'CART', cartItemIds: lines }
    : { source: 'BUY_NOW', buyNowItem: { productId: product, quantity: 1 } };
  const preview = call('preview', gateway, '/api/v1/orders/checkout/preview', { body }).json('data');
  requireStep('Preview có quote, địa chỉ, Seller và tổng tiền', preview?.canPlaceOrder === true
    && Boolean(preview.quoteToken && preview.defaultAddress?.addressId && preview.orders?.length)
    && preview.totalAmountVnd > 0);
  const payOptions = {
    body: { quoteToken: preview.quoteToken, addressId: preview.defaultAddress.addressId },
    key: crypto.randomUUID(), statuses: [200, 202],
  };
  console.log('run=' + run + ' idempotencyKey=' + payOptions.key);
  const payStarted = Date.now();
  const created = call('pay', gateway, '/api/v1/orders/checkout/pay', payOptions).json('data');
  requireStep('Pay tạo đúng phiên và số tiền', Boolean(created?.checkoutSessionId) && created.isSimulated === true
    && created.status === 'AWAITING_PAYMENT' && created.totalAmountVnd === preview.totalAmountVnd
    && created.orders?.length === preview.orders.length);
  const sessionId = encodeURIComponent(created.checkoutSessionId);
  const linked = created.paymentUrl ? created
    : poll(sessionId, 'poll_link', (session) => Boolean(session.paymentUrl));
  linkDelay.add(Date.now() - payStarted);
  const payPage = linked.paymentUrl.startsWith(simulator + '/pay/') && linked.paymentUrl.slice(simulator.length);
  requireStep('Link thuộc Simulator QA đã khai báo', typeof payPage === 'string' && /^\/pay\/[\w-]+$/.test(payPage));
  const replay = call('pay_replay', gateway, '/api/v1/orders/checkout/pay', payOptions);
  requireStep('Gửi lại Pay trả đúng phiên cũ', replay.json('data.checkoutSessionId') === created.checkoutSessionId
    && replay.headers['Idempotent-Replayed'] === 'true');
  const confirmOptions = { body: { status: outcome }, auth: false };
  const confirmedAt = Date.now();
  const confirmed = call('confirm', simulator, payPage + '/confirm', confirmOptions).json();
  requireStep('Simulator ghi đúng kết quả', confirmed?.status === outcome && Boolean(confirmed.paymentId));
  const final = poll(sessionId, 'poll_outcome', (session) => outcome === 'SUCCESS'
    ? session.status === 'PAID' : session.status === 'CLOSED' && session.closeReason === 'PAYMENT_FAILED');
  outcomeDelay.add(Date.now() - confirmedAt);
  requireStep('Kết quả không còn link và giữ đúng số tiền', final.paymentUrl == null
    && final.totalAmountVnd === created.totalAmountVnd && final.paymentStatus === outcome);
  const repeated = call('confirm_replay', simulator, payPage + '/confirm', confirmOptions).json();
  requireStep('Xác nhận lại giữ cùng giao dịch', repeated?.paymentId === confirmed.paymentId
    && repeated.status === outcome && repeated.alreadyFinalized === true);
}
