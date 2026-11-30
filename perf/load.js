// The k6 load script of perf/run.sh (issue #33): PE-page, any page in at most 2 s at the 95th
// percentile with 50 concurrent users, and PE-shortlist, a Shortlist against 500 Members in at most
// 3 s. Runs in the grafana/k6 image against the data perf/generate.mjs made, whose fixture it reads.
//
// Scenarios:
//   load              VUS virtual users, each signed in as a different Team's Manager, ramp up over
//                     1 min, hold for STEADY, ramp down; each loops through a Manager's session.
//   shortlist_quiet   after the load, one user builds a Shortlist of the broad skill 20 times.
// The Managers of the first 10 generated Teams also open their own Pending Request's Shortlist in
// every loop, which times PE-shortlist under load (shortlist_loaded).
//
// Environment: BASE_URL, FIXTURE, SUMMARY (where to write the summary JSON), VUS, STEADY.

import http from 'k6/http';
import { check, sleep } from 'k6';
import exec from 'k6/execution';
import { Trend } from 'k6/metrics';

// The dashboard page as a whole: from sending its six queries at once to the last answer.
const dashboardPage = new Trend('dashboard_page', true);

const BASE = __ENV.BASE_URL || 'http://host.docker.internal:8094';
const fixture = JSON.parse(open(__ENV.FIXTURE));
const VUS = Number(__ENV.VUS || 50);
const STEADY = __ENV.STEADY || '4m';
const RAMP_UP = 60;
const RAMP_DOWN = 15;

/** Seconds in a k6 duration such as "4m", "90s", or "4m30s". */
function seconds(duration) {
  let total = 0;
  for (const [, n, unit] of duration.matchAll(/(\d+)(h|m|s)/g)) {
    total += Number(n) * { h: 3600, m: 60, s: 1 }[unit];
  }
  return total;
}

/** The endpoints of a Manager's session, by the name each request is tagged with. */
export const PAGES = [
  'requests_list',
  'request_detail',
  'dashboard_utilization',
  'dashboard_idle',
  'dashboard_waiting',
  'dashboard_credits',
  'dashboard_person_days',
  'dashboard_usage',
  'statement',
  'timeline',
  'notifications',
  'draft_create',
  'draft_add_line',
  'login',
];
const SHORTLISTS = ['shortlist_loaded', 'shortlist_quiet'];

const thresholds = {};
for (const name of PAGES) {
  thresholds[`http_req_duration{name:${name}}`] = ['p(95)<2000'];
  thresholds[`http_req_failed{name:${name}}`] = ['rate<0.01'];
}
for (const name of SHORTLISTS) {
  thresholds[`http_req_duration{name:${name}}`] = ['p(95)<3000'];
  thresholds[`http_req_failed{name:${name}}`] = ['rate<0.01'];
}
thresholds.dashboard_page = ['p(95)<2000'];

export const options = {
  scenarios: {
    load: {
      executor: 'ramping-vus',
      exec: 'managerSession',
      startVUs: 0,
      stages: [
        { duration: `${RAMP_UP}s`, target: VUS },
        { duration: STEADY, target: VUS },
        { duration: `${RAMP_DOWN}s`, target: 0 },
      ],
      gracefulRampDown: '30s',
    },
    shortlist_quiet: {
      executor: 'per-vu-iterations',
      exec: 'quietShortlist',
      vus: 1,
      iterations: 20,
      startTime: `${RAMP_UP + seconds(STEADY) + RAMP_DOWN + 35}s`,
      maxDuration: '5m',
    },
  },
  thresholds,
  summaryTrendStats: ['count', 'med', 'p(95)', 'max'],
  // Each VU signs in once and keeps its session, as a person at a browser does.
  noCookiesReset: true,
};

// ---------------------------------------------------------------- one VU's identity

let me = null;

function signIn(username, password) {
  const jar = http.cookieJar();
  jar.clear(BASE);
  // 401 here is expected: it sets the XSRF-TOKEN cookie that the sign-in must echo.
  http.get(`${BASE}/api/me`, { tags: { name: 'login_xsrf' }, responseCallback: http.expectedStatuses(401) });
  const response = http.post(`${BASE}/api/login`, { username, password }, {
    headers: { 'X-XSRF-TOKEN': xsrf() },
    tags: { name: 'login' },
  });
  check(response, { 'signed in': (r) => r.status === 200 });
}

function xsrf() {
  const token = http.cookieJar().cookiesForURL(BASE)['XSRF-TOKEN'];
  return token ? decodeURIComponent(token[0]) : '';
}

/** The Manager of the VU's own Team: VU n is the n-th Team's, so 50 VUs are 50 different Members. */
function identity() {
  if (me === null) {
    const managers = fixture.managers;
    const index = (exec.vu.idInTest - 1) % managers.length;
    const manager = managers[index];
    me = { ...manager, shortlist: fixture.shortlists.find((s) => s.username === manager.username) };
    signIn(manager.username, manager.password);
  }
  return me;
}

// ---------------------------------------------------------------- helpers

const think = () => sleep(0.5 + Math.random() * 1.5);
const tagged = (name) => ({ tags: { name } });
const ok = (response, name) => check(response, { [`${name} 2xx`]: (r) => r.status >= 200 && r.status < 300 });
const pick = (items) => items[Math.floor(Math.random() * items.length)];

/** The UTC hour on a random day minDays to maxDays ahead (a whole UTC hour is a whole company-zone hour). */
function hourAhead(minDays, maxDays, hourUtc) {
  const day = new Date();
  day.setUTCDate(day.getUTCDate() + minDays + Math.floor(Math.random() * (maxDays - minDays + 1)));
  day.setUTCHours(hourUtc, 0, 0, 0);
  return day;
}

// ---------------------------------------------------------------- the session

export function managerSession() {
  const manager = identity();

  // The Requests page, then one of them.
  const list = http.get(`${BASE}/api/requests?page=0&size=50`, tagged('requests_list'));
  ok(list, 'requests_list');
  think();
  const requests = list.status === 200 ? list.json('content') : [];
  if (requests.length) {
    ok(http.get(`${BASE}/api/requests/${pick(requests).id}`, tagged('request_detail')), 'request_detail');
    think();
  }

  // The dashboard: its six queries at once, as the browser sends them.
  const period = fixture.periodId;
  const pageStarted = Date.now();
  const dashboard = http.batch([
    ['GET', `${BASE}/api/dashboard/utilization?periodId=${period}`, null, tagged('dashboard_utilization')],
    ['GET', `${BASE}/api/dashboard/idle?days=7`, null, tagged('dashboard_idle')],
    ['GET', `${BASE}/api/dashboard/waiting`, null, tagged('dashboard_waiting')],
    ['GET', `${BASE}/api/dashboard/credits?periodId=${period}`, null, tagged('dashboard_credits')],
    ['GET', `${BASE}/api/dashboard/person-days?periodId=${period}`, null, tagged('dashboard_person_days')],
    ['GET', `${BASE}/api/dashboard/usage?periodId=${period}`, null, tagged('dashboard_usage')],
  ]);
  dashboardPage.add(Date.now() - pageStarted);
  dashboard.forEach((response, i) => ok(response, `dashboard ${i}`));
  think();

  // The Team's Statement for the current Period.
  ok(http.get(`${BASE}/api/ledger/statements/${manager.teamId}/${period}`, tagged('statement')), 'statement');
  think();

  // An Exclusive Resource's timeline for a working day, 08:00 to 18:00 company time.
  const from = hourAhead(1, 60, 13);
  const to = new Date(from.getTime() + 10 * 3600 * 1000);
  const resource = pick(fixture.exclusiveResourceIds);
  ok(http.get(`${BASE}/api/inventory/resources/${resource}/holders?from=${from.toISOString()}&to=${to.toISOString()}`,
    tagged('timeline')), 'timeline');
  think();

  // Notifications.
  ok(http.get(`${BASE}/api/notifications`, tagged('notifications')), 'notifications');
  think();

  // A new Draft with one meeting-room line.
  const json = { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': xsrf() };
  const draft = http.post(`${BASE}/api/requests`, null, { headers: { 'X-XSRF-TOKEN': xsrf() }, tags: { name: 'draft_create' } });
  ok(draft, 'draft_create');
  if (draft.status === 201) {
    const start = hourAhead(30, 330, 15);
    const line = {
      typeId: fixture.meetingRoomType,
      quantity: 1,
      start: start.toISOString(),
      end: new Date(start.getTime() + 3600 * 1000).toISOString(),
    };
    ok(http.post(`${BASE}/api/requests/${draft.json('id')}/lines`, JSON.stringify(line),
      { headers: json, tags: { name: 'draft_add_line' } }), 'draft_add_line');
  }
  think();

  // The Managers with a Pending Person line open its Shortlist (PE-shortlist under load).
  if (manager.shortlist) {
    const s = manager.shortlist;
    const response = http.get(`${BASE}/api/requests/${s.requestId}/lines/${s.lineId}/shortlist`, tagged('shortlist_loaded'));
    check(response, { [`shortlist of ${s.candidates}`]: (r) => r.status === 200 && r.json('candidates').length > 100 });
    think();
  }
}

// ---------------------------------------------------------------- the Shortlist alone

let quietSignedIn = false;

export function quietShortlist() {
  const s = fixture.shortlists[0];
  if (!quietSignedIn) {
    signIn(s.username, s.password);
    quietSignedIn = true;
  }
  const response = http.get(`${BASE}/api/requests/${s.requestId}/lines/${s.lineId}/shortlist`, tagged('shortlist_quiet'));
  check(response, { 'quiet shortlist': (r) => r.status === 200 && r.json('candidates').length > 100 });
  sleep(0.5);
}

// ---------------------------------------------------------------- the summary

export function handleSummary(data) {
  const lines = ['', 'endpoint                  requests   p50 ms   p95 ms   max ms  failed'];
  for (const name of [...PAGES, 'dashboard_page', ...SHORTLISTS]) {
    const duration = data.metrics[name === 'dashboard_page' ? name : `http_req_duration{name:${name}}`];
    const failed = data.metrics[`http_req_failed{name:${name}}`];
    if (!duration) continue;
    const v = duration.values;
    lines.push(`${name.padEnd(24)} ${String(v.count).padStart(9)} ${v.med.toFixed(0).padStart(8)} ${v['p(95)'].toFixed(0).padStart(8)} `
      + `${v.max.toFixed(0).padStart(8)} ${String(failed ? failed.values.passes : 0).padStart(7)}`);
  }
  lines.push('');
  return { [__ENV.SUMMARY || '/perf/results/raw/k6-summary.json']: JSON.stringify(data, null, 2), stdout: lines.join('\n') + '\n' };
}
