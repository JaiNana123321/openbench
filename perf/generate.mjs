#!/usr/bin/env node
// Brings an OpenBench database to the scale of PE-scale (SRS Section 6): 500 Members, 50 Teams,
// 200 Resources, and 10,000 Requests, a year's worth. Everything goes through the HTTP API as the
// demo world's Administrator (carol), Resource Owner (dave), and Capacity Planner (erin), and as
// each Team's Manager, so every row obeys the same rules and constraints as in use: nothing is
// written to the database directly. Needs a fresh database started with the `demo` profile, which
// supplies those three Members; perf/run.sh starts one.
//
// Usage: node perf/generate.mjs --base http://localhost:8094 --out perf/results/raw/fixture.json
//        [--requests 10000] [--seed 33] [--concurrency 12]
//
// Writes a fixture for the k6 script (perf/load.js): the Managers' logins, the current Period, the
// Exclusive Resources, the Person line whose Shortlist PE-shortlist times, and the final counts.

import { writeFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';
import { HttpError, Session, pool } from './lib/http.mjs';

const args = Object.fromEntries(
  process.argv.slice(2).reduce((pairs, arg, i, all) => (arg.startsWith('--') ? [...pairs, [arg.slice(2), all[i + 1]]] : pairs), []),
);
const BASE = args.base ?? 'http://localhost:8094';
const OUT = args.out ?? 'perf/results/raw/fixture.json';
const REQUESTS = Number(args.requests ?? 10000);
const CONCURRENCY = Number(args.concurrency ?? 12);
const ZONE = 'America/New_York';
const DEMO_PASSWORD = 'demo';
// The generated Members' password; local and throwaway, like the demo's.
const PASSWORD = 'perf-password';

// PE-scale, counting the demo world's 8 Members, 3 Teams, and 5 Resources.
const TEAMS = 50;
const MEMBERS = 500;
const DEMO_TEAMS = [
  { name: 'Platform', manager: 'alice' },
  { name: 'Research', manager: 'bob' },
  { name: 'Operations', manager: 'oscar' },
];
const DEMO_MEMBERS = 8;
const GRANT = 1_000_000;

// The skill list. Python is the broad skill: about 70% of the generated Members hold it, so the
// Shortlist PE-shortlist times has a few hundred Candidates out of the 500 Members.
const BROAD_SKILL = 'Python';
const SKILLS = [
  'Python', 'SQL', 'Java', 'Statistics', 'TypeScript', 'React', 'Kubernetes', 'Terraform', 'Go', 'Rust',
  'C++', 'Machine learning', 'Data engineering', 'Microscopy', 'Cell culture', 'PCR', 'Mass spectrometry',
  'Technical writing', 'UX research', 'Project management', 'Security review', 'Networking',
  'Linux administration', 'Embedded systems', 'FPGA', 'CAD', 'Electronics', 'Spanish', 'Mandarin', 'Grant writing',
];

// The Inventory added to the demo's: types new to the demo get prices; 195 Resources join its 5.
const NEW_TYPES = [
  { name: 'Lab bench', allocationClass: 'EXCLUSIVE', unitPrice: 15, bumpCutoff: 'PT24H' },
  { name: 'Test rig', allocationClass: 'EXCLUSIVE', unitPrice: 25, bumpCutoff: 'PT24H' },
  { name: 'CPU cluster', allocationClass: 'METERED', unitPrice: 0.5 },
];
const NEW_RESOURCES = [
  { type: 'Meeting room', count: 58, prefix: 'Room P', units: 1, attributes: (i) => ({ seats: String(4 + (i % 5) * 4), wing: i % 2 ? 'North' : 'South' }) },
  { type: 'Confocal microscope', count: 19, prefix: 'Microscope P', units: 1, attributes: (i) => ({ lab: `Lab ${1 + (i % 4)}` }) },
  { type: 'Lab bench', count: 50, prefix: 'Bench P', units: 1 },
  { type: 'Test rig', count: 30, prefix: 'Rig P', units: 1 },
  { type: 'GPU', count: 18, prefix: 'gpu-node-p', units: 8, attributes: (i) => ({ model: i % 2 ? 'A100' : 'H100' }) },
  { type: 'CPU cluster', count: 20, prefix: 'cpu-node-p', units: 32 },
];

// The mix of Requests by what the generator does with them (README "The data").
const MIX = [
  ['allocated', 0.53], // Exclusive and Metered lines, submitted: Allocated
  ['blocker', 0.10], // one line naming an Exclusive Resource, submitted: Allocated
  ['waiting', 0.10], // the same Resource and window as a blocker, another Team: Waiting
  ['waiting_withdrawn', 0.03], // as waiting, then withdrawn
  ['person_pending', 0.06], // a Person line asking for skills, submitted: Pending
  ['person_selected', 0.04], // as above, a Candidate selected: Pending, awaiting approval
  ['person_allocated', 0.06], // as above, approved by the lending Manager: Allocated, a Loan
  ['person_refused', 0.01], // as above, refused by the lending Manager
  ['draft_withdrawn', 0.03], // a Draft with lines, withdrawn
  ['draft', 0.04], // a Draft with lines, left
];

// ---------------------------------------------------------------- helpers

let seed = Number(args.seed ?? 33) >>> 0;
function random() {
  // mulberry32: a seeded generator, so two runs build the same world.
  seed = (seed + 0x6d2b79f5) >>> 0;
  let t = seed;
  t = Math.imul(t ^ (t >>> 15), t | 1);
  t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
}
const between = (low, high) => low + Math.floor(random() * (high - low + 1));
const pick = (items) => items[Math.floor(random() * items.length)];
function weighted(items, weight) {
  const total = items.reduce((sum, item, i) => sum + weight(item, i), 0);
  let r = random() * total;
  for (let i = 0; i < items.length; i++) {
    r -= weight(items[i], i);
    if (r < 0) return items[i];
  }
  return items[items.length - 1];
}
function shuffle(items) {
  for (let i = items.length - 1; i > 0; i--) {
    const j = Math.floor(random() * (i + 1));
    [items[i], items[j]] = [items[j], items[i]];
  }
  return items;
}

const dayFormat = new Intl.DateTimeFormat('en-CA', { timeZone: ZONE, year: 'numeric', month: '2-digit', day: '2-digit' });
const offsetFormat = new Intl.DateTimeFormat('en-US', { timeZone: ZONE, timeZoneName: 'longOffset' });
const today = dayFormat.format(new Date());
function addDays(day, n) {
  const date = new Date(`${day}T12:00:00Z`);
  date.setUTCDate(date.getUTCDate() + n);
  return date.toISOString().slice(0, 10);
}
/** The company zone's offset at noon UTC of the day, such as "-05:00". */
function offsetOf(day) {
  const name = offsetFormat.formatToParts(new Date(`${day}T17:00:00Z`)).find((part) => part.type === 'timeZoneName').value;
  return name === 'GMT' ? '+00:00' : name.slice(3);
}
/**
 * The instant of the hour on the day, company time, as ISO-8601 with its offset. Clocks change at
 * 02:00, so midnight takes the previous day's offset and every later hour used here the day's own.
 */
function at(day, hour) {
  const offset = hour < 3 ? offsetOf(addDays(day, -1)) : offsetOf(day);
  const date = hour >= 24 ? addDays(day, Math.floor(hour / 24)) : day;
  const h = hour % 24;
  return `${date}T${String(h).padStart(2, '0')}:00:00${hour >= 24 ? offsetOf(date) : offset}`;
}

const log = (message) => console.log(`[${new Date().toISOString().slice(11, 19)}] ${message}`);
const errors = new Map();
function noteError(where, error) {
  const key = `${where}: ${error instanceof HttpError ? `${error.status} ${error.code ?? ''}`.trim() : error.message}`;
  errors.set(key, (errors.get(key) ?? 0) + 1);
  if (errors.get(key) <= 3) log(`  ${key} (${error.message.slice(0, 300)})`);
}

const timings = {};
async function phase(name, fn) {
  const started = performance.now();
  log(`${name}...`);
  const result = await fn();
  timings[name] = Math.round((performance.now() - started) / 100) / 10;
  log(`${name}: ${timings[name]} s`);
  return result;
}

// ---------------------------------------------------------------- reference data

const generationStarted = performance.now();
const carol = await Session.signIn(BASE, 'carol', DEMO_PASSWORD);
const dave = await Session.signIn(BASE, 'dave', DEMO_PASSWORD);
const erin = await Session.signIn(BASE, 'erin', DEMO_PASSWORD);

const skills = await phase('skills', async () => {
  const existing = await carol.get('/api/skills');
  const byName = new Map(existing.map((skill) => [skill.name.toLowerCase(), skill.id]));
  for (const name of SKILLS) {
    if (!byName.has(name.toLowerCase())) {
      byName.set(name.toLowerCase(), (await carol.post('/api/admin/skills', { name })).id);
    }
  }
  return SKILLS.map((name) => ({ name, id: byName.get(name.toLowerCase()) }));
});
const broadSkill = skills[0];

// Teams: the demo's 3 and 47 new ones; the new Members spread over the new Teams, the first of
// each its Manager.
const teams = await phase('teams and members', async () => {
  const overview = await carol.get('/api/admin/teams');
  const teams = DEMO_TEAMS.map((demo) => ({
    id: overview.find((team) => team.name === demo.name).id,
    name: demo.name,
    manager: demo.manager,
    password: DEMO_PASSWORD,
    members: [],
    demo: true,
  }));
  const newTeams = TEAMS - teams.length;
  const newMembers = MEMBERS - DEMO_MEMBERS;
  const specs = [];
  for (let t = 1; t <= newTeams; t++) {
    const size = Math.floor(newMembers / newTeams) + (t <= newMembers % newTeams ? 1 : 0);
    const name = `Perf Team ${String(t).padStart(2, '0')}`;
    const team = { id: (await carol.post('/api/admin/teams', { name })).id, name, password: PASSWORD, members: [] };
    teams.push(team);
    for (let m = 1; m <= size; m++) {
      const username = `perf-t${String(t).padStart(2, '0')}-m${String(m).padStart(2, '0')}`;
      specs.push({ team, username, manager: m === 1 });
    }
  }
  await pool(specs, 8, async (spec) => {
    const member = await carol.post('/api/admin/members', {
      name: `Perf Member ${spec.username.slice(5)}`,
      email: `${spec.username}@perf.openbench.test`,
      username: spec.username,
      password: PASSWORD,
      teamId: spec.team.id,
    });
    spec.team.members.push({ id: member.id, username: spec.username });
    if (spec.manager) {
      await carol.post('/api/admin/roles', { memberId: member.id, role: 'MANAGER' });
      spec.team.manager = spec.username;
      spec.team.managerId = member.id;
    }
  });
  return teams;
});

// Each generated Member signs in and saves their skills and availability, as on the profile page.
await phase('skills and availability', async () => {
  const members = teams.filter((team) => !team.demo).flatMap((team) => team.members);
  const plans = members.map((member) => {
    const held = new Set();
    if (random() < 0.7) held.add(broadSkill.id);
    const others = between(1, 4);
    while (held.size < others + (held.has(broadSkill.id) ? 1 : 0)) {
      held.add(weighted(skills.slice(1), (_, i) => 1 / (i + 1)).id);
    }
    const ranges = [];
    let from = addDays(today, between(0, 10));
    const horizon = addDays(today, 400);
    while (from < horizon) {
      const to = addDays(from, between(20, 80));
      ranges.push({ from, to });
      from = addDays(to, between(2, 12));
    }
    return { member, skills: [...held], ranges };
  });
  await pool(plans, 8, async (plan) => {
    const session = await Session.signIn(BASE, plan.member.username, PASSWORD);
    await session.put('/api/members/me/skills', { skills: plan.skills });
    await session.put('/api/members/me/availability', { ranges: plan.ranges });
  });
});

// The Inventory: three new types, then 195 Resources owned by the demo's Resource Owner.
const inventory = await phase('inventory and settings', async () => {
  for (const type of NEW_TYPES) {
    await carol.post('/api/inventory/types', { name: type.name, allocationClass: type.allocationClass, attributes: [] });
  }
  const types = await carol.get('/api/inventory/types');
  const typeId = (name) => types.find((type) => type.name === name).id;
  for (const type of NEW_TYPES) {
    const id = typeId(type.name);
    await erin.put(`/api/settings/unit_price.${id}`, { value: type.unitPrice });
    if (type.bumpCutoff) await erin.put(`/api/settings/bump_cutoff.${id}`, { value: type.bumpCutoff });
    await erin.put(`/api/settings/refund_steps.${id}`, {
      value: [{ minLead: 'PT168H', fraction: 0.75 }, { minLead: 'PT0H', fraction: 0.25 }],
    });
  }
  const adds = NEW_RESOURCES.flatMap((group) =>
    Array.from({ length: group.count }, (_, i) => ({
      typeId: typeId(group.type),
      name: `${group.prefix}${String(i + 1).padStart(3, '0')}`,
      units: group.units,
      attributes: group.attributes ? group.attributes(i) : {},
    })),
  );
  await pool(adds, 4, (resource) => dave.post('/api/inventory/resources', resource));
  const resources = [];
  for (let page = 0; ; page++) {
    const batch = await carol.get(`/api/inventory/resources?size=200&page=${page}`);
    resources.push(...batch.content);
    if (resources.length >= batch.totalElements) break;
  }
  const classOf = new Map(types.map((type) => [type.id, type.allocationClass]));
  return {
    types,
    person: types.find((type) => type.allocationClass === 'MATCHED').id,
    meetingRoom: typeId('Meeting room'),
    exclusiveTypes: ['Meeting room', 'Lab bench', 'Test rig', 'Confocal microscope'].map(typeId),
    gpu: typeId('GPU'),
    cpu: typeId('CPU cluster'),
    exclusive: resources.filter((resource) => classOf.get(resource.typeId) === 'EXCLUSIVE'),
    resources,
  };
});

// The Capacity Planner's mid-Period Grant, so every Team can afford its year of Requests.
const period = await phase('grants', async () => {
  for (const team of teams) {
    await erin.post('/api/ledger/grants', { teamId: team.id, amount: GRANT, reason: 'Perf run: PE-scale data' });
  }
  const periods = await erin.get('/api/settings/periods');
  return periods.find((p) => p.startsOn <= today && today <= p.endsOn);
});

// ---------------------------------------------------------------- Requests

const sessions = new Map();
await phase('Manager sign-ins', () =>
  pool(teams, 8, async (team) => sessions.set(team.id, await Session.signIn(BASE, team.manager, team.password))),
);
const managerIds = new Set([...sessions.values()].map((session) => session.me.id));

// A day in the coming year: Requests are spread evenly over the 365 days after the next two,
// since a service refuses a window that is not in the future.
const futureDay = () => addDays(today, between(3, 367));
const exclusiveWeights = [0.45, 0.25, 0.15, 0.15];

function exclusiveLine(day) {
  const typeId = weighted(inventory.exclusiveTypes, (_, i) => exclusiveWeights[i]);
  const start = between(8, 16);
  const line = { typeId, quantity: random() < 0.15 ? 2 : 1, start: at(day, start), end: at(day, start + between(1, 4)) };
  if (line.quantity === 1 && random() < 0.1) line.recurrence = { occurrences: between(2, 4) };
  return line;
}
function meteredLine(day) {
  const gpu = random() < 0.6;
  const start = between(0, 20);
  return {
    typeId: gpu ? inventory.gpu : inventory.cpu,
    quantity: gpu ? between(1, 8) : between(4, 64),
    start: at(day, start),
    end: at(day, start + between(1, gpu ? 12 : 24)),
  };
}
function capacityLine(day) {
  return random() < 0.6 ? exclusiveLine(day) : meteredLine(day);
}
function personLine() {
  const first = addDays(today, between(4, 367));
  const days = between(1, 5);
  const asked = random() < 0.4 ? [broadSkill] : [weighted(skills.slice(1, 12), (_, i) => 1 / (i + 1))];
  return { typeId: inventory.person, quantity: 1, start: at(first, 0), end: at(addDays(first, days), 0), skills: asked.map((s) => s.id) };
}

function buildSpecs() {
  const specs = [];
  const count = (share) => Math.round(REQUESTS * share);
  const share = Object.fromEntries(MIX);
  const teamOf = () => pick(teams);
  for (let i = 0; i < count(share.allocated); i++) {
    const day = futureDay();
    const lines = Array.from({ length: weighted([1, 2, 3], (n) => [0.5, 0.35, 0.15][n - 1]) }, () => capacityLine(day));
    specs.push({ kind: 'allocated', team: teamOf(), lines });
  }
  const blockers = [];
  for (let i = 0; i < count(share.blocker); i++) {
    const resource = pick(inventory.exclusive);
    const day = futureDay();
    const start = between(8, 16);
    const line = { typeId: resource.typeId, quantity: 1, start: at(day, start), end: at(day, start + between(1, 3)), namedResourceId: resource.id };
    const blocker = { kind: 'blocker', team: teamOf(), lines: [line] };
    blockers.push(blocker);
    specs.push(blocker);
  }
  const waiters = [];
  const otherTeam = (team) => {
    let other;
    do other = teamOf();
    while (other.id === team.id);
    return other;
  };
  for (let i = 0; i < count(share.waiting); i++) {
    const blocker = blockers[i % blockers.length];
    waiters.push({ kind: 'waiting', team: otherTeam(blocker.team), lines: [{ ...blocker.lines[0] }] });
  }
  for (let i = 0; i < count(share.waiting_withdrawn); i++) {
    const blocker = blockers[i % blockers.length];
    waiters.push({ kind: 'waiting_withdrawn', team: otherTeam(blocker.team), lines: [{ ...blocker.lines[0] }] });
  }
  for (const kind of ['person_pending', 'person_selected', 'person_allocated', 'person_refused']) {
    for (let i = 0; i < count(share[kind]); i++) {
      const lines = [personLine()];
      if (random() < 0.3) lines.push(capacityLine(lines[0].start.slice(0, 10)));
      specs.push({ kind, team: teamOf(), lines });
    }
  }
  for (const kind of ['draft_withdrawn', 'draft']) {
    for (let i = 0; i < count(share[kind]); i++) {
      const day = futureDay();
      specs.push({ kind, team: teamOf(), lines: Array.from({ length: between(1, 2) }, () => capacityLine(day)) });
    }
  }
  return { first: shuffle(specs), second: shuffle(waiters) };
}

const outcomes = new Map();
function noteOutcome(kind, state) {
  const key = `${kind} -> ${state}`;
  outcomes.set(key, (outcomes.get(key) ?? 0) + 1);
}

async function runSpec(spec) {
  const manager = sessions.get(spec.team.id);
  let request;
  try {
    request = await manager.post('/api/requests');
    const lineIds = [];
    for (const line of spec.lines) {
      lineIds.push((await manager.post(`/api/requests/${request.id}/lines`, line)).id);
    }
    if (spec.kind === 'draft') return noteOutcome(spec.kind, 'DRAFT');
    if (spec.kind === 'draft_withdrawn') {
      return noteOutcome(spec.kind, (await manager.post(`/api/requests/${request.id}/withdraw`)).state);
    }
    let state = (await manager.post(`/api/requests/${request.id}/submit`)).state;
    if (spec.kind === 'waiting_withdrawn' && state === 'WAITING') {
      state = (await manager.post(`/api/requests/${request.id}/withdraw`)).state;
    }
    if (spec.kind.startsWith('person_') && spec.kind !== 'person_pending' && state === 'PENDING') {
      state = await selectAndDecide(spec, manager, request.id, lineIds[0]);
    }
    noteOutcome(spec.kind, state);
  } catch (error) {
    noteError(spec.kind, error);
    noteOutcome(spec.kind, 'error');
  }
}

/** Selects the best Candidate the Shortlist offers and, for some kinds, has their Manager decide. */
async function selectAndDecide(spec, manager, requestId, lineId) {
  const shortlist = await manager.get(`/api/requests/${requestId}/lines/${lineId}/shortlist`);
  const candidate = shortlist.candidates.find((entry) => !managerIds.has(entry.member) && sessions.has(entry.team.id));
  if (!candidate) return 'PENDING (no Candidate)';
  const detail = await manager.post(`/api/requests/${requestId}/lines/${lineId}/candidates`, { members: [candidate.member] });
  if (spec.kind === 'person_selected') return detail.request.state;
  const approval = detail.lines.find((line) => line.line.id === lineId).candidates.find((c) => c.member === candidate.member);
  const lender = sessions.get(candidate.team.id);
  const decision = spec.kind === 'person_allocated' ? 'APPROVE' : 'REFUSE';
  await lender.post(`/api/approvals/${approval.approval}/decision`, { decision, reason: 'Perf run' });
  return (await manager.get(`/api/requests/${requestId}`)).request.state;
}

const { first, second } = buildSpecs();
async function runAll(name, specs) {
  let done = 0;
  const started = performance.now();
  await pool(specs, CONCURRENCY, async (spec) => {
    await runSpec(spec);
    if (++done % 500 === 0) {
      const rate = done / ((performance.now() - started) / 1000);
      log(`  ${name}: ${done}/${specs.length} Requests (${rate.toFixed(1)}/s)`);
    }
  });
}
await phase(`Requests (${first.length})`, () => runAll('Requests', first));
await phase(`Waiting Requests (${second.length})`, () => runAll('Waiting Requests', second));

// ---------------------------------------------------------------- the Shortlists PE-shortlist times

// For each of the first 10 generated Teams, a Pending Request with one Person line asking for the
// broad skill over two days. The k6 script builds these Shortlists again, under load in those
// Managers' sessions and alone after the load. Submitting such a line builds its Shortlist once too.
const SHORTLISTS = 10;
const shortlists = await phase('Shortlist fixtures', () => pool(teams.filter((t) => !t.demo).slice(0, SHORTLISTS), 1, async (team, i) => {
  const manager = sessions.get(team.id);
  const first = addDays(today, 40 + 7 * i);
  const request = await manager.post('/api/requests');
  const line = await manager.post(`/api/requests/${request.id}/lines`, {
    typeId: inventory.person, quantity: 1, start: at(first, 0), end: at(addDays(first, 2), 0), skills: [broadSkill.id],
  });
  const started = performance.now();
  const submitted = await manager.post(`/api/requests/${request.id}/submit`);
  const submitMs = Math.round(performance.now() - started);
  const shortlist = await manager.get(`/api/requests/${request.id}/lines/${line.id}/shortlist`);
  return {
    requestId: request.id,
    lineId: line.id,
    username: team.manager,
    password: team.password,
    skill: broadSkill.name,
    state: submitted.state,
    candidates: shortlist.candidates.length,
    submitMs,
  };
}));

// ---------------------------------------------------------------- counts and the fixture

const counts = await phase('counts', async () => {
  const states = {};
  for (const state of ['DRAFT', 'PENDING', 'WAITING', 'ALLOCATED', 'WITHDRAWN', 'REFUSED']) {
    states[state] = (await erin.get(`/api/requests?state=${state}&size=1`)).totalElements;
  }
  const overview = await carol.get('/api/admin/teams');
  const resources = await carol.get('/api/inventory/resources?size=1');
  return {
    teams: overview.filter((team) => !team.retired).length,
    members: overview.reduce((sum, team) => sum + team.activeMembers, 0),
    resources: resources.totalElements,
    requests: Object.values(states).reduce((a, b) => a + b, 0),
    requestsByState: states,
  };
});

const generationSeconds = Math.round((performance.now() - generationStarted) / 1000);
const fixture = {
  generatedAt: new Date().toISOString(),
  base: BASE,
  generationSeconds,
  timings,
  counts,
  outcomes: Object.fromEntries([...outcomes].sort()),
  errors: Object.fromEntries(errors),
  today,
  periodId: period.id,
  meetingRoomType: inventory.meetingRoom,
  exclusiveResourceIds: inventory.exclusive.map((resource) => resource.id),
  managers: teams.map((team) => ({ username: team.manager, password: team.password, teamId: team.id })),
  shortlists,
};
writeFileSync(OUT, JSON.stringify(fixture, null, 2));
log(`Generated in ${generationSeconds} s: ${JSON.stringify(counts)}`);
log(`Outcomes: ${JSON.stringify(fixture.outcomes)}`);
if (errors.size) log(`Errors: ${JSON.stringify(fixture.errors)}`);
