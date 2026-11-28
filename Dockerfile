FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /source
COPY pom.xml .
COPY src src
RUN mvn -B package

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir /app/logs /app/diagnostics && chown -R 10001:10001 /app
COPY --from=build /source/target/wishlist-service-1.0.0-SNAPSHOT.jar /app/wishlist-service.jar
COPY docker/entrypoint.sh /app/entrypoint.sh
USER 10001
ENV BIND_ADDRESS=0.0.0.0
EXPOSE 8080
ENTRYPOINT ["/bin/sh", "/app/entrypoint.sh"]
