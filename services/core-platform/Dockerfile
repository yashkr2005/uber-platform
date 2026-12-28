# =============================================================================
# The image of core-platform: Java, our classes, their libraries, and nothing else. No
# shell, no package manager, no curl: whoever gets in finds no tools. Runs as a user
# without rights (65532) and with a read-only disk.
#
#   docker build -f services/core-platform/Dockerfile -t uber/core-platform .   (make images)
#
# The base images are named with their checksum: a tag can be moved to something else,
# a checksum cannot.
# =============================================================================
FROM maven:3.9.16-eclipse-temurin-25@sha256:93b8a14ea2f412782e4e842651273b4d903e35cc496284f178fbbe2d67d00976 AS build
WORKDIR /repo/services/core-platform
COPY api /repo/api
COPY services/core-platform/pom.xml ./
COPY services/core-platform/src/main src/main
# The tests have run before (make core-test, CI). The cache keeps the libraries between builds.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -q -Dmaven.test.skip=true package \
 && mv target/core-platform-*.jar core-platform.jar \
 && java -Djarmode=tools -jar core-platform.jar extract --layers --destination /layers

FROM gcr.io/distroless/java25-debian13:nonroot@sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca
WORKDIR /app
# The libraries first: they are 99% of the size and rarely change, so a new version of ours
# is a download of some hundred kilobytes.
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
USER 65532:65532
# Many small arenas of the C library waste memory with so many threads.
ENV MALLOC_ARENA_MAX=2
EXPOSE 8080 8081
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --start-interval=3s --retries=3 \
  CMD ["java", "-Xmx16m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-cp", "core-platform.jar", "com.uber.HealthCheck"]
# Java is process 1 and gets the stop signal itself: it finishes running requests first (30 s,
# so give it 45). Out of memory, it ends and is started again, instead of going on half dead.
# (No heap dump: it would hold phone numbers and keys.)
# Java needs much more than its heap: classes, compiled code, threads, network buffers. Each has a limit
# here, so that all of them together fit into the container (mem_limit in docker-compose.prod.yml).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=45", "-XX:ReservedCodeCacheSize=128m", "-XX:MaxDirectMemorySize=64m", "-XX:+UseG1GC", "-XX:+ExitOnOutOfMemoryError", "-cp", "core-platform.jar"]
CMD ["com.uber.CorePlatformApplication"]
