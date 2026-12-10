# Multi-stage build for F2LiveScoring (Judge Terminal PWA + Spring Boot backend)
FROM node:24-alpine AS frontend-build
WORKDIR /frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM maven:3.10.0-eclipse-temurin-27 AS build
ARG APP_VERSION=0.1.0-SNAPSHOT
ARG GIT_COMMIT=unknown
WORKDIR /app
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
COPY --from=frontend-build /frontend/dist ./src/main/resources/static
RUN mvn -B -DskipTests -Drevision=${APP_VERSION} -Df2.git.commit=${GIT_COMMIT} package

FROM eclipse-temurin:17-jre
ARG APP_VERSION=0.1.0-SNAPSHOT
ARG GIT_COMMIT=unknown
LABEL org.opencontainers.image.title="F2LiveScoring" \
      org.opencontainers.image.description="FOSS, self-hostable Live Scoring & Competition Management platform for Functional Fitness / CrossFit events" \
      org.opencontainers.image.source="https://github.com/claudiodemarzo/f2livescoring" \
      org.opencontainers.image.licenses="GPL-3.0-only" \
      org.opencontainers.image.version="${APP_VERSION}" \
      org.opencontainers.image.revision="${GIT_COMMIT}"
WORKDIR /app
RUN addgroup --system app && adduser --system --ingroup app app \
    && mkdir -p /app/data && chown -R app:app /app
COPY --from=build --chown=app:app /app/target/f2livescoring-*.jar app.jar
USER app
EXPOSE 8080
VOLUME ["/app/data"]
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD curl -fsS http://localhost:8080/api/v1/event-config > /dev/null || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
