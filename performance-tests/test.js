import { sleep } from 'k6';
import execution from 'k6/execution';
import {
  usesSimulator, validateTarget, simulatorReady, login, inventory, prepareQuote, browse, account, cartWrite, current,
  purchase, racePurchase, duplicatePurchase, verifyInventoryAfterRace, journey,
} from './flows.js';

const scenario = __ENV.SCENARIO || 'baseline';
const fixture = JSON.parse(open(__ENV.FIXTURES_FILE || './results/fixtures.json'));
if (!['baseline', 'mixed', 'stress', 'concurrency'].includes(scenario)) throw new Error('Unknown SCENARIO.');
if (!usesSimulator && scenario === 'concurrency') {
  throw new Error('Concurrency requires the local Payment Simulator to complete checkout and verify inventory.');
}

function positiveInteger(value, fallback, name) {
  const result = Number(value ?? fallback);
  if (!Number.isSafeInteger(result) || result < 1) throw new Error(`${name} must be a positive integer.`);
  return result;
}

const raceStock = positiveInteger(fixture.raceProduct.stock, 5, 'fixture race stock');
const raceUsers = 2 * raceStock;
const vus = scenario === 'concurrency' ? raceUsers + 1
  : positiveInteger(__ENV.VUS, { baseline: 1, mixed: 50, stress: 200 }[scenario], 'VUS');
const duration = __ENV.DURATION || (scenario === 'stress' ? '2m' : '3m');
const ramp = __ENV.RAMP_DURATION || '30s';
const think = Number(__ENV.THINK_SECONDS ?? 1);
if (!Number.isFinite(think) || think < 0) throw new Error('THINK_SECONDS must be nonnegative.');

function stages(fractions) {
  const result = [];
  for (const fraction of fractions) {
    const target = Math.max(1, Math.ceil(vus * fraction));
    result.push({ duration: ramp, target, label: `ramp-${target}` }, { duration, target, label: `hold-${target}` });
  }
  result.push({ duration: ramp, target: 0, label: 'ramp-down' });
  return result;
}

const loadStages = ['mixed', 'stress'].includes(scenario)
  ? stages(scenario === 'mixed' ? [0.2, 0.4, 1] : [0.25, 0.5, 0.75, 1]) : [];

function durationMs(value) {
  const units = { ms: 1, s: 1000, m: 60000, h: 3600000 };
  const parts = [...value.matchAll(/(\d+(?:\.\d+)?)(ms|s|m|h)/g)];
  if (parts.map((part) => part[0]).join('') !== value) throw new Error('Use durations such as 30s or 2m30s.');
  return parts.reduce((sum, part) => sum + Number(part[1]) * units[part[2]], 0);
}

let elapsedEnd = 0;
const stageWindows = loadStages.map((stage) => ({ label: stage.label, end: elapsedEnd += durationMs(stage.duration) }));

function stageName() {
  const elapsed = Date.now() - execution.scenario.startTime;
  return stageWindows.find((stage) => elapsed < stage.end)?.label || 'drain';
}

const scenarios = scenario === 'baseline'
  ? { baseline: { executor: 'constant-vus', vus, duration, gracefulStop: '2m' } }
  : scenario === 'concurrency'
    ? {
      race: { executor: 'per-vu-iterations', vus: raceUsers, iterations: 1, maxDuration: '4m', exec: 'race' },
      replay: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '4m', exec: 'replay' },
    }
    : { shopping: { executor: 'ramping-vus', startVUs: 1,
      stages: loadStages.map(({ duration, target }) => ({ duration, target })),
      gracefulRampDown: '2m', gracefulStop: '2m' } };

const strict = scenario === 'baseline' || scenario === 'concurrency';
const thresholds = {
  'http_req_failed{phase:measure}': [strict ? 'rate==0' : 'rate<0.01'],
  'http_reqs{phase:measure}': ['count>0'],
  business_completed: [strict ? 'rate==1' : 'rate>=0.99'],
  business_successes: ['count>0'],
};
const journeys = usesSimulator
  ? ['browse', 'account', 'cart', 'purchase_success', 'purchase_failure', 'race', 'duplicate']
  : ['browse', 'account', 'cart', 'checkout_preview'];
for (const name of journeys) {
  thresholds[`http_reqs{phase:measure,journey:${name}}`] = ['count>=0'];
  thresholds[`business_successes{journey:${name}}`] = ['count>=0'];
  thresholds[`business_completed{journey:${name}}`] = ['rate>=0'];
}

// Local diagnostic limits come from the earlier k6 suite; formal targets come from docs/NFR.md.
const diagnostic = { categories: 350, catalog: 500, search: 500, product_detail: 1000, product_reviews: 1000,
  related: 600, cart: 1500, cart_summary: 1000, addresses: 1000, orders: 1500, cart_add: 1000, cart_update: 1000,
  preview: 1000, pay: 1000, checkout_current: 1200, poll_link: 1500, poll_outcome: 1500,
  payment_read: 1500, order_detail: 1500 };
const nfr = { categories: 100, catalog: 100, search: 100, product_detail: 100, product_reviews: 100,
  related: 100, cart: 120, cart_summary: 120, addresses: 120, orders: 120, preview: 300, pay: 300,
  checkout_current: 120, poll_link: 120, poll_outcome: 120, payment_read: 120, order_detail: 120 };

for (const [name, limit] of Object.entries(diagnostic)) {
  if (!usesSimulator && ['pay', 'poll_link', 'poll_outcome', 'payment_read', 'order_detail'].includes(name)) continue;
  // Empty submetrics are visible in the summary. Business counters independently require real completed journeys.
  thresholds[`api_latency{name:${name}}`] = [`p(95)<${__ENV.NFR_THRESHOLDS === '1' ? (nfr[name] || limit) : limit}`];
}
// Report simulator ACK and idempotent replay latency independently of the provider webhook NFR.
for (const name of usesSimulator ? ['simulator_confirm', 'confirm_replay', 'pay_duplicate'] : []) {
  thresholds[`api_latency{name:${name}}`] = ['p(95)>=0'];
}
for (const { label } of loadStages.filter((stage) => stage.label.startsWith('hold-'))) {
  thresholds[`http_reqs{phase:measure,stage:${label}}`] = ['count>0'];
  thresholds[`http_req_duration{phase:measure,stage:${label}}`] = ['p(95)>=0'];
  thresholds[`http_req_failed{phase:measure,stage:${label}}`] = [__ENV.NFR_THRESHOLDS === '1' ? 'rate<0.001' : 'rate<0.01'];
  thresholds[`business_completed{stage:${label}}`] = ['rate>=0.99'];
  if (usesSimulator) {
    thresholds[`checkout_link_ready{stage:${label}}`] = ['p(95)>=0'];
    thresholds[`checkout_outcome_visible{stage:${label}}`] = ['p(95)>=0'];
  }
  for (const name of usesSimulator ? ['product_detail', 'preview', 'pay'] : ['product_detail', 'preview']) {
    const limit = __ENV.NFR_THRESHOLDS === '1' ? nfr[name] : diagnostic[name];
    thresholds[`api_latency{name:${name},stage:${label}}`] = [`p(95)<${limit}`];
  }
}
if (!usesSimulator) {
  thresholds['business_successes{journey:checkout_preview}'] = ['count>0'];
  thresholds['business_completed{journey:checkout_preview}'] = [strict ? 'rate==1' : 'rate>=0.99'];
} else if (scenario === 'baseline') {
  thresholds['business_successes{journey:purchase_success}'] = ['count>0'];
  thresholds['business_successes{journey:purchase_failure}'] = ['count>0'];
} else if (scenario === 'concurrency') {
  thresholds.race_accepted = [`count==${raceStock}`];
  thresholds.race_rejected = [`count==${raceUsers - raceStock}`];
  thresholds['business_successes{journey:race}'] = [`count==${raceUsers}`];
  thresholds['business_successes{journey:duplicate}'] = ['count==1'];
} else {
  thresholds['business_successes{journey:purchase_success}'] = ['count>0'];
  thresholds['business_completed{journey:purchase_success}'] = ['rate>=0.99'];
}
if (__ENV.NFR_THRESHOLDS === '1') thresholds['http_req_failed{phase:measure}'] = ['rate<0.001'];

export const options = {
  scenarios, thresholds, setupTimeout: '10m', teardownTimeout: '2m',
  systemTags: ['status', 'method', 'name', 'scenario', 'expected_response', 'error_code'],
  summaryTrendStats: ['count', 'med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  validateTarget(fixture);
  if (fixture.environment === 'aws-test' && (scenario === 'stress' || vus > 50) && __ENV.ALLOW_AWS_STRESS !== '1') {
    throw new Error('AWS high-load runs require ALLOW_AWS_STRESS=1 after specific approval.');
  }
  if (!__ENV.TEST_PASSWORD || !Array.isArray(fixture.customers) || fixture.customers.length < vus
      || !fixture.products?.length || new Set(fixture.customers.map((customer) => customer.email)).size !== fixture.customers.length) {
    throw new Error(`Need TEST_PASSWORD, ${vus} distinct fixture customers and catalog products.`);
  }
  if (usesSimulator) simulatorReady();
  const customers = fixture.customers.slice(0, vus).map((customer) => ({ ...customer,
    token: login(customer.email, 'CUSTOMER', __ENV.TEST_PASSWORD) }));
  for (const customer of customers) {
    if (current(customer, 'setup') !== null) throw new Error('Fixture customer has a pending checkout. Resolve it on QA before rerunning.');
  }
  const data = { customers, products: fixture.products };
  if (usesSimulator && (scenario === 'concurrency' || (scenario === 'baseline' && vus === 1))) {
    data.sellerToken = login(fixture.sellerEmail, 'SELLER', __ENV.TEST_PASSWORD);
  }
  if (scenario === 'concurrency') {
    const stock = inventory(data.sellerToken, fixture.raceProduct, 'setup');
    const replay = inventory(data.sellerToken, fixture.replayProduct, 'setup');
    if (stock.availableQuantity !== raceStock || stock.reservedQuantity !== 0
        || replay.availableQuantity !== 1 || replay.reservedQuantity !== 0) {
      throw new Error('Concurrency requires fresh dedicated stock. Prepare a new fixture for a rerun.');
    }
    data.raceQuotes = customers.slice(0, raceUsers).map((customer) => prepareQuote(customer, fixture.raceProduct, 'BUY_NOW', 'setup'));
    data.replayQuote = prepareQuote(customers[raceUsers], fixture.replayProduct, 'BUY_NOW', 'setup');
    data.startAt = Date.now() + 3000;
  }
  console.log(`Scenario ${scenario}, max VUs ${vus}, fixture ${fixture.runId}; authenticated ${customers.length} test users.`);
  return data;
}

export default function (data) {
  const customer = data.customers[execution.vu.idInTest - 1];
  if (!customer) throw new Error('VU has no dedicated test customer.');
  const iteration = execution.scenario.iterationInTest;
  const product = data.products[iteration % data.products.length];
  if (scenario === 'baseline') {
    const step = execution.vu.iterationInScenario % (usesSimulator ? 6 : 4);
    if (step === 0) journey('browse', () => browse(product));
    else if (step === 1) journey('account', () => account(customer));
    else if (step === 2) journey('cart', () => cartWrite(customer, product));
    else if (!usesSimulator) journey('checkout_preview', () => prepareQuote(customer, product));
    else if (step === 3) journey('purchase_success', () => purchase(customer, product, 'CART', 'SUCCESS', data.sellerToken));
    else if (step === 4) journey('purchase_failure', () => purchase(customer, product, 'CART', 'FAILED', data.sellerToken));
    else journey('purchase_success', () => purchase(customer, product, 'BUY_NOW', 'SUCCESS', data.sellerToken));
  } else {
    // Initial journey mix. Multiplication by 37 permutes 0..99 to spread purchases over the run.
    // Actual request mix differs because a purchase performs several calls and polls.
    const pick = (iteration * 37) % 100;
    const stage = stageName();
    if (pick < 70) journey('browse', () => browse(product), stage);
    else if (pick < 85) journey('account', () => account(customer), stage);
    else if (pick < 95) journey('cart', () => cartWrite(customer, product), stage);
    else if (!usesSimulator) journey('checkout_preview', () => prepareQuote(customer, product), stage);
    else {
      const failed = Math.floor(iteration / 100) % 4 === 3 && pick === 99;
      journey(failed ? 'purchase_failure' : 'purchase_success', () => purchase(customer, product,
        pick % 2 === 0 ? 'CART' : 'BUY_NOW', failed ? 'FAILED' : 'SUCCESS'), stage);
    }
  }
  sleep(think);
}

export function race(data) {
  const index = execution.scenario.iterationInTest;
  sleep(Math.max(0, (data.startAt - Date.now()) / 1000));
  journey('race', () => racePurchase(data.customers[index], data.raceQuotes[index]));
}

export function replay(data) {
  sleep(Math.max(0, (data.startAt - Date.now()) / 1000));
  journey('duplicate', () => duplicatePurchase(data.customers[raceUsers], data.replayQuote));
}

export function teardown(data) {
  if (scenario === 'concurrency' && data?.sellerToken) {
    verifyInventoryAfterRace(data.sellerToken, fixture.raceProduct, fixture.replayProduct);
  }
}
