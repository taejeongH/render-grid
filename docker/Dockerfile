FROM eclipse-temurin:21-jdk-noble AS build
WORKDIR /source
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY server ./server
COPY worker ./worker
RUN sed -i 's/\r$//' gradlew && chmod +x gradlew
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon :server:test :worker:test :server:bootJar :worker:installDist

FROM eclipse-temurin:21-jre-noble AS blender
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates curl xz-utils libx11-6 libxxf86vm1 libxfixes3 libxi6 \
    libxkbcommon0 libsm6 libice6 libgl1 libegl1 libgomp1 libdbus-1-3 libxrender1 procps \
    && rm -rf /var/lib/apt/lists/*
# 검증된 공식 Linux x64 배포와 체크섬을 고정한다.
RUN test "$(dpkg --print-architecture)" = amd64 \
    && curl -fsSL https://download.blender.org/release/Blender5.2/blender-5.2.3-linux-x64.tar.xz -o /tmp/blender.tar.xz \
    && echo '78486c018b4443efe5e75ab54c290ed8c15abafd249b862c2c9ce2530a918eec  /tmp/blender.tar.xz' | sha256sum -c - \
    && mkdir /opt/blender && tar -xJf /tmp/blender.tar.xz --strip-components=1 -C /opt/blender \
    && rm /tmp/blender.tar.xz
ENV BLENDER_EXECUTABLE=/opt/blender/blender
ENV PATH="/opt/blender:${PATH}"
WORKDIR /app

# 선택적으로 실제 Blender·PostgreSQL 테스트를 실행하는 전용 이미지이다.
FROM blender AS verification
COPY --from=build /opt/java/openjdk /opt/java/openjdk
COPY --from=build /source /source
WORKDIR /source
ENTRYPOINT ["sh", "./gradlew", "--no-daemon"]

FROM blender AS server
COPY --from=build /source/server/build/libs/*-SNAPSHOT.jar /app/server.jar
ENTRYPOINT ["java", "-jar", "/app/server.jar"]

FROM blender AS worker
COPY --from=build /source/worker/build/install/worker/lib /app/lib
COPY scripts/start_memory_isolated_worker.sh /app/start-memory-worker.sh
ENTRYPOINT ["java", "-cp", "/app/lib/*", "io.rendergrid.worker.WorkerApplication"]
