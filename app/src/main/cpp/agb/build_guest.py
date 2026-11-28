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
  * entry point: `guest_start.S` / `guest_start_x86_64.S` replace glibc's
    Scrt1.o, which we do not have.

Outputs (in --out):
  libagb_icd.so   Vulkan ICD loaded by the Linux loader (VK_ICD_FILENAMES)
  agb_demo        demo that renders the triangle through that ICD
  agb_icd.json    ICD manifest pointing at ./libagb_icd.so

The x86_64 target builds the same ICD plus `agb_demo`, which is how the Wine /
Box64 path is exercised; the texture demo is aarch64-only for now.

Usage:
  py -3 build_guest.py --ndk <ndk-root> --lib-dir <glibc-lib-dir> --out <dir>
"""

import argparse
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SOURCES = ["agb_client.c", "agb_guest_icd.c", "guest_demo.c", "guest_texture_demo.c",
           "guest_swapchain_demo.c", "guest_bc_demo.c"]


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
    ap.add_argument("--x11-dir",
                    help="directory with the guest libX11.so.6 (aarch64 WSI only); "
                         "the ICD links it for vkCreateXlibSurfaceKHR/XPutImage")
    ap.add_argument("--target", default="aarch64-linux-gnu",
                    choices=["aarch64-linux-gnu", "x86_64-linux-gnu"],
                    help="guest architecture; the x86_64 build is the Wine/Box64 path")
    args = ap.parse_args()

    clang = tool(args.ndk, "clang")
    sysinc = os.path.join(host_prebuilt(args.ndk), "sysroot", "usr", "include")
    os.makedirs(args.out, exist_ok=True)

    common = [
        clang, "--target=%s" % args.target,
        "-nostdinc",
        "-isystem", os.path.join(HERE, "guest_include"),
        "-isystem", sysinc,
        "-I", HERE,
        "-fPIC", "-O2", "-fno-stack-protector", "-Wall", "-Wextra",
        "-Wno-unused-parameter", "-Wno-missing-field-initializers",
    ]

    objs = []
    sources = SOURCES if args.target == "aarch64-linux-gnu" else SOURCES[:3]
    for src in sources:
        obj = os.path.join(args.out, os.path.splitext(src)[0] + ".o")
        run(common + ["-c", os.path.join(HERE, src), "-o", obj])
        objs.append(obj)

    # The ICD scans shader modules; demos do not need the scanner.
    spirv_obj = os.path.join(args.out, "agb_spirv.o")
    run(common + ["-c", os.path.join(HERE, "agb_spirv.c"), "-o", spirv_obj])

    icd = os.path.join(args.out, "libagb_icd.so")
    # The aarch64 ICD presents into X11 (Wine's window lives there), so it links
    # the guest libX11. The x86_64 probe build has no WSI and no X11.
    wsi = []
    if args.target == "aarch64-linux-gnu" and args.x11_dir:
        wsi = ["-L", args.x11_dir, "-l:libX11.so.6"]
    # -Bsymbolic keeps the ICD's own entry points bound to itself: the loader
    # exports the same names, and ELF interposition would otherwise make the
    # ICD hand back the loader's functions (the loader detects that as
    # infinite recursion and drops the ICD).
    run(common + ["-shared", "-nostdlib", "-fuse-ld=lld",
                  "-Wl,-Bsymbolic", "-Wl,-soname,libagb_icd.so", "-o", icd,
                  objs[0], objs[1], spirv_obj] + wsi)

    manifest = os.path.join(args.out, "agb_icd.json")
    with open(manifest, "w", newline="\n") as fh:
        fh.write('{\n'
                 '    "file_format_version": "1.0.0",\n'
                 '    "ICD": {\n'
                 '        "library_path": "./libagb_icd.so",\n'
                 '        "api_version": "1.1.0"\n'
                 '    }\n'
                 '}\n')

    if args.target != "aarch64-linux-gnu":
        start_obj = os.path.join(args.out, "guest_start_x86_64.o")
        run(common + ["-c", os.path.join(HERE, "guest_start_x86_64.S"),
                      "-o", start_obj])
        demo = os.path.join(args.out, "agb_demo")
        run(common + ["-nostdlib", "-fuse-ld=lld",
                      "-Wl,--dynamic-linker=/lib64/ld-linux-x86-64.so.2",
                      "-Wl,-z,noexecstack",
                      "-o", demo, start_obj, objs[2], objs[0],
                      *[a for d in args.lib_dir for a in ("-L", d)],
                      "-l:libc.so.6", "-l:libm.so.6", "-l:libvulkan.so.1"])
        print("built: %s" % ", ".join(os.path.basename(p)
                                      for p in (icd, demo, manifest)))
        return

    start_obj = os.path.join(args.out, "guest_start.o")
    run(common + ["-c", os.path.join(HERE, "guest_start.S"), "-o", start_obj])

    demo = os.path.join(args.out, "agb_demo")
    run(common + ["-nostdlib", "-fuse-ld=lld",
                  "-Wl,--dynamic-linker=/lib/ld-linux-aarch64.so.1",
                  "-Wl,-z,noexecstack",
                  "-o", demo, start_obj, objs[2], objs[0],
                  *[a for d in args.lib_dir for a in ("-L", d)],
                  "-l:libc.so.6", "-l:libm.so.6", "-l:libvulkan.so.1"])

    texture_demo = os.path.join(args.out, "agb_texture_demo")
    run(common + ["-nostdlib", "-fuse-ld=lld",
                  "-Wl,--dynamic-linker=/lib/ld-linux-aarch64.so.1",
                  "-Wl,-z,noexecstack",
                  "-o", texture_demo, start_obj, objs[3], objs[0],
                  *[a for d in args.lib_dir for a in ("-L", d)],
                  "-l:libc.so.6", "-l:libm.so.6", "-l:libvulkan.so.1"])

    swapchain_demo = os.path.join(args.out, "agb_swapchain_demo")
    run(common + ["-nostdlib", "-fuse-ld=lld",
                  "-Wl,--dynamic-linker=/lib/ld-linux-aarch64.so.1",
                  "-Wl,-z,noexecstack",
                  "-o", swapchain_demo, start_obj, objs[4], objs[0],
                  *[a for d in args.lib_dir for a in ("-L", d)],
                  "-l:libc.so.6", "-l:libm.so.6", "-l:libvulkan.so.1"] + wsi)

    bc_demo = os.path.join(args.out, "agb_bc_demo")
    run(common + ["-nostdlib", "-fuse-ld=lld",
                  "-Wl,--dynamic-linker=/lib/ld-linux-aarch64.so.1",
                  "-Wl,-z,noexecstack",
                  "-o", bc_demo, start_obj, objs[5], objs[0],
                  *[a for d in args.lib_dir for a in ("-L", d)],
                  "-l:libc.so.6", "-l:libm.so.6", "-l:libvulkan.so.1"])

    print("built: %s" % ", ".join(os.path.basename(p)
                                  for p in (icd, demo, texture_demo, swapchain_demo,
                                            bc_demo, manifest)))


if __name__ == "__main__":
    main()
