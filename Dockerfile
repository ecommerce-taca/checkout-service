FROM eclipse-temurin:25-jre
WORKDIR /app
COPY target/checkout-service-0.1.0-SNAPSHOT.jar /app/checkout-service.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/checkout-service.jar"]
