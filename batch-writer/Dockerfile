# Stage 1: Build des batch-writer mit Maven und JDK 21
FROM maven:3.9.9-eclipse-temurin-21-alpine AS build
WORKDIR /app
COPY batch-writer/pom.xml ./pom.xml
RUN mvn dependency:go-offline -B
COPY batch-writer/src ./src
RUN mvn clean package -DskipTests -B

# Stage 2: Schlankes Laufzeit-Image nur mit JRE 21
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
