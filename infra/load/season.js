// Load test for the season peak (build plan Stage 11: December, 3× the expected peak). k6 script.
//
//   docker run --rm -i --network host -e BASE_URL=https://staging.nela-app.de -e VUS=150 grafana/k6:1.3.0 run - < infra/load/season.js
//
// Expected peak (docs/beta/README.md): 50 landlords working at the same time in January; 3× = 150
// virtual users. Each one signs up once (mail verification is skipped with a pre-verified test
// account pool on staging: LOAD_ACCOUNTS="email1:pw1,email2:pw2,..."), then repeats what landlords do
// most: open the review (calculation), change a cost (autosave) and look at the statements.
//
// Thresholds follow NF-08: calculation p95 < 3 s, every request p95 < 1.5 s, errors < 1 %.
import http from "k6/http";
import { check, sleep } from "k6";
import { Trend } from "k6/metrics";

const BASE = __ENV.BASE_URL || "http://localhost:3100";
const VUS = Number(__ENV.VUS || 10);
const calculation = new Trend("nela_calculation_duration", true);

export const options = {
  // Keep the signed-in session between iterations, as a landlord keeps their browser open.
  noCookiesReset: true,
  scenarios: {
    season: {
      executor: "ramping-vus",
      startVUs: 0,
      stages: [
        { duration: __ENV.RAMP || "2m", target: VUS },
        { duration: __ENV.HOLD || "10m", target: VUS },
        { duration: "1m", target: 0 },
      ],
      gracefulRampDown: "30s",
    },
  },
  thresholds: {
    http_req_failed: ["rate<0.01"],
    http_req_duration: ["p(95)<1500"],
    nela_calculation_duration: ["p(95)<3000"],
  },
};

const accounts = (__ENV.LOAD_ACCOUNTS || "").split(",").filter(Boolean).map((a) => a.split(":"));

function xsrf(jar) {
  const cookies = jar.cookiesForURL(`${BASE}/api/v1/`);
  return cookies["XSRF-TOKEN"] ? decodeURIComponent(cookies["XSRF-TOKEN"][0]) : "";
}

function headers(jar, extra = {}) {
  return { headers: { "Content-Type": "application/json", "X-XSRF-TOKEN": xsrf(jar), "X-Forwarded-For": `10.77.${__VU % 250}.${(__VU >> 8) + 1}`, ...extra } };
}

function uuid() {
  return "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    return (c === "x" ? r : (r & 0x3) | 0x8).toString(16);
  });
}

// One house per virtual user: 3 units, 3 tenancies, a period with 6 costs.
export function setup() {
  return { started: new Date().toISOString() };
}

const state = {};

function prepare(jar) {
  const [email, password] = accounts[(__VU - 1) % accounts.length] || [];
  if (!email) throw new Error("set LOAD_ACCOUNTS to pre-verified test accounts (email:password,...)");
  http.get(`${BASE}/api/v1/auth/session`, headers(jar));
  const login = http.post(`${BASE}/api/v1/auth/login`, JSON.stringify({ email, password }), headers(jar));
  check(login, { "signed in": (r) => r.status === 200 });
  const create = (path, body) => http.post(`${BASE}/api/v1${path}`, JSON.stringify(body), headers(jar, { "Idempotency-Key": uuid() })).json();
  const property = create("/properties", { street: `Lastweg ${__VU}`, postalCode: "04109", city: "Leipzig", totalLivingArea: "210.00" });
  for (const [name, area] of [["EG", "72.00"], ["OG", "58.00"], ["DG", "80.00"]]) {
    const unit = create(`/properties/${property.id}/units`, { name, livingArea: area, occupants: 2 });
    create(`/units/${unit.id}/tenancies`, { tenantNames: [`Mieter ${name}`], startDate: "2025-01-01", prepayments: [{ validFrom: "2025-01-01", operatingCosts: "100.00", heating: "80.00" }] });
  }
  const period = create(`/properties/${property.id}/periods`, { dateFrom: "2026-01-01", dateTo: "2026-12-31" });
  const costs = [];
  for (const [category, amount] of [["GRUNDSTEUER", "900.00"], ["WASSERVERSORGUNG", "1240.00"], ["VERSICHERUNG", "630.00"], ["GARTENPFLEGE", "420.00"], ["BELEUCHTUNG", "120.00"], ["HAUSWART", "980.00"]]) {
    costs.push(create(`/periods/${period.id}/costs`, { category, description: category, amount, passableAmount: amount, labourAmount: "0.00", key: { type: "LIVING_AREA" } }));
  }
  state.period = period.id;
  state.costs = costs;
}

export default function () {
  const jar = http.cookieJar();
  if (!state.period) prepare(jar);

  const calc = http.get(`${BASE}/api/v1/periods/${state.period}/calculation`, headers(jar));
  calculation.add(calc.timings.duration);
  check(calc, { "calculation 200": (r) => r.status === 200 });
  sleep(2 + Math.random() * 3);

  // Autosave of one cost with a new amount (cache miss on the next calculation).
  const cost = state.costs[Math.floor(Math.random() * state.costs.length)];
  const current = http.get(`${BASE}/api/v1/costs/${cost.id}`, headers(jar));
  const amount = (100 + Math.floor(Math.random() * 2000)).toFixed(2);
  const body = { category: cost.category, description: cost.description, amount, passableAmount: amount, labourAmount: "0.00", key: { type: "LIVING_AREA" } };
  const saved = http.patch(`${BASE}/api/v1/costs/${cost.id}`, JSON.stringify(body), headers(jar, { "If-Match": current.headers.Etag || current.headers.ETag || "" }));
  check(saved, { "autosave 200": (r) => r.status === 200 });
  sleep(1 + Math.random() * 2);

  check(http.get(`${BASE}/api/v1/periods/${state.period}/costs`, headers(jar)), { "costs 200": (r) => r.status === 200 });
  sleep(3 + Math.random() * 4);
}
