import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Rate } from 'k6/metrics';

const routes = [
  ['categories', '/api/v1/categories'],
  ['catalog', '/api/v1/products?size=20'],
  ['search_no_match', '/api/v1/products?q=qa-latency-no-match&size=20'],
  ['provinces', '/api/v1/identity/regions/provinces'],
  ['wards', '/api/v1/identity/regions/provinces/{province}/wards'],
  ['detail', '/api/v1/products/{product}'],
  ['related', '/api/v1/products/{product}/related'],
];
const metrics = Object.fromEntries(routes.map(([name]) => [name, new Trend('route_' + name + '_ms', true)]));
const failures = new Rate('smoke_failure_rate');
const base = 'http://127.0.0.1:8081';
export const options = {
  vus: 1,
  iterations: 15,
  summaryTrendStats: ['count', 'med', 'p(95)', 'max'],
  thresholds: { smoke_failure_rate: ['rate==0'] },
};
export function setup() {
  const products = http.get(base + routes[1][1]);
  const provinces = http.get(base + routes[3][1]);
  if (products.status !== 200 || provinces.status !== 200) throw new Error('Gateway catalog or provinces is unavailable');
  const product = products.json('data.0.productId');
  const province = provinces.json('data.0.code');
  if (!product || !province) throw new Error('Public catalog or geography fixture is missing');
  return { product, province };
}
export default function (data) {
  for (const [name, route] of routes) {
    const path = route.replace('{product}', data.product).replace('{province}', data.province);
    const res = http.get(base + path, { tags: { name }, headers: { 'X-Request-Id': 'perf-smoke-' + __ITER + '-' + name }, timeout: '8s' });
    const ok = check(res, { 'HTTP 200': (r) => r.status === 200 });
    failures.add(!ok);
    if (ok && __ITER > 1) metrics[name].add(res.timings.duration);
    sleep(0.35);
  }
}
