# Build kit for PCRuntimeParaAndroid runtime binaries.
#
# Stage "box64": cross-compiles box64 for arm64 (aarch64) so it runs on the
# device's Linux rootfs, emulating x86_64 processes (wine included).
# Stage "wine": builds wine natively for x86_64-linux-gnu; box64 will run
# these x86_64 ELF binaries on the arm64 device.
#
# Usage: see build.sh

# ---------------------------------------------------------------------------
# STAGE 1: box64 (aarch64)
# ---------------------------------------------------------------------------
FROM ubuntu:24.04 AS box64

ENV DEBIAN_FRONTEND=noninteractive
ENV BOX64_TAG=${BOX64_TAG:-v0.4.4}

RUN apt-get update && apt-get install -y --no-install-recommends \
        ca-certificates git cmake ninja-build \
        gcc-aarch64-linux-gnu g++-aarch64-linux-gnu \
        file && \
    rm -rf /var/lib/apt/lists/*

RUN git clone --depth 1 --branch "$BOX64_TAG" \
        https://github.com/ptitSeb/box64.git /src/box64

WORKDIR /src/box64/build
RUN cmake .. -G Ninja \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_SYSTEM_NAME=Linux \
        -DCMAKE_SYSTEM_PROCESSOR=aarch64 \
        -DCMAKE_C_COMPILER=aarch64-linux-gnu-gcc \
        -DCMAKE_CXX_COMPILER=aarch64-linux-gnu-g++ && \
    ninja && \
    file box64 && aarch64-linux-gnu-strip box64 && \
    mkdir -p /dist/usr/bin && cp box64 /dist/usr/bin/box64
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# STAGE 2: wine (x86_64, to run under box64)
# ---------------------------------------------------------------------------
FROM ubuntu:24.04 AS wine64-x86_64

ENV DEBIAN_FRONTEND=noninteractive
ENV WINE_TAG=${WINE_TAG:-wine-11.0}

RUN apt-get update && apt-get install -y --no-install-recommends \
        build-essential bison flex gettext pkg-config git ca-certificates \
        libfreetype-dev libfontconfig1-dev \
        libx11-dev libxext-dev libxi-dev libxrandr-dev libxfixes-dev \
        libxcomposite-dev libxdamage-dev libxcursor-dev libxxf86vm-dev \
        libxkbcommon-dev libxcb1-dev \
        libvulkan-dev libegl1-mesa-dev libgl1-mesa-dev mesa-common-dev && \
    rm -rf /var/lib/apt/lists/*

RUN git clone --depth 1 --single-branch --branch "$WINE_TAG" \
        https://github.com/wine-mirror/wine.git /src/wine

WORKDIR /src/wine
RUN ./configure --prefix=/usr --enable-win64 && \
    make "-j$(nproc)" && \
    make install DESTDIR=/wine-stage && \
    mkdir -p /dist/usr && \
    cp -a /wine-stage/usr/bin /dist/usr/ && \
    (cp -a /wine-stage/usr/lib /dist/usr/ 2>/dev/null || true) && \
    chmod 755 /dist/usr/bin/wine /dist/usr/bin/wine64 /dist/usr/bin/wineboot && \
    (find /dist/usr -type f -name '*.so' | xargs -r file | grep "ELF 64-bit" | awk -F: '{print $1}' | xargs -r strip --strip-unneeded || true)
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# PACKAGING
# ---------------------------------------------------------------------------
FROM alpine:3.20

RUN apk add --no-cache tar

WORKDIR /rt
COPY --from=box64 /dist/usr /rt/usr
COPY --from=wine64-x86_64 /dist/usr /rt/usr

# Convenience copies of the launcher binaries
COPY --from=box64 /dist/usr/bin/box64 /out/box64
COPY --from=wine64-x86_64 /dist/usr/bin/wine64 /out/wine64
COPY --from=wine64-x86_64 /dist/usr/bin/wineboot /out/wineboot
COPY --from=wine64-x86_64 /dist/usr/bin/wine /out/wine

# runtime.tar.gz can be un-tarred straight into the launcher's rootfs
RUN tar czf /out/runtime.tar.gz usr && \
    sha256sum /out/runtime.tar.gz > /out/runtime.sha256 && \
    chmod 755 /out/box64 /out/wine /out/wine64 /out/wineboot

CMD ["true"]