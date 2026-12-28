FROM docker.io/library/debian@sha256:110eb7328fd5fe79e6ffe98b9049db1d444f645f6978f5b3575aefdf998d4dea

RUN rm -f /etc/apt/sources.list.d/* && for s in "debian trixie" "debian trixie-updates" "debian-security trixie-security"; do set -- $s; \
    echo "deb [check-valid-until=no] http://snapshot.debian.org/archive/$1/20261227T000000Z $2 main"; done > /etc/apt/sources.list

RUN apt-get -o Acquire::Retries=5 update && apt-get -o Acquire::Retries=5 install -y --no-install-recommends openjdk-21-jdk-headless ca-certificates curl unzip git python3 make gcc g++ cmake ninja-build meson nasm pkg-config gperf patch perl && rm -rf /var/lib/apt/lists/*

ENV ANDROID_HOME=/opt/android-sdk JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 LANG=C.UTF-8 LC_ALL=C.UTF-8 TZ=UTC

RUN mkdir -p $ANDROID_HOME/cmdline-tools && curl -fsSL https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip -o /tmp/tools.zip \
    && unzip -q /tmp/tools.zip -d $ANDROID_HOME/cmdline-tools && mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest && rm /tmp/tools.zip

RUN yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --licenses > /dev/null \
    && $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager "platforms;android-36" "build-tools;36.0.0" "platform-tools" "ndk;27.2.12479018" "ndk;28.2.13676358" "cmake;3.22.1" > /dev/null

WORKDIR /build/cryptogram
