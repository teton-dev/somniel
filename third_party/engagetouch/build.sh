#!/bin/bash
# Somniel: build.sh OUT [extra cflags] builds the subsdk8 NSO (OUT is relative to src/) with the ziglang package's clang and
# lld (pip install ziglang, or set ZIGLANG_PKG to a folder that holds it). Release: bash build.sh ../build/subsdk8
# Log lines in logcat: bash build.sh ../build/subsdk8_log -DTM_LOG
set -e; cd "$(dirname "$0")/src"; [ -n "$ZIGLANG_PKG" ] && export PYTHONPATH="$ZIGLANG_PKG"
O=../build/obj; mkdir -p $O; Z="python -m ziglang"
CF="$2 --target=aarch64-none-elf -march=armv8-a -O2 -fPIC -ffreestanding -fno-builtin -nostdlib -fno-stack-protector -fvisibility=default -mno-outline-atomics -fno-asynchronous-unwind-tables -ffunction-sections -fno-plt -ffixed-x18 -Wall -Wno-unused-function -Wno-unused-variable"
$Z clang $CF -c start.S -o $O/start.o
$Z clang $CF -c main.c -o $O/main.o
$Z ld.lld -shared -T link.ld --no-undefined-version -z now --hash-style=both $O/start.o $O/main.o -o $O/touchmod.elf --unresolved-symbols=ignore-all -soname subsdk8
python elf2nso.py $O/touchmod.elf "$1"
