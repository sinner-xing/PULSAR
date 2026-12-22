#!/bin/bash
set -euo pipefail
bin="${ANDROID_NDK:?NDK r27c directory}/toolchains/llvm/prebuilt/darwin-x86_64/bin"
"$bin/aarch64-linux-android28-clang" -std=c++17 -O3 -Wall -Werror -fPIC -ffreestanding -fno-exceptions -fno-rtti -fno-stack-protector -fno-math-errno -c src/HandWeight.cpp -o "$1/weight.o"
"$bin/ld.lld" -T src/HandWeight.ld --oformat=binary "$1/weight.o" -o "$1/weight.bin"
python3 weight.py "$2" "$1/weight.bin"
