# syntax=docker/dockerfile:1

# ---- Build stage: compile the fat jar with the Maven wrapper (same Maven version as local/CI).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace

# Copy only the build descriptors first so the dependency layer is cached
# until pom.xml changes, not on every source edit.
COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline

COPY src src
# Tests are not run here: they need Docker (Testcontainers) and run in `./mvnw verify` and CI instead.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q package -DskipTests

# ---- Runtime stage: JRE only, no build tools, runs as a non-root user.
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --no-create-home app
WORKDIR /app
COPY --from=build /workspace/target/seat-reservation-engine-*.jar app.jar

# Faster startup with class data sharing (CDS). On a tiny free-tier CPU, a JVM spends most of
# its startup loading and verifying thousands of classes. Here they are loaded once at build
# time and saved to app.jsa; at runtime the JVM maps that file instead of redoing the work.
#  1. Unpack the jar (CDS needs a plain classpath, not classes nested inside a jar).
#  2. A training run starts the application context and exits right after it is ready
#     (spring.context.exit=onRefresh). No database or Redis is needed: migrations, the expiry
#     sweeper and the demo seeder are switched off for this run, and nothing else connects
#     before the first request.
# If the archive can't be used at runtime (other JVM, other flags), the JVM just starts the
# normal way, so this can only make startup faster, never break it.
RUN java -Djarmode=tools -jar app.jar extract --destination extracted \
 && rm app.jar \
 && java -XX:ArchiveClassesAtExit=extracted/app.jsa -Dspring.context.exit=onRefresh \
         -Duser.timezone=UTC -Dspring.flyway.enabled=false -Dreservation.expiry.sweeper-enabled=false \
         -Dreservation.demo.enabled=false -jar extracted/app.jar \
 && chown -R app extracted
USER app

# MaxRAMPercentage sizes the heap from the container's memory limit instead of the host's RAM.
# A host can replace JAVA_TOOL_OPTIONS with flags for its own instance size (set in the host's
# environment settings); the time zone is on the command line so that never drops it.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
EXPOSE 8080
ENTRYPOINT ["java", "-Duser.timezone=UTC", "-XX:SharedArchiveFile=extracted/app.jsa", "-jar", "extracted/app.jar"]
