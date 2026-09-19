#!/usr/bin/env bash
# Copies a freshly built box64/wine set into a launcher rootfs.
#
# Usage:
#   ./install-to-rootfs.sh <rootfs_dir>
#
# It unpacks dist/runtime.tar.gz (usr/...) over the rootfs and grants
# execute permission on the launcher binaries. Idempotent.
set -euo pipefail

cd "$(dirname "$0")"
ROOTFS="${1:-}"

if [[ -z "${ROOTFS}" ]]; then
    echo "Uso: $0 <ruta_al_rootfs>" >&2
    exit 1
fi
if [[ ! -d "${ROOTFS}/bin" && ! -d "${ROOTFS}/usr/bin" ]]; then
    echo "Aviso: ${ROOTFS} no parece un rootfs (falta bin/ o usr/bin)." >&2
fi

echo "==> Unpacking usr/ into ${ROOTFS}"
tar -xzf dist/runtime.tar.gz -C "${ROOTFS}"

echo "==> Marking executables"
chmod 755 \
    "${ROOTFS}/usr/bin/box64" \
    "${ROOTFS}/usr/bin/wine" \
    "${ROOTFS}/usr/bin/wine64" \
    "${ROOTFS}/usr/bin/wineboot"

echo "==> binarios instalados:"
ls -l "${ROOTFS}/usr/bin"/box64 "${ROOTFS}/usr/bin"/wine64 "${ROOTFS}/usr/bin"/wineboot