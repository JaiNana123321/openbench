# OpenBench

### Collaborators:

Jai Nana - jai.nana.rsa@gmail.com
Yerassyl Shnazbaev - yerassyl.shnazbaev06@gmail.com
Brian Lujan - brianlujan@outlook.com
Fotih Turopov - fotihturopov@gmail.com


An internal resource marketplace: a Team's Manager posts one Request for people, Exclusive resources such as rooms, and Metered capacity such as GPU hours, and the system allocates each line under its Allocation Class and settles it in credits.

The specification (SRS, design document, ADRs) is in [`docs/`](docs/README.md); the domain vocabulary is in [`CONTEXT.md`](CONTEXT.md).

## Prerequisites

- Either Nix with direnv (`direnv allow` loads JDK 25, Maven, Node 24, and psql 16 from `flake.nix`), or JDK 25 and Maven 3.9.
- Docker. The tests start PostgreSQL 16 with Testcontainers, and the application starts it from `compose.yaml`.

## Run the tests

```sh
mvn verify
```

This runs the unit tests, the integration tests on PostgreSQL 16 with the production migrations, and the ArchUnit test of the module rules. When `web/package.json` exists, the build also installs Node, runs `npm ci` and `npm run build` in `web/`, and packs the client into the jar; add `-Dskip.npm -Dskip.installnodenpm` to skip that.

`mvn verify` also gates server coverage with JaCoCo (report in `target/site/jacoco/`) and writes the functional test case run report to `target/test-cases/report.md`; `npm --prefix web run coverage` runs the client tests with coverage. See [TESTING.md](TESTING.md) for the reports, running a test case by hand, the manual run record, and how to file a defect.

## Run the application with demo data

```sh
mvn spring-boot:run -Dspring-boot.run.profiles=demo
```

Spring Boot starts the database from `compose.yaml`, Flyway migrates it, and the `demo` profile adds the demo world's seed data (`src/main/resources/db/demo`). The application listens on [http://localhost:8080](http://localhost:8080); the API is under `/api`, and its OpenAPI document is at `/api/docs` (browsable at `/api/docs/ui` once signed in). Stopping the application stops the database container and keeps its data; `docker compose down` removes it.

The seed posts each Team's Grant for the Period containing the day the database is created. When a Period (a calendar month) ends, the rollover job expires each Team's unspent granted credits, keeps earned credits, and posts the next Period's planned Grant. It runs at 00:05 company time, and at start-up for a boundary the application missed while stopped.

If Flyway refuses to start, run `docker compose down -v` and start again, which recreates the database. Flyway refuses in two cases:

- a migration's checksum differs from the one it applied, as happened when the seed changed on 2026-11-07;
- a migration is numbered below the last one it applied. Branches are merged in the order they finish, so a migration can land after a higher-numbered one.

A quick check from the command line:

```sh
curl -s -c jar -b jar http://localhost:8080/api/me                       # 401, sets XSRF-TOKEN
TOKEN=$(awk '$6 == "XSRF-TOKEN" { print $7 }' jar)
curl -s -c jar -b jar -H "X-XSRF-TOKEN: $TOKEN" -d username=alice -d password=demo http://localhost:8080/api/login
curl -s -c jar -b jar http://localhost:8080/api/me                       # 200, Alice
```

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

## Configuration

Settings come from `src/main/resources/application.yaml` and can be overridden with environment variables:

| Variable                                                                                  | Meaning                                                                                                                                                        | Default               |
| ----------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------- |
| `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | The database. In production the application connects as `openbench_app` and Flyway as the schema owner (`SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD`). | from `compose.yaml` |
| `OPENBENCH_ZONE`                                                                        | The company time zone                                                                                                                                          | `America/New_York`  |
| `SERVER_SERVLET_SESSION_COOKIE_SECURE`                                                  | Mark the session cookie `Secure`; set it to `true` behind HTTPS                                                                                            | `false`             |
| `OPENBENCH_JOBS_ENABLED`                                                                  | Run the scheduled jobs (every minute, lapsed Objection Windows and then waitlist expiry; daily, the Period rollover) and the rollover catch-up at start-up     | `true`                |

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

## Web client

The React client is in `web/` and is served by the same process. `mvn verify` builds it into the jar. To work on it with hot reload, run `npm run dev` in `web/` against the running back end. [`web/README.md`](web/README.md) covers its layout, how to add a screen, how to call the API, and how to test it.
