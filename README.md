# OpenBench

### Collaborators:

Jai Nana - jai.nana.rsa@gmail.com
Yerassyl Shnazbaev - yerassyl.shnazbaev06@gmail.com
Brian Lujan - brianlujan@outlook.com
Fotih Turopov - fotihturopov@gmail.com


An internal resource marketplace: a Team's Manager posts one Request for people, Exclusive resources such as rooms, and Metered capacity such as GPU hours, and the system allocates each line under its Allocation Class and settles it in credits.

## Quick start

With Docker running, and nothing else installed:

```sh
git clone https://github.com/JaiNana123321/openbench.git
cd openbench
scripts/demo-reset.sh --docker
```

Open [http://localhost:8080](http://localhost:8080) and sign in as `alice` with the password `demo`, the Manager of the Platform Team. The script prints the other logins and the demo's Day D. The first build downloads Maven's dependencies and Node and takes about two minutes; later ones take seconds.

## What it does

![A submitted Request with a Person line awaiting approval, a meeting room and GPU hours held](docs/images/request-screen.png)

Teams lend each other people, book shared instruments and rooms, and draw on shared compute, and they pay for it in credits from a monthly Grant. A Manager drafts one Request whose lines can mix all three kinds of resource, sees a Quote for each line, and submits it; the Request is fulfilled only when every Required line is allocated. Each line is allocated under the Allocation Class of its Resource Type:

- **Matched**, for people: Members are shortlisted by skills and availability, and the lending Team's Manager approves or refuses within an Objection Window, after which the Capacity Planner decides. A lending Team earns credits for each person-day lent.
- **Exclusive**, for resources held whole over a time window, such as rooms or a microscope: conflicts are detected in the database, unmet lines wait on a waitlist, and a Priority line can bump a standard one.
- **Metered**, for divisible capacity such as GPU hours: lines draw on a pool's capacity hour by hour, within an optional per-Team quota.

The domain vocabulary is in [`CONTEXT.md`](CONTEXT.md); the specification (SRS, design document, ADRs) and the functional test cases are in [`docs/`](docs/README.md).

## Prerequisites

- To run the application: Docker.
- To build and test it: JDK 25 and Maven 3.9, or Nix with direnv (`direnv allow` loads JDK 25, Maven, Node 24, and psql 16 from `flake.nix`), and Docker. The tests start PostgreSQL 16 with Testcontainers, and `mvn spring-boot:run` starts it from `compose.yaml`.

## Run the application with demo data

### With Docker

```sh
docker compose --profile app up --build
```

This builds the application image (`Dockerfile`) and starts it with the database from `compose.yaml`. Flyway migrates the database, and the `demo` profile adds the demo world's seed data (`src/main/resources/db/demo`). In the container the application connects to the database as the schema owner, as it does under `mvn spring-boot:run`. `docker compose --profile app stop` stops it and keeps the data; `docker compose --profile app down -v` removes the database. Set `OPENBENCH_PORT` to publish it on a port other than 8080.

### With Maven

```sh
mvn spring-boot:run -Dspring-boot.run.profiles=demo
```

Spring Boot starts only the database from `compose.yaml` (the `app` service sits under the profile `app`), Flyway migrates it, and the `demo` profile adds the seed data. Stopping the application stops the database container and keeps its data; `docker compose down` removes it.

Either way, the application listens on [http://localhost:8080](http://localhost:8080); the API is under `/api`, and its OpenAPI document is at `/api/docs` (browsable at `/api/docs/ui` once signed in).

### Reset the demo world

```sh
scripts/demo-reset.sh            # with Maven, in the background; log in target/demo-app.log
scripts/demo-reset.sh --docker   # with Docker only
scripts/demo-reset.sh --showcase # the showcase world below; combines with --docker
```

The script removes the database, starts the application with fresh demo data, waits until it answers, and prints the URL, the demo logins, Day D, and how to stop the application. Day D is the first Wednesday at least 14 days after the day the database is created, in the company time zone; the seed lays out the availability around it, and the test cases count their days from it. `OPENBENCH_PORT` and `COMPOSE_PROJECT_NAME` change the port and the Compose project. The script fails with a message when Docker is not running or the port is taken.

The seed posts each Team's Grant for the Period containing the day the database is created. When a Period (a calendar month) ends, the rollover job expires each Team's unspent granted credits, keeps earned credits, and posts the next Period's planned Grant. It runs at 00:05 company time, and at start-up for a boundary the application missed while stopped.

If Flyway refuses to start, run `docker compose down -v` (or the script) and start again, which recreates the database.

A quick check from the command line:

```sh
curl -s -c jar -b jar http://localhost:8080/api/me                       # 401, sets XSRF-TOKEN
TOKEN=$(awk '$6 == "XSRF-TOKEN" { print $7 }' jar)
curl -s -c jar -b jar -H "X-XSRF-TOKEN: $TOKEN" -d username=alice -d password=demo http://localhost:8080/api/login
curl -s -c jar -b jar http://localhost:8080/api/me                       # 200, Alice
```

### The showcase world

```sh
scripts/demo-reset.sh --showcase            # add --docker to run it in a container
```

The profile `showcase`, only together with `demo` (`-Dspring-boot.run.profiles=demo,showcase`, or `OPENBENCH_PROFILES=demo,showcase` for Compose), is the final demo's world. On a fresh database, a start-up step signs in as the demo Members and creates, through the application services, 13 Requests across the three Teams (three of them start within the next two hours), two Loans with their Earnings, a Release with its Refund, a Waiting and a Pending Request, and three Suggestions, so every panel of the dashboard has data. Last come two of alice's Drafts for the live steps, #14 and #15, so that no window is typed on stage. With any Request in the database it skips. The script lists the Requests it made. Reset on the evening before the demo, so the first windows are past and utilization to date shows them. The storyline needs no preparation:

1. alice opens her Draft "Imaging study" (#14), which holds Microscope 1 D 10:00–12:00 and 8 GPU units D 13:00–17:00. She adds a Person line, Microscopy ×1 on D (Rita is the only Candidate), and submits. It is Pending, and she selects Rita.
2. bob approves Rita: Allocated, the Charges post, the Loan forms, Research earns.
3. Research's standard "Live-cell imaging" (#9) holds Microscope 1 on D+7 10:00–12:00. alice opens her Draft "Urgent imaging" (#15), a standard line for that window, turns Priority on (its Quote doubles), and submits. It Bumps "Live-cell imaging": a full Refund, the head of the waitlist, and bob is notified.
4. erin opens the dashboard and Platform's Statement; dave opens Microscope 1's timeline.

### Demo logins

Every demo Member's password is `demo`.

| Username  | Name        | Team       | Roles besides Member |
| --------- | ----------- | ---------- | -------------------- |
| `alice` | Alice Chen  | Platform   | Manager              |
| `ben`   | Ben Ortiz   | Platform   |                      |
| `bob`   | Bob Patel   | Research   | Manager              |
| `rita`  | Rita Gomez  | Research   |                      |
| `oscar` | Oscar Reed  | Operations | Manager              |
| `carol` | Carol Davis | Operations | Administrator        |
| `dave`  | Dave Kim    | Operations | Resource Owner       |
| `erin`  | Erin Walsh  | Operations | Capacity Planner     |

## Run the tests

```sh
mvn verify
```

This runs the unit tests, the integration tests on PostgreSQL 16 with the production migrations, and the ArchUnit test of the module rules. The build also installs Node, runs `npm ci` and `npm run build` in `web/`, and packs the client into the jar; add `-Dskip.npm -Dskip.installnodenpm` to skip that.

`mvn verify` also gates server coverage with JaCoCo (report in `target/site/jacoco/`) and writes the functional test case run report to `target/test-cases/report.md`; `npm --prefix web run coverage` runs the client tests with coverage. See [TESTING.md](TESTING.md) for the reports, running a test case by hand, the manual run record, and how to file a defect.

### Performance

`perf/run.sh` measures `PE-page`, `PE-scale`, and `PE-shortlist` with a load run.
- It starts a fresh database and the jar on port 8094.
- Through the API, it generates 500 Members, 50 Teams, 200 Resources, and 10,000 Requests.
- It runs k6 in Docker with 50 signed-in Managers, and writes p50, p95, and max for each endpoint to `perf/results/`.

It takes about ten minutes. See [`perf/README.md`](perf/README.md) for the method and the latest results.

## Configuration

Settings come from `src/main/resources/application.yaml` and can be overridden with environment variables:

| Variable                                                                                  | Meaning                                                                                                                                                        | Default               |
| ----------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------- |
| `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | The database. In production the application connects as `openbench_app` and Flyway as the schema owner (`SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD`); the demo setups above connect as the schema owner. | from `compose.yaml` |
| `OPENBENCH_ZONE`                                                                        | The company time zone                                                                                                                                          | `America/New_York`  |
| `SERVER_SERVLET_SESSION_COOKIE_SECURE`                                                  | Mark the session cookie `Secure`; set it to `true` behind HTTPS                                                                                            | `false`             |
| `OPENBENCH_JOBS_ENABLED`                                                                  | Run the scheduled jobs (every minute, lapsed Objection Windows and then waitlist expiry; daily, the Period rollover) and the rollover catch-up at start-up     | `true`                |
| `OPENBENCH_INITIAL_ADMIN_USERNAME`, `OPENBENCH_INITIAL_ADMIN_PASSWORD` | Create the first Administrator only while no Member exists; set both or neither. Passwords follow the new-Member rules (8–72 UTF-8 bytes). | unset |
| `OPENBENCH_INITIAL_ADMIN_TEAM` | Team created for the first Administrator | `Administration` |
| `OPENBENCH_INITIAL_ADMIN_NAME` | First Administrator's display name | `Administrator` |
| `OPENBENCH_INITIAL_ADMIN_EMAIL` | First Administrator's email address | `<username>@localhost` |
| `OPENBENCH_TRUSTED_PROXIES` | Under `proxy`, a Java regular expression matching only the reverse proxy IP addresses; see below | required under `proxy` |

### HTTPS with the `prod` profile

The `prod` profile (`src/main/resources/application-prod.yaml`) serves HTTPS only, on port 8443. It marks the session cookie `Secure`, sends `Strict-Transport-Security`, and turns off Swagger UI. It connects as `openbench_app` while Flyway connects as the schema owner, and it ignores `compose.yaml`, so every connection setting comes from the environment. It needs a PKCS12 keystore with a certificate for the host name. Keep the keystore outside the repository and never commit one.

On a laptop, make a certificate for `localhost` in one of two ways:

- **With [mkcert](https://github.com/FiloSottile/mkcert)**, which the browser trusts after `mkcert -install` has added its local authority. Run `mkcert -pkcs12 -p12-file ~/.openbench/tls.p12 localhost 127.0.0.1`. mkcert's keystore password is `changeit`.
- **With the JDK's `keytool`**, as a self-signed certificate. The browser warns about it once. Run the command below.

```sh
mkdir -p ~/.openbench
keytool -genkeypair -alias openbench -keyalg EC -groupname secp256r1 -dname CN=localhost \
  -ext san=dns:localhost,ip:127.0.0.1 -validity 365 -storetype PKCS12 \
  -keystore ~/.openbench/tls.p12 -storepass changeit
```

Then start the database, and start the application with the profiles `prod` and `demo`:

```sh
docker compose up -d                       # its init script creates the role openbench_app
export OPENBENCH_TLS_KEYSTORE=file:$HOME/.openbench/tls.p12 OPENBENCH_TLS_KEYSTORE_PASSWORD=changeit
export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:$(docker compose port postgres 5432 | cut -d: -f2)/openbench
export SPRING_DATASOURCE_PASSWORD=openbench_app SPRING_FLYWAY_USER=openbench SPRING_FLYWAY_PASSWORD=openbench
mvn spring-boot:run -Dspring-boot.run.profiles=prod,demo
```

The application is at <https://localhost:8443>. Plain HTTP is not served. These passwords are the local ones from `compose.yaml` and `docker/postgres-init`. In production, take every value from a secret store.

### HTTPS through nginx with `prod,proxy`

When nginx terminates TLS, activate `prod,proxy` in that order (`SPRING_PROFILES_ACTIVE=prod,proxy`, or `-Dspring-boot.run.profiles=prod,proxy`). The `proxy` profile serves plain HTTP on port 8080, keeps the session cookie `Secure`, and uses Tomcat's native forwarded-header handling. The database and Flyway variables are the same as for `prod` above; the application role is still `openbench_app`. No `OPENBENCH_TLS_KEYSTORE` or `OPENBENCH_TLS_KEYSTORE_PASSWORD` is needed: nginx holds the certificate and key.

Set `OPENBENCH_TRUSTED_PROXIES` to a **Java regular expression matching the proxy's source IP address as seen by Tomcat**. For example, `OPENBENCH_TRUSTED_PROXIES='172\.30\.0\.4'` trusts that one nginx container; `OPENBENCH_TRUSTED_PROXIES='172\.30\.0\.4|172\.30\.0\.5'` trusts two proxies. This is Tomcat's regex format, not CIDR notation or a comma-separated list. Use stable proxy addresses and escape the dots in IPv4 addresses. An unset or blank value stops start-up with a message naming the variable; a malformed expression also prevents start-up. There is no default trusted private range; do not use a whole private subnet or `.*`.

Mount [`docker/nginx/openbench.conf`](docker/nginx/openbench.conf) as nginx's `/etc/nginx/conf.d/default.conf`, replace `openbench.example.com` with the installation's host name, and mount its PEM certificate chain and private key at `/etc/nginx/tls/fullchain.pem` and `/etc/nginx/tls/privkey.pem`. Put nginx and the application on a private network where `openbench` resolves to the application. Expose nginx's ports 80 and 443; keep the application's port 8080 accessible only to the proxy. The example redirects HTTP to HTTPS with 301 and proxies to `http://openbench:8080`, setting `Host`, `X-Forwarded-For`, and `X-Forwarded-Proto`.

Forwarded headers from other source addresses are ignored. From the trusted proxy, the forwarded client address feeds the sign-in limit and sign-in log, and `X-Forwarded-Proto: https` makes Spring Security send HSTS and the XSRF cookie use `Secure`. Tomcat processes the forwarded-address chain from the proxy end, so a client-supplied prefix cannot replace the client address nginx appends. See [Tomcat's Remote IP Valve](https://tomcat.apache.org/tomcat-10.1-doc/config/valve.html#Remote_IP_Valve). For a local demo behind nginx, use `prod,demo,proxy` and a certificate the browser trusts.

### First Administrator on an empty database

For a new installation, use `prod` alone, without `demo`, against an empty database. Set up TLS and the database connection as above, then supply the first Administrator's credentials (Bash):

```bash
export OPENBENCH_INITIAL_ADMIN_USERNAME=administrator
read -r -s -p 'Initial Administrator password: ' OPENBENCH_INITIAL_ADMIN_PASSWORD
printf '\n'
export OPENBENCH_INITIAL_ADMIN_PASSWORD
mvn spring-boot:run -Dspring-boot.run.profiles=prod
```

Sign in at <https://localhost:8443> with those credentials. The Administrator can open the administration screens and add Teams and Members. The first start creates the `Administration` Team, a Member named `Administrator` with email `administrator@localhost`, and the `ADMIN` role, together in one transaction with system-actor change records. Override the optional variables in the table before starting to choose another Team, display name, or valid email.

After the first successful start, remove the initial-Administrator variables from the deployment's environment or secret configuration. For this shell, after stopping the Maven process:

```sh
unset OPENBENCH_INITIAL_ADMIN_USERNAME OPENBENCH_INITIAL_ADMIN_PASSWORD
unset OPENBENCH_INITIAL_ADMIN_TEAM OPENBENCH_INITIAL_ADMIN_NAME OPENBENCH_INITIAL_ADMIN_EMAIL
```

The Administrator keeps that password: there is no password-change screen. Later starts never reset it. With Members already present, the credentials are ignored with a warning to unset the variables. A half-set username/password pair stops startup; on an empty database, an invalid username, email, name, Team name, or refused password also stops startup with the variable named in the error.

## Web client

The React client is in `web/` and is served by the same process. `mvn verify` builds it into the jar. To work on it with hot reload, run `npm run dev` in `web/` against the running back end. [`web/README.md`](web/README.md) covers its layout, how to add a screen, how to call the API, and how to test it.
