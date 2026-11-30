#!/usr/bin/env node
// Turns the k6 summary of perf/load.js and the generator's fixture into the results page
// perf/results/<date>-<commit>.md: the machine, the data, and per endpoint the requests, p50, p95,
// max, and errors against PE-page's 2 s, and the Shortlist against PE-shortlist's 3 s.

import { execSync } from 'node:child_process';
import { readFileSync, writeFileSync } from 'node:fs';

const args = Object.fromEntries(
  process.argv.slice(2).reduce((pairs, arg, i, all) => (arg.startsWith('--') ? [...pairs, [arg.slice(2), all[i + 1]]] : pairs), []),
);
const summary = JSON.parse(readFileSync(args.summary, 'utf8'));
const fixture = JSON.parse(readFileSync(args.fixture, 'utf8'));

function shell(command) {
  try {
    return execSync(command, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
  } catch {
    return 'unknown';
  }
}

const gib = (bytes) => `${(Number(bytes) / 1024 ** 3).toFixed(1)} GiB`;
const machine = {
  model: shell('system_profiler SPHardwareDataType | grep "Model Name"').replace(/.*:\s*/, ''),
  cpu: shell('sysctl -n machdep.cpu.brand_string'),
  cores: shell('sysctl -n hw.ncpu'),
  memory: gib(shell('sysctl -n hw.memsize')),
  os: shell('sw_vers -productVersion'),
  docker: shell("docker info --format '{{.NCPU}} CPUs, {{.MemTotal}} bytes, engine {{.ServerVersion}}'")
    .replace(/(\d+) bytes/, (_, bytes) => gib(bytes)),
  java: shell('java -version 2>&1 | head -1'),
};

const PAGES = [
  ['requests_list', 'Requests list', 'GET /api/requests?page=0&size=50'],
  ['request_detail', 'Request detail', 'GET /api/requests/{id}'],
  ['dashboard_utilization', 'Dashboard: utilization', 'GET /api/dashboard/utilization'],
  ['dashboard_idle', 'Dashboard: idle', 'GET /api/dashboard/idle?days=7'],
  ['dashboard_waiting', 'Dashboard: waiting', 'GET /api/dashboard/waiting'],
  ['dashboard_credits', 'Dashboard: credits', 'GET /api/dashboard/credits'],
  ['dashboard_person_days', 'Dashboard: person-days', 'GET /api/dashboard/person-days'],
  ['dashboard_usage', 'Dashboard: usage', 'GET /api/dashboard/usage'],
  ['dashboard_page', 'Dashboard page (the six above at once)', 'GET /api/dashboard/* in parallel'],
  ['statement', 'Statement', 'GET /api/ledger/statements/{team}/{period}'],
  ['timeline', 'Resource timeline', 'GET /api/inventory/resources/{id}/holders'],
  ['notifications', 'Notifications', 'GET /api/notifications'],
  ['draft_create', 'Create a Draft', 'POST /api/requests'],
  ['draft_add_line', 'Add a line to the Draft', 'POST /api/requests/{id}/lines'],
  ['login', 'Sign in', 'POST /api/login'],
];
const SHORTLISTS = [
  ['shortlist_loaded', 'Shortlist, during the load', 'GET /api/requests/{id}/lines/{line}/shortlist'],
  ['shortlist_quiet', 'Shortlist, alone after the load', 'GET /api/requests/{id}/lines/{line}/shortlist'],
];

function row([name, label, endpoint], budgetMs) {
  const duration = summary.metrics[name === 'dashboard_page' ? name : `http_req_duration{name:${name}}`];
  const failed = summary.metrics[`http_req_failed{name:${name}}`];
  if (!duration || !duration.values.count) return `| ${label} | \`${endpoint}\` | 0 | | | | | not run |`;
  const v = duration.values;
  const errors = failed ? failed.values.passes : 0;
  const pass = v['p(95)'] < budgetMs && errors / v.count < 0.01;
  const ms = (x) => x.toFixed(0);
  return `| ${label} | \`${endpoint}\` | ${v.count} | ${ms(v.med)} | ${ms(v['p(95)'])} | ${ms(v.max)} | ${errors} | ${pass ? 'pass' : '**FAIL**'} |`;
}

const header = '| Page | Endpoint | Requests | p50 (ms) | p95 (ms) | max (ms) | Errors | Verdict |\n|---|---|--:|--:|--:|--:|--:|---|';
const counts = fixture.counts;
const states = Object.entries(counts.requestsByState).map(([state, n]) => `${state} ${n}`).join(', ');
const total = summary.metrics.http_reqs.values;
const checks = summary.metrics.checks?.values;
const vus = summary.metrics.vus_max?.values?.max;
const reused = args.reused === 'true';
const candidates = fixture.shortlists.map((s) => s.candidates);

const page = `# Performance run ${args.date}, commit ${args.commit}

Written by \`perf/run.sh\`; see \`perf/README.md\` for what is measured and how. Started ${args.started}.

## Machine

- ${machine.model}, ${machine.cpu}, ${machine.cores} cores, ${machine.memory} memory, macOS ${machine.os}.
- Docker Desktop VM (PostgreSQL 16 and k6 run in it): ${machine.docker}.
- The application: the built jar on the host, ${machine.java}, default JVM settings, port ${new URL(args.base).port}.
- Load average (1, 5, 15 min) before the load run: ${args['load-before']}; after: ${args['load-after']}.${args.note ? `\n- ${args.note}` : ''}

## Data

${reused ? `Reused the database generated at ${fixture.generatedAt}; its counts then were:` : `Generated through the API in ${fixture.generationSeconds} s (phases in seconds: ${Object.entries(fixture.timings).map(([k, v]) => `${k} ${v}`).join('; ')}).`}

- ${counts.members} Members, ${counts.teams} Teams, ${counts.resources} Resources.
- ${counts.requests} Requests: ${states}.
- Generator errors: ${Object.keys(fixture.errors).length ? Object.entries(fixture.errors).map(([k, v]) => `${k} (${v})`).join('; ') : 'none'}.
${reused ? '- Earlier load runs on this database added their Drafts.\n' : ''}
## PE-page: every page within 2 s at the 95th percentile

${vus} virtual users, each a different Team's Manager, ramping up over 1 min, then ${args.steady} of steady load, then ramping down; think time 0.5 to 2 s between pages. ${total.count} requests in all, ${total.rate.toFixed(1)} per second; checks ${checks ? `${(checks.rate * 100).toFixed(2)}% passed` : 'not recorded'}. k6 exit status ${args['k6-status']} (99 means a threshold failed).

${header}
${PAGES.map((p) => row(p, 2000)).join('\n')}

## PE-shortlist: a Shortlist against 500 Members within 3 s

Each Shortlist is that of a Pending Person line asking for ${fixture.shortlists[0].skill}, held by most of the 500 Members: ${Math.min(...candidates)} to ${Math.max(...candidates)} Candidates. Submitting such a line, which builds the Shortlist once more, took ${fixture.shortlists.map((s) => s.submitMs).join(', ')} ms during generation.

${header}
${SHORTLISTS.map((p) => row(p, 3000)).join('\n')}
`;

writeFileSync(args.out, page);
