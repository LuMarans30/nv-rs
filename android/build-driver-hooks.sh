#!/usr/bin/env bash
# Build the adrenotools loader and its hooks for the APK. No GPU drivers are fetched.
set -euo pipefail
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to an Android NDK (tested with r27)}"
libs=$1
assets=$2
work=$3

checkout() {
    local dest=$1 repo=$2 ref=$3
    if [[ ! -d "$dest/.git" ]]; then
        mkdir -p "$dest"
        git -C "$dest" init -q
    fi
    if ! git -C "$dest" cat-file -e "$ref^{commit}" 2>/dev/null; then
        git -C "$dest" fetch --depth 1 "$repo" "$ref"
    fi
    git -C "$dest" checkout -q --detach "$ref"
}

src="$work/adrenotools"
checkout "$src" https://github.com/eden-emulator/libadrenotools.git 6727fe4218b0c28fd9eab214cd0c0b4a99e267ed
checkout "$src/lib/linkernsbypass" https://github.com/bylaws/liblinkernsbypass.git aa3975893d83ef1bc84c321ec60c65fbf1287887
build="$work/cmake"
cmake -S "$(dirname "${BASH_SOURCE[0]}")/driver-hooks" -B "$build" -G Ninja \
    -DADRENOTOOLS_SOURCE_DIR="$src" \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON -DBUILD_SHARED_LIBS=ON -DCMAKE_BUILD_TYPE=Release
cmake --build "$build" --target adrenotools main_hook hook_impl
mkdir -p "$libs/arm64-v8a" "$assets/licenses"
cp "$build/adrenotools/libadrenotools.so" "$build/adrenotools/src/hook/libmain_hook.so" \
    "$build/adrenotools/src/hook/libhook_impl.so" "$libs/arm64-v8a/"
cp "$src/LICENSE" "$assets/licenses/libadrenotools.txt"
cp "$src/lib/linkernsbypass/LICENSE" "$assets/licenses/liblinkernsbypass.txt"
