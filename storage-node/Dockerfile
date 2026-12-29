# ============================================================
# STAGE 1: BUILD THE STORAGE NODE APPLICATION
# ============================================================

# Maven 3.10.2 with Java 17.
FROM maven:3.10.2-eclipse-temurin-17 AS builder

WORKDIR /workspace

# Copy Maven project configuration.
COPY pom.xml .

# Copy application source code.
COPY src ./src

# Build the executable Spring Boot JAR.
# Tests are compiled but not executed during the image build.
RUN mvn -B clean package -DskipTests


# ============================================================
# STAGE 2: RUN THE STORAGE NODE APPLICATION
# ============================================================

# Keep the existing lightweight Java runtime.
FROM eclipse-temurin:17-jre

WORKDIR /app

# Copy the JAR produced by the builder stage.
COPY --from=builder \
    /workspace/target/storage-node-0.0.1-SNAPSHOT.jar \
    app.jar

# Expose the application's internal port.
EXPOSE 8080

# Start the storage-node application.
ENTRYPOINT ["java", "-jar", "app.jar"]