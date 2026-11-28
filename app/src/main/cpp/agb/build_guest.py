#!/usr/bin/env python3
"""Cross-builds the AGB glibc guest artifacts with the NDK's clang.

The guest lives inside a Linux rootfs (PRoot) on the device, so it cannot use
the NDK sysroot for libc and must not link Android's Bionic libs. This script
therefore builds freestanding:

  * headers: `guest_include/` supplies the four libc headers the sources need,
    `-nostdinc` keeps the Bionic sysroot headers out, and the NDK's own
    `sysroot/usr/include` only provides `vulkan/vulkan_core.h`.
  * libs: the guest links against the glibc/libvulkan shared objects taken from
    the Linux side (`--lib-dir`), never against Bionic.
  * entry point: `guest_start.S` replaces glibc's Scrt1.o, which we do not have.

Outputs (in --out):
  libagb_icd.so   Vulkan ICD loaded by the Linux loader (VK_ICD_FILENAMES)
  agb_demo        demo that renders the triangle through that ICD
  agb_icd.json    ICD manifest pointing at ./libagb_icd.so

Usage:
  py -3 build_guest.py --ndk <ndk-root> --lib-dir <glibc-lib-dir> --out <dir>
"""

import argparse
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SOURCES = ["agb_client.c", "agb_guest_icd.c", "guest_demo.c"]


def host_prebuilt(ndk):
    return os.path.join(ndk, "toolchains", "llvm", "prebuilt",
                        "windows-x86_64" if os.name == "nt" else "linux-x86_64")


def tool(ndk, name):
    exe = name + (".exe" if os.name == "nt" else "")
    path = os.path.join(host_prebuilt(ndk), "bin", exe)
    if not os.path.exists(path):
        sys.exit("missing %s" % path)
    return path


def run(cmd):
    print(" ".join(cmd))
    subprocess.run(cmd, check=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ndk", required=True)
    ap.add_argument("--lib-dir", required=True, action="append",
                    help="directory with libc.so.6/libm.so.6 or libvulkan.so.1; repeatable")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    clang = tool(args.ndk, "clang")
    sysinc = os.path.join(host_prebuilt(args.ndk), "sysroot", "usr", "include")
    os.makedirs(args.out, exist_ok=True)

    common = [
        clang, "--target=aarch64-linux-gnu",
        "-nostdinc",
        "-isystem", os.path.join(HERE, "guest_include"),
        "-isystem", sysinc,
        "-I", HERE,
        "-fPIC", "-O2", "-fno-stack-protector", "-Wall", "-Wextra",
        "-Wno-unused-parameter", "-Wno-missing-field-initializers",
    ]

    objs = []
    for src in SOURCES:
        obj = os.path.join(args.out, os.path.splitext(src)[0] + ".o")
        run(common + ["-c", os.path.join(HERE, src), "-o", obj])
        objs.append(obj)

    start_obj = os.path.join(args.out, "guest_start.o")
    run(common + ["-c", os.path.join(HERE, "guest_start.S"), "-o", start_obj])

    icd = os.path.join(args.out, "libagb_icd.so")
    # -Bsymbolic keeps the ICD's own entry points bound to itself: the loader
    # exports the same names, and ELF interposition would otherwise make the
    # ICD hand back the loader's functions (the loader detects that as
    # infinite recursion and drops the ICD).
    run(common + ["-shared", "-nostdlib", "-fuse-ld=lld",
                  "-Wl,-Bsymbolic", "-Wl,-soname,libagb_icd.so", "-o", icd,
                  objs[0], objs[1]])

    demo = os.path.join(args.out, "agb_demo")
    run(common + ["-nostdlib", "-fuse-ld=lld",
                  "-Wl,--dynamic-linker=/lib/ld-linux-aarch64.so.1",
                  "-Wl,-z,noexecstack",
                  "-o", demo, start_obj, objs[2], objs[0],
                  *[a for d in args.lib_dir for a in ("-L", d)],
                  "-l:libc.so.6", "-l:libm.so.6", "-l:libvulkan.so.1"])

    manifest = os.path.join(args.out, "agb_icd.json")
    with open(manifest, "w", newline="\n") as fh:
        fh.write('{\n'
                 '    "file_format_version": "1.0.0",\n'
                 '    "ICD": {\n'
                 '        "library_path": "./libagb_icd.so",\n'
                 '        "api_version": "1.0.0"\n'
                 '    }\n'
                 '}\n')

    print("built: %s" % ", ".join(os.path.basename(p) for p in (icd, demo, manifest)))


if __name__ == "__main__":
    main()
