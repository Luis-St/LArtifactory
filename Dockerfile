FROM node:26-alpine AS ui

WORKDIR /ui
COPY ui/package.json ui/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY ui ./
RUN npm run build

FROM eclipse-temurin:25-jdk AS build

WORKDIR /app
COPY gradlew gradlew
COPY gradle gradle
COPY build.gradle.kts settings.gradle.kts ./
COPY src src
COPY --from=ui /ui/dist ui/dist

RUN chmod +x gradlew && ./gradlew shadowJar --no-daemon -PskipUi

FROM eclipse-temurin:25-jre-alpine

# The base image is rebuilt less often than Alpine publishes security fixes
RUN apk upgrade --no-cache \
	&& addgroup -S -g 10001 artifactory \
	&& adduser -S -D -H -u 10001 -G artifactory -h /app -s /sbin/nologin artifactory \
	&& mkdir -p /data /backups \
	&& chown artifactory:artifactory /data /backups

WORKDIR /app
COPY --from=build /app/build/libs/*.jar app.jar

# The database password has no default, pass ARTIFACTORY_DB_PASSWORD (and ARTIFACTORY_ADMIN_PASSWORD) at runtime
ENV ARTIFACTORY_PORT=8080
ENV ARTIFACTORY_DB_URL=jdbc:postgresql://localhost:5432/artifactory
ENV ARTIFACTORY_DB_USERNAME=artifactory
ENV ARTIFACTORY_DB_POOL_SIZE=10
ENV ARTIFACTORY_STORAGE_PATH=/data
# Cap the heap at 75 % of the container memory limit, but only keep what is in use:
# below 2 cpus or 2 GB the jvm picks the serial gc, which never returns heap after a load peak,
# g1 with a periodic gc returns unused heap to the os after 30 s idle (like a jvm on a desktop)
ENV JAVA_TOOL_OPTIONS="-XX:+UseG1GC -XX:MaxRAMPercentage=75.0 -XX:G1PeriodicGCInterval=30000 -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 -XX:+ExitOnOutOfMemoryError"

USER artifactory
VOLUME /data
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
	CMD wget -q -O /dev/null "http://localhost:${ARTIFACTORY_PORT}/health" || exit 1

# The zstd decoder for Debian packages (aircompressor) reads memory through sun.misc.Unsafe, allowed explicitly
# so the jvm does not warn about it, until the library moves to the foreign memory api
ENTRYPOINT ["java", "--sun-misc-unsafe-memory-access=allow", "-jar", "app.jar"]
