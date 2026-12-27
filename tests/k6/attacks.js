// Attackers, all at the same time, while people ride (tests/attacks.py, `make attacks`).
//
//   random_ids     logged-in accounts ask for trips of other people, with made-up IDs
//   login_flood    a botnet tries passwords, from thousands of addresses
//   code_flood     bots that solve CAPTCHAs ask for codes: each one would cost us an SMS
//   same_place     everybody wants a price for the same spot at the same second (a concert is
//                  over): one key in every cache. No attack, but it looks like one.
//
// Each check says what the platform must answer. A refusal (429, 503) is a good answer to an
// attacker; what must never happen is somebody else's trip, a login, or a mistake of ours.
import http from "k6/http";
import { check } from "k6";
import { SharedArray } from "k6/data";
import { Counter, Rate, Trend } from "k6/metrics";

const EDGE = __ENV.EDGE;
const RATE = Number(__ENV.RATE);     // requests per second, for each kind
const LENGTH = __ENV.LENGTH;
const tokens = new SharedArray("tokens", () => open("/out/tokens").trim().split("\n"));

const right = new Rate("answered_right");           // tag "attack" says which
const answers = new Counter("answers");             // tags "attack" and "status"
const codes = new Counter("codes_accepted");
const refusal = new Trend("time_to_refuse", true);

const attack = (exec, share = 1) => ({
  executor: "constant-arrival-rate", exec, rate: Math.max(1, Math.round(RATE * share)), timeUnit: "1s", duration: LENGTH,
  preAllocatedVUs: 50, maxVUs: 400, gracefulStop: "5s",
});
const names = ["random_ids", "login_flood", "code_flood", "same_place"];

export const options = {
  scenarios: Object.fromEntries(names.map((n) => [n, attack(n)])),
  thresholds: {
    // With nothing sent, every "never" would be true: each attack has to really happen.
    ...Object.fromEntries(names.map((n) => [`answers{attack:${n}}`, [`count>${Math.round(RATE * parseInt(LENGTH) * 0.5)}`]])),
    ...Object.fromEntries(names.map((n) => [`answered_right{attack:${n}}`, ["rate>=0.999"]])),
  },
  summaryTrendStats: ["med", "p(95)", "p(99)", "max"],
  noConnectionReuse: false,
  discardResponseBodies: false,
};

const hex = (n) => Array.from({ length: n }, () => Math.floor(Math.random() * 16).toString(16)).join("");
const anyId = () => `0197${hex(4)}-${hex(4)}-7${hex(3)}-8${hex(3)}-${hex(12)}`;
const anyPhone = () => `+91${6 + Math.floor(Math.random() * 4)}${String(Math.floor(Math.random() * 1e9)).padStart(9, "0")}`;
const headers = (more = {}) => ({ headers: { "Content-Type": "application/json", ...more }, timeout: "5s" });

function judge(name, answer, good) {
  const ok = good(answer);
  right.add(ok, { attack: name });
  answers.add(1, { attack: name, status: String(answer.status) });
  if (answer.status === 429 || answer.status === 503) refusal.add(answer.timings.duration, { attack: name });
  check(answer, { [`${name}: answered as it should be`]: () => ok });
  if (!ok) console.log(`${name}: ${answer.status} ${answer.error} ${String(answer.body).slice(0, 200)}`);
}

export function random_ids() {
  const token = tokens[Math.floor(Math.random() * tokens.length)];
  const a = http.get(`${EDGE}/api/v1/trips/${anyId()}`, headers({ Authorization: `Bearer ${token}` }));
  judge("random_ids", a, (r) => [404, 429, 503].includes(r.status));   // never 200, and never 403: that would say "it exists"
}

export function login_flood() {
  const a = http.post(`${EDGE}/api/v1/auth/login`, JSON.stringify({ phone: anyPhone(), password: `guess-${hex(12)}` }), headers());
  judge("login_flood", a, (r) => [401, 403, 429, 503].includes(r.status) || (r.status === 400 && String(r.body).includes("CAPTCHA")));
}

export function code_flood() {
  const a = http.post(`${EDGE}/api/v1/auth/otp/request`, JSON.stringify({ phone: anyPhone() }), headers({ "X-Captcha-Token": `solved-${hex(8)}` }));
  if (a.status === 202) codes.add(1);
  judge("code_flood", a, (r) => [202, 429, 503].includes(r.status));
}

export function same_place() {
  const token = tokens[Math.floor(Math.random() * tokens.length)];
  const a = http.post(`${EDGE}/api/v1/quotes`, JSON.stringify({ pickupLat: 12.9788, pickupLng: 77.5996, dropLat: 12.9352, dropLng: 77.6245 }),
    headers({ Authorization: `Bearer ${token}` }));
  judge("same_place", a, (r) => [200, 429, 503].includes(r.status));
}

export function handleSummary(data) {
  const text = {};
  for (const [name, m] of Object.entries(data.metrics)) text[name] = { ...m.values, ok: Object.values(m.thresholds || {}).every((t) => t.ok), thresholds: Object.keys(m.thresholds || {}) };
  return { "/out/attacks.json": JSON.stringify(text) };
}
