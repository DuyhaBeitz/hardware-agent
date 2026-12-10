# ---- build stage ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# Download dependencies first so they are cached when only the source changes
COPY pom.xml .
RUN mvn -q dependency:go-offline

COPY src ./src
RUN mvn -q package -DskipTests

# ---- runtime stage ----
# Not alpine: OSHI uses JNA, which needs glibc
FROM eclipse-temurin:21-jre
WORKDIR /app

COPY --from=build /build/target/hardware-agent-1.0.jar agent.jar

EXPOSE 8081

# The agent is tiny, 64 MB of heap is plenty. Append a port number to change the default 8081.
ENTRYPOINT ["java", "-Xmx64m", "-jar", "agent.jar"]