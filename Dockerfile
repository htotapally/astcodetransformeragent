# ==========================================
# Stage 1: Build the Spring Boot JAR
# ==========================================
FROM maven:3.9.9-eclipse-temurin-21 AS builder

WORKDIR /workspace

# Cache Maven dependencies first for faster rebuilds
COPY pom.xml .
RUN mvn dependency:go-offline -B

# Copy source and build the executable JAR
COPY src ./src
RUN mvn clean package -DskipTests -B

# ==========================================
# Stage 2: Runtime Image (JDK 21 + Maven + Git)
# ==========================================
FROM maven:3.9.9-eclipse-temurin-21-alpine

RUN apk add --no-cache git bash

# Create a non-root user for security
RUN addgroup -S agentgroup && adduser -S agentuser -G agentgroup

WORKDIR /app

COPY --from=builder /workspace/target/*.jar app.jar

# Pre-create /repos AND /home/agentuser/.m2 owned by agentuser so Docker volumes inherit write permissions
RUN mkdir -p /repos /home/agentuser/.m2/repository && chown -R agentuser:agentgroup /app /repos /home/agentuser/.m2

USER agentuser

EXPOSE 8080

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]

