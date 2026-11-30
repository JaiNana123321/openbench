# syntax=docker/dockerfile:1
# The application image for `docker compose --profile app up --build` (README). The build stage runs
# Maven on JDK 25 without the tests; the frontend-maven-plugin downloads Node into it and builds web/
# into the jar. The runtime stage holds only a JRE and the jar, and runs as a non-root user.

FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /build

# Dependencies first, in their own layer, so a source change does not download them again. The web
# client's profile is inactive here (web/package.json is not copied yet); its plugin and Node come in
# the package step, cached in the same Maven repository mount.
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q dependency:go-offline

COPY web/ web/
COPY src/ src/
RUN --mount=type=cache,target=/root/.m2 \
    --mount=type=cache,target=/root/.npm \
    mvn -B -DskipTests package \
 && cp target/openbench-*.jar /build/app.jar

FROM eclipse-temurin:25-jre
RUN groupadd --system openbench && useradd --system --gid openbench --no-create-home openbench
WORKDIR /app
COPY --from=build /build/app.jar app.jar
USER openbench
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
