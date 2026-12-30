#!/usr/bin/env bash
# Build the three ARM64 dependencies of the Android launcher, independently of the managed zip.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
work="${1:-$root/bin/android-native}"
jobs="${JOBS:-8}"
ndk="${ANDROID_NDK_ROOT:?Set ANDROID_NDK_ROOT to the Android NDK directory}"
make_cmd=(make)
case "$(uname -s)" in
    MINGW*|MSYS*)
        ndk="$(cygpath -u "$ndk")"
        host=windows-x86_64
        # Git for Windows provides MSYS Perl. Strawberry provides GNU make and missing Perl modules.
        make_cmd=(gmake "SHELL=$(cygpath -ms /usr/bin/sh.exe)")
        ;;
    Linux*) host=linux-x86_64 ;;
    Darwin*) host=darwin-x86_64 ;;
    *) echo "Unsupported NDK host" >&2; exit 1 ;;
esac

export ANDROID_NDK_ROOT="$ndk"
llvm="$ndk/toolchains/llvm/prebuilt/$host/bin"
test -x "$llvm/clang" || { echo "Missing NDK clang in $llvm" >&2; exit 1; }
mkdir -p "$work"
cd "$work"
work="$PWD"

checkout() {
    local dir="$1" repo="$2" commit="$3"
    if [[ ! -e "$dir" ]]; then
        git init -q "$dir"
        git -C "$dir" config core.autocrlf false
        git -C "$dir" fetch --quiet --depth=1 "$repo" "$commit"
        git -C "$dir" checkout --quiet --detach FETCH_HEAD
    fi
    if [[ "$(git -C "$dir" rev-parse HEAD)" != "$commit" ]] || ! git -C "$dir" diff --quiet HEAD; then
        echo "Unexpected or modified sources in $dir. Use a fresh build directory." >&2
        exit 1
    fi
}

checkout Dobby https://github.com/jmpews/Dobby.git b0176de574104726bb68dff3b77ee666300fc338
checkout openssl https://github.com/openssl/openssl.git 938b2b47eb2a7c2d12fd0f23aa14b560249883ca

toolchain="$ndk/build/cmake/android.toolchain.cmake"
dobby_config="$here/dobby-symbols.cmake"
if [[ $host == windows-* ]]; then
    toolchain="$(cygpath -m "$toolchain")"
    dobby_config="$(cygpath -m "$dobby_config")"
fi
cmake -S Dobby -B dobby-build -G Ninja \
    "-DCMAKE_TOOLCHAIN_FILE=$toolchain" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 \
    "-DCMAKE_PROJECT_Dobby_INCLUDE=$dobby_config" \
    -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384,-z,common-page-size=16384"
cmake --build dobby-build --target dobby --parallel "$jobs"

(
    export PATH="$llvm:$PATH"
    if [[ $host == windows-* ]]; then
        perl_lib="${STRAWBERRY_PERL_LIB:-/c/Strawberry/perl/lib}"
        mkdir -p perl/Locale/Maketext
        cp "$perl_lib/Locale/Maketext/Simple.pm" perl/Locale/Maketext/
        cp -R "$perl_lib/ExtUtils" "$perl_lib/Pod" perl/
        export PERL5LIB=../perl
    fi
    cd openssl
    perl Configure android-arm64 -D__ANDROID_API__=28 -g -Wl,--build-id=sha1 \
        -Wl,-z,defs -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
        shared no-tests no-apps no-docs no-module no-legacy --prefix=/system --openssldir=/system/etc/security
    "${make_cmd[@]}" -j"$jobs" 'CC=clang --target=aarch64-linux-android28' CPPFLAGS= build_libs
    test -s crypto/params_idx.c || { echo "Incomplete OpenSSL source generation" >&2; exit 1; }
)

mkdir -p arm64-v8a symbols/arm64-v8a
for library in dobby-build/libdobby.so openssl/libcrypto.so openssl/libssl.so; do
    "$llvm/llvm-objcopy" --only-keep-debug "$library" "symbols/arm64-v8a/${library##*/}.debug"
    "$llvm/llvm-strip" --strip-unneeded "$library" -o "arm64-v8a/${library##*/}"
done
"${PYTHON:-python}" "$here/verify-elf.py" arm64-v8a/lib{dobby,crypto,ssl}.so
echo "Launcher dependencies built in $work/arm64-v8a"
