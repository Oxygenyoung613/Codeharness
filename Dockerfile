FROM maven:3.9.11-eclipse-temurin-17 AS build

WORKDIR /workspace
COPY . .
RUN mvn --batch-mode --no-transfer-progress -DskipTests package

FROM eclipse-temurin:17-jre-jammy

RUN apt-get update \
    && apt-get install --yes --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system paicli \
    && useradd --system --gid paicli --home-dir /var/lib/paicli --create-home paicli \
    && mkdir --parents /opt/paicli \
    && chown --recursive paicli:paicli /opt/paicli /var/lib/paicli

COPY --from=build /workspace/target/paicli-1.0-SNAPSHOT.jar /opt/paicli/paicli.jar
COPY observability/docker-entrypoint.sh /usr/local/bin/paicli-runtime
RUN chmod 0555 /usr/local/bin/paicli-runtime

USER paicli
WORKDIR /var/lib/paicli
EXPOSE 8080

ENTRYPOINT ["/usr/local/bin/paicli-runtime"]
CMD ["serve", "--http", "--port", "8080"]
