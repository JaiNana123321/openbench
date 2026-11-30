# Performance measurement

This folder measures the SRS's performance requirements (Section 6, issue #33) with a load run:

- **`PE-scale`**: the system supports 500 Members, 50 Teams, 200 Resources, and 10,000 Requests a year without breaking `PE-page` or `PE-shortlist`.
- **`PE-page`**: any page is served in at most 2 s at the 95th percentile with 50 concurrent users, at the scale of `PE-scale`.
- **`PE-shortlist`**: building a Shortlist against 500 Members takes at most 3 s.

`PE-jobs` and `PE-rollover` (the jobs take effect within 5 and 15 minutes of their due time) are not measured here. The jobs run every minute and daily at 00:05, and the rollover catches up at start-up; the integration tests check what they do, not how late.

## Run it

With Docker running, from the repository root:

```sh
.scratch/bin/devenv perf/run.sh            # in this repository; or perf/run.sh with JDK 25 and Node 24 on the PATH
```

The run takes about 10 minutes: about 3 for the data and about 7 for the load. It:

1. builds the jar if `target/` has none (`--build` rebuilds it);
2. starts PostgreSQL 16 as the container `ob-agent-perf`, with a fresh volume of the same name;
3. starts the jar on port 8094 against it;
4. generates the data (`generate.mjs`);
5. runs k6 from the `grafana/k6:1.4.2` image (`load.js`), which reaches the application at `host.docker.internal`;
6. writes `results/<date>-<commit>.md`;
7. stops the application and removes the container and volume.

| Option | Effect |
| --- | --- |
| `--keep` | Keep the database (stopped) afterwards. |
| `--reuse` | Skip generation and use the kept database. Earlier runs' Drafts stay in it. |
| `--clean` | Remove the kept database, and stop. |
| `--generate-only` | Generate the data without the load run. Use it with `--keep`. |
| `--vus N`, `--steady 4m` | The virtual users (default 50) and the steady phase (default 4 minutes). |

| Variable | Effect |
| --- | --- |
| `PERF_PORT` | The application's port. The default is 8094, and 8080 is refused. |
| `PERF_NAME` | The name of the container and volume. |
| `PERF_REQUESTS` | The Requests to generate. The default is 10000; use fewer for a trial. |
| `PERF_NOTE` | A line about the conditions, written into the results. |

Raw output goes to `results/raw/`, which git ignores: the generator's fixture, the k6 summary JSON, and the application log.

## The data

`generate.mjs` builds everything through the HTTP API, as the people who would do it in use. Nothing is written to the database directly, so every row obeys the same rules, constraints, and Ledger postings as in use. The database is a fresh one with the **`demo` profile**. A fresh installation has no Member at all, so the profile provides the first Administrator (`carol`), Resource Owner (`dave`), and Capacity Planner (`erin`) that the generator signs in as. The demo world's 8 Members, 3 Teams, and 5 Resources count toward the totals.

| What | How | Count |
| --- | --- | --- |
| Teams | `carol` adds 47 Teams to the demo's 3. | 50 |
| Members | `carol` adds 492 Members, 10 or 11 per new Team, and makes the first of each Team its Manager. | 500 |
| Skills | 30 skills. Each generated Member signs in and saves 1 to 5 of them. About 70% hold **Python**, the broad skill; the others follow a Zipf-like spread. | |
| Availability | Each generated Member saves ranges of 20 to 80 days, with gaps of 2 to 12 days, from today to 400 days ahead. | |
| Resource Types | `carol` defines Lab bench and Test rig (Exclusive) and CPU cluster (Metered), next to the demo's Meeting room, Confocal microscope, GPU, and Person. | 7 |
| Resources | `dave` adds 195 to the demo's 5: 60 meeting rooms, 20 microscopes, 50 lab benches, 30 test rigs, 20 GPU nodes of 8 units, and 20 CPU nodes of 32 units. | 200 |
| Settings | `erin` sets a Unit Price, a bump cutoff, and a Refund Schedule for each new type. | |
| Grants | `erin` gives each of the 50 Teams a mid-Period Grant of 1,000,000 credits, so every Team can afford its share of the year. | |
| Requests | Each Team's Manager drafts and submits them. The mix is below. | 10,010 |

**The Request mix.** The table gives the share of the 10,000 and what the generator does with each. The seed is fixed, so two runs build the same mix.

| Share | Requests | Expected state |
| --: | --- | --- |
| 53% | 1 to 3 Exclusive or Metered lines. 15% of Exclusive lines ask for 2 instances, and 10% recur weekly 2 to 4 times. | Allocated |
| 10% | One line that names an Exclusive Resource (the "blocker"). | Allocated |
| 10% | The same Resource and window as a blocker, from another Team. | Waiting |
| 3% | The same, then withdrawn. | Withdrawn |
| 6% | A Person line asking for skills, sometimes with an Exclusive or Metered line too. | Pending |
| 4% | The same; the Manager selects the best Candidate on the Shortlist. | Pending, awaiting approval |
| 6% | The same; the lending Manager approves. | Allocated, with a Loan |
| 1% | The same; the lending Manager refuses. | Waiting, with the line Refused |
| 3% | A Draft with lines, withdrawn. | Withdrawn |
| 4% | A Draft with lines. | Draft |

The other 10 Requests are the Shortlist fixtures (below). Some Requests end in a different state than their row expects. For example, an unnamed Exclusive line may take the instance a blocker wanted, so the blocker waits. The results give the final counts by state.

**The windows.** Services refuse a window that is not in the future. A year's worth of Requests therefore lies in the future, spread evenly over the 365 days that start 3 days from now:

- Exclusive lines start between 08:00 and 16:00 and last 1 to 4 hours.
- Metered lines start at any hour up to 20:00 and last up to 12 hours (GPU) or 24 hours (CPU).
- Person lines cover 1 to 5 whole days.

All Charges therefore fall in the current Period. The Statement of the current Period is a heavy one, and the dashboard's utilization is that of a single month.

## The load

`load.js` runs two k6 scenarios.

**`load`.** 50 virtual users, each signed in as a different Team's Manager with the XSRF cookie dance (`GET /api/me` for the cookie, then `POST /api/login` echoing it). The scenario ramps up over 1 minute, holds 50 users for 4 minutes, and ramps down over 15 seconds. Each user keeps its session and loops through a Manager's visit, waiting 0.5 to 2 s between pages:

1. The Requests list (`GET /api/requests`, page of 50), then one Request's detail.
2. The dashboard's six queries at once, as the browser sends them. They are timed one by one, and as a page from the first sent to the last answered.
3. The Team's Statement for the current Period.
4. An Exclusive Resource's timeline, 08:00 to 18:00 on a day in the next 60 days.
5. Notifications.
6. A new Draft (`POST /api/requests`) and a meeting-room line added to it.

The think time is much shorter than a person's, so the 50 users load the server more than 50 people would.

**`shortlist_quiet`.** `PE-shortlist` is timed with `GET /api/requests/{id}/lines/{line}/shortlist`, which builds the Shortlist anew on every call. The generator leaves 10 Pending Requests, one for each of the first 10 generated Teams. Each has one Person line asking for Python over two days, which gives about 280 to 310 Candidates out of the 500 Members. These Teams' Managers open that Shortlist in every loop, which gives the timing under load (`shortlist_loaded`). After the load ends, the `shortlist_quiet` scenario builds one of these Shortlists 20 times alone.

**Thresholds.**

- Every endpoint is tagged with its name, and each name has its own k6 thresholds: p95 under 2 s and fewer than 1% errors. The sign-in and the dashboard page have them too.
- The Shortlist's thresholds are p95 under 3 s.
- k6 exits with status 99 when a threshold fails. `run.sh` still writes the results.

**What this does not measure.**

- The client: the browser's rendering, and the JavaScript bundle, which the browser caches after the first visit.
- The `prod` profile's HTTPS.
- The connection as `openbench_app`. The run connects as the schema owner, as the demo does.

Every time is the server's response time as k6 sees it across Docker Desktop's network.

## Results

The first run is [`results/2026-11-29-fa33ef1.md`](results/2026-11-29-fa33ef1.md). It ran at commit `fa33ef1`, on the application code of `8d7deff`.

**The machine.**

- A MacBook Pro with an Apple M4 Pro: 14 cores (10 performance and 4 efficiency) and 24 GB of memory, on macOS 27.2.1.
- Docker Desktop's VM, which runs PostgreSQL and k6, has 14 CPUs and 7.7 GiB of memory.
- The application ran on the host on JDK 25.0.3 with default JVM settings.

**The data.** Generation took 160 s; 140 s of it went to the first 8,700 Requests, at about 65 a second. The database held:

- 500 Members, 50 Teams, and 200 Resources;
- 10,010 Requests: 6,873 Allocated, 1,126 Waiting, 1,011 Pending, 600 Withdrawn, and 400 Draft.

The generator hit two refusals out of 10,000 Requests, both `NOT_A_CANDIDATE`. Concurrent workers had already selected or lent the Member that the generator picked. These are correct refusals, not defects.

**`PE-page`.** 50 Managers made 20,558 requests at 57 a second, and every check passed. Every endpoint passed its budget of 2 s at p95:

| Page | Requests | p50 (ms) | p95 (ms) | max (ms) | Errors | ≤ 2 s |
| --- | --: | --: | --: | --: | --: | --- |
| Requests list | 1549 | 44 | 61 | 89 | 0 | pass |
| Request detail | 1549 | 8 | 14 | 31 | 0 | pass |
| Dashboard: utilization | 1549 | 15 | 21 | 32 | 0 | pass |
| Dashboard: idle | 1549 | 8 | 12 | 21 | 0 | pass |
| Dashboard: waiting | 1549 | 6 | 10 | 20 | 0 | pass |
| Dashboard: credits | 1549 | 3 | 7 | 15 | 0 | pass |
| Dashboard: person-days | 1549 | 3 | 7 | 15 | 0 | pass |
| Dashboard: usage | 1549 | 3 | 7 | 14 | 0 | pass |
| Dashboard page (six at once) | 1549 | 15 | 21 | 33 | 0 | pass |
| Statement | 1549 | 7 | 13 | 25 | 0 | pass |
| Resource timeline | 1549 | 5 | 8 | 19 | 0 | pass |
| Notifications | 1549 | 2 | 5 | 16 | 0 | pass |
| Create a Draft | 1549 | 3 | 6 | 17 | 0 | pass |
| Add a line to the Draft | 1549 | 7 | 12 | 22 | 0 | pass |
| Sign in | 51 | 82 | 90 | 95 | 0 | pass |

**`PE-shortlist`.** Each Shortlist had 277 to 305 Candidates out of the 500 Members. It passed its budget of 3 s with a wide margin:

| Shortlist | Requests | p50 (ms) | p95 (ms) | max (ms) | Errors | ≤ 3 s |
| --- | --: | --: | --: | --: | --: | --- |
| During the load | 299 | 15 | 25 | 34 | 0 | pass |
| Alone, after the load | 20 | 32 | 39 | 39 | 0 | pass |

Submitting such a line, which builds the Shortlist as part of the submission, took 14 to 19 ms during generation.

**Load average** (1, 5, and 15 minutes): 12.07, 7.29, and 4.89 before the load run, and 2.68, 4.15, and 4.17 after it.

**The machine was busy.** Another agent's Maven builds and Testcontainers databases, and the coordinator's application on port 8080, ran at the same time. These numbers are therefore noisy. Repeat the measurement with `perf/run.sh` on a quiet machine before quoting them as final.
