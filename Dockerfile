FROM node:26-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-fund --no-audit
COPY web/ ./
RUN npm run build

FROM eclipse-temurin:25-jdk AS server
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/ gradle/
COPY engine/build.gradle.kts engine/
COPY market/build.gradle.kts market/
COPY browser/build.gradle.kts browser/
COPY server/build.gradle.kts server/
# Downloading is a step of its own, so it can be retried and is reused when only source files change.
RUN for wait in 15 45 90 0; do \
        ./gradlew -q :server:fetchDependencies --no-daemon && exit 0; \
        echo "Download failed, next try in $wait s"; sleep $wait; \
    done; exit 1
COPY engine/ engine/
COPY market/ market/
COPY server/ server/
COPY --from=web /web/dist web/dist
RUN ./gradlew -q :server:bootJar --no-daemon --offline
RUN java -Djarmode=tools -jar server/build/libs/exchange.jar extract --destination /app

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=server /app ./
# A trial start records loaded and linked classes, so that a restart after a crash is quicker.
RUN java -XX:AOTCacheOutput=exchange.aot -Dspring.context.exit=onRefresh \
         -jar exchange.jar --exchange.data-directory=/tmp/trial && rm -rf /tmp/trial
RUN useradd --system exchange && mkdir /data && chown exchange /data
USER exchange
VOLUME /data
ENV DATA_DIRECTORY=/data
EXPOSE 8080
HEALTHCHECK --interval=5s --start-period=30s CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080"]
ENTRYPOINT ["java", "-XX:AOTCache=exchange.aot", "-XX:MaxRAMPercentage=60", "-XX:+ExitOnOutOfMemoryError", "-jar", "exchange.jar"]
