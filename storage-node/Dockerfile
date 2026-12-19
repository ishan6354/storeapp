# Use a Java runtime to execute the Spring Boot application.
FROM eclipse-temurin:17-jre

# Set the working directory inside the container.
WORKDIR /app

# Copy the packaged Spring Boot application into the container.
COPY target/*.jar app.jar

# Expose the application's internal port.
EXPOSE 8080

# Start the storage-node application.
ENTRYPOINT ["java", "-jar", "app.jar"]