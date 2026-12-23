FROM eclipse-temurin:25-jre-alpine AS runtime
WORKDIR /app
# Builds the cloud-init seed ISO for guest customization.
RUN apk add --no-cache xorriso
COPY services/orchestrator/build/libs/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
