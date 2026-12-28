# Stage 1: compile the jar from source
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
# Dependencies get their own layer, so they are only downloaded again when pom.xml changes
COPY pom.xml .
RUN mvn -B dependency:go-offline
COPY src ./src
RUN mvn -B package -DskipTests

# Stage 2: run it on a small JRE-only image
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /build/target/cost-tracking-service-0.0.1-SNAPSHOT.jar app.jar
EXPOSE 8082
ENTRYPOINT ["java", "-jar", "app.jar"]
