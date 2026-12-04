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
USER app

# MaxRAMPercentage sizes the heap from the container's memory limit instead of the host's RAM.
# UTC keeps timestamps independent of the host zone.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -Duser.timezone=UTC"
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
