# Efira Viewer in a container, built from this repository: the app's modem code, the viewer and the raw log readers.
# Ready-made: ghcr.io/reyzzxx/efira-viewer (.github/workflows/viewer-image.yml). From source:
#   cd viewer && docker compose up --build        → http://127.0.0.1:8792/viewer
# (or from the root: docker build -f viewer/Dockerfile -t efira-viewer . && docker run -p 127.0.0.1:8792:8792 efira-viewer)

# The app's classes. Android's build tools (aapt2 among them) exist for x86-64 Linux only, so this stage is x86-64 on
# every machine; on ARM it runs emulated (Rosetta on Apple Silicon) and only the jar, which is portable, leaves it.
FROM --platform=linux/amd64 eclipse-temurin:21-jdk AS app
# git: the build asks it for the commit it is made from (none here: "unknown"), and without git it stops; python3:
# build.sh takes the texts of the signalling facts from the app's sources.
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl unzip git python3 \
 && rm -rf /var/lib/apt/lists/*
ENV ANDROID_HOME=/opt/android-sdk
# Command-line tools 22.0 (the plain sdkmanager), then the platform the app compiles against; building accepts the
# Android SDK licences. The NDK is not needed: -PnoModemd leaves out the phone's root helpers.
RUN set -eu; \
    curl -fsS -o /tmp/tools.zip https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip; \
    mkdir -p "$ANDROID_HOME/cmdline-tools"; \
    unzip -q /tmp/tools.zip -d "$ANDROID_HOME/cmdline-tools"; \
    mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"; \
    rm /tmp/tools.zip; \
    yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses > /dev/null; \
    "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-37.0" "build-tools;37.0.0" > /dev/null
WORKDIR /src
COPY android android
# Gradle's downloads stay in a build cache, so a rebuild after pulling new code takes minutes, not a quarter hour.
RUN --mount=type=cache,target=/root/.gradle \
    cd android && ./gradlew --no-daemon --console=plain :app:compileDebugKotlin -PnoModemd=true
COPY viewer viewer
# build.sh takes the Kotlin libraries from that cache.
RUN --mount=type=cache,target=/root/.gradle viewer/build.sh

# The raw log readers, for the machine's own architecture.
FROM eclipse-temurin:21-jdk AS readers
RUN apt-get update \
 && apt-get install -y --no-install-recommends gcc libc6-dev \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY android/modemd android/modemd
COPY viewer/qdss viewer/qdss
RUN cc -O2 -w -I android/modemd -I android/modemd/test/host -o efira-qdss viewer/qdss/efira-qdss.c -lm -lpthread \
 && for reader in efira-sdmread efira-muxread; do \
      cc -O2 -w -D_GNU_SOURCE -I android/modemd -I android/modemd/test/host -o $reader android/modemd/read/$reader.c -lm -lpthread || exit 1; \
    done

FROM eclipse-temurin:21-jre
LABEL org.opencontainers.image.title="Efira Viewer" \
      org.opencontainers.image.source="https://github.com/reyzzxx/efira" \
      org.opencontainers.image.description="Efira Viewer: modem logs in the browser, on your own computer" \
      org.opencontainers.image.licenses="GPL-3.0-only"
COPY --from=app /src/viewer/build/efira-mlog.jar /src/viewer/build/efira-raw.jar /app/
COPY --from=readers /src/efira-qdss /src/efira-sdmread /src/efira-muxread /app/
# In a container it listens on all its interfaces; compose.yaml publishes the port on the host's 127.0.0.1 only.
ENV EFIRA_MLOG_HOST=0.0.0.0 EFIRA_MLOG_BROWSER=0
EXPOSE 8792
CMD ["java", "-jar", "/app/efira-mlog.jar"]
