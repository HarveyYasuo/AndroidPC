#!/usr/bin/env bash
# Builds the runtime binaries (box64 arm64 + wine x86_64) and copies the
# artefacts to ./dist.
#
# Requires a Linux host with Docker (or WSL2 with Docker).
#
# Usage:
#   BOX64_TAG=v0.4.4 WINE_TAG=wine-11.0 ./build.sh
#
# Outputs:
#   dist/box64     dist/wine64     dist/wineboot     dist/wine
#   dist/runtime.tar.gz   dist/runtime.sha256        <- unpack into the rootfs
set -euo pipefail

cd "$(dirname "$0")"

IMAGE="pcruntime-build:latest"
BOX64_TAG="${BOX64_TAG:-v0.4.4}"
WINE_TAG="${WINE_TAG:-wine-11.0}"

echo "==> Building image (box64 ${BOX64_TAG}, wine ${WINE_TAG})"
docker build --progress=plain \
    --build-arg BOX64_TAG="${BOX64_TAG}" \
    --build-arg WINE_TAG="${WINE_TAG}" \
    -t "${IMAGE}" .

mkdir -p dist

echo "==> Extracting outputs"
CONTAINER="pcruntime-build-extract"
docker rm -f "${CONTAINER}" >/dev/null 2>&1 || true
docker create --name "${CONTAINER}" "${IMAGE}"
for f in box64 wine wine64 wineboot runtime.tar.gz runtime.sha256; do
    docker cp "${CONTAINER}:/out/${f}" "dist/${f}"
done
docker rm -f "${CONTAINER}" >/dev/null 2>&1 || true

echo "==> Verify"
file ./dist/box64 ./dist/wine64 ./dist/wineboot
sha256sum -c dist/runtime.sha256

cat <<'EOF'

Listo. Para instalarlos en el rootfs del launcher:

    ./install-to-rootfs.sh <ruta_al_rootfs>
    # p. ej.  ./install-to-rootfs.sh /storage/emulated/0/pcrt/runtime/rootfs

La app espera ademas el binario PRoot en runtime/proot
(no se compila aqui; cualquier build GNU/Linux arm64 de PRoot es valido).
EOF