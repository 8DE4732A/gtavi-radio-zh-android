#!/usr/bin/env bash
# 为 Android arm64-v8a 交叉编译 chiaki-ng 及其依赖，产物安装到 vendor/chiaki-android/arm64-v8a/；脚本可重复执行，已有产物则跳过。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CHIAKI_SRC="$ROOT/vendor/chiaki-ng"
PREFIX="${CHIAKI_DIST_DIR:-$ROOT/vendor/chiaki-android/arm64-v8a}"
case "$PREFIX" in /|""|"$HOME"|"$HOME/") echo "错误：CHIAKI_DIST_DIR 不能是空路径、/ 或用户根目录：$PREFIX" >&2; exit 1 ;; esac
say() { printf '\n=== %s ===\n' "$*"; }
die() { echo "错误：$1" >&2; exit 1; }
fail() { echo "错误：$1，详见 $2" >&2; tail -30 "$2" >&2 2>/dev/null || true; exit 1; }
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ]; then SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"; [ -d "$SDK/ndk" ] && NDK="$(find "$SDK/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)"; fi
if [ -z "$NDK" ] || { [ ! -x "$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/clang" ] && [ ! -x "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang" ]; }; then die "找不到 NDK。请设置 ANDROID_NDK_HOME 或 ANDROID_NDK_ROOT。"; fi
[ -f "$CHIAKI_SRC/CMakeLists.txt" ] || die "未找到 chiaki-ng 源码，请先运行 scripts/fetch_chiaki.sh。"
command -v protoc >/dev/null 2>&1 || die "需要 protoc（chiaki 的 nanopb 生成步骤依赖它）。请安装 protobuf 后重试。"
command -v pkg-config >/dev/null 2>&1 || die "需要 pkg-config。"
JOBS="${JOBS:-$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)}"
PYTHON_BIN="${PYTHON:-python3}"
[ -x "$ROOT/.build-logs/chiaki-venv/bin/python" ] && PYTHON_BIN="$ROOT/.build-logs/chiaki-venv/bin/python"
command -v "$PYTHON_BIN" >/dev/null 2>&1 || die "需要 python3（nanopb 生成步骤依赖它）。"
"$PYTHON_BIN" -c "import google.protobuf" >/dev/null 2>&1 || die "$PYTHON_BIN 缺少 google.protobuf（nanopb 生成需要）。可执行：python3 -m venv .build-logs/chiaki-venv && .build-logs/chiaki-venv/bin/pip install protobuf grpcio-tools"
API="${ANDROID_API:-26}"
HOST_TAG="darwin-x86_64"; [ -d "$NDK/toolchains/llvm/prebuilt/$HOST_TAG" ] || HOST_TAG="linux-x86_64"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CC="$TOOLCHAIN/aarch64-linux-android$API-clang"
CXX="$TOOLCHAIN/aarch64-linux-android$API-clang++"
SRCDIR="$ROOT/vendor/deps-src"
LOGDIR="$ROOT/.build-logs/chiaki-android"
mkdir -p "$PREFIX/lib/pkgconfig" "$PREFIX/include" "$LOGDIR"
# 公共 CMake toolchain 参数（交叉编译到 Android arm64）
CMAKE_ARGS=(
  -DCMAKE_SYSTEM_NAME=Android -DCMAKE_SYSTEM_VERSION="$API" -DCMAKE_ANDROID_ARCH_ABI=arm64-v8a -DCMAKE_ANDROID_NDK="$NDK"
  -DCMAKE_C_COMPILER="$CC" -DCMAKE_CXX_COMPILER="$CXX" -DCMAKE_INSTALL_PREFIX="$PREFIX"
  -DCMAKE_POLICY_VERSION_MINIMUM=3.5 -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DTHREADS_PREFER_PTHREAD_FLAG=OFF -DCMAKE_HAVE_LIBC_PTHREAD=TRUE -DPTHREAD_CREATE_IN_LIBC=TRUE
)
fetch_src() {
  local name="$1" url="$2" strip="$3" dir="$SRCDIR/$1"
  if [ -f "$dir/CMakeLists.txt" ] || [ -f "$dir/configure" ]; then echo "$name 源码已存在：$dir"; return 0; fi
  mkdir -p "$dir"; curl -fsSL --retry 3 -o "$LOGDIR/$name.tar.gz" "$url" || { echo "下载 $name 失败" >&2; return 1; }
  rm -rf "$dir" && mkdir -p "$dir"
  tar -xzf "$LOGDIR/$name.tar.gz" -C "$dir" --strip-components="$strip"
}
# 通用 CMake 依赖：已安装则跳过，否则下载源码并 configure/build/install
cmake_dep() {
  local name="$1" url="$2" strip="$3" lib="$4"; shift 4; say "$name"
  if [ -f "$PREFIX/lib/$lib" ]; then echo "$name 已安装，跳过"; return 0; fi
  fetch_src "$name" "$url" "$strip"
  local src="$SRCDIR/$name" log="$LOGDIR/$name.log"
  cmake -B "$src/build-android" -S "$src" "${CMAKE_ARGS[@]}" -DBUILD_SHARED_LIBS=OFF "$@" >"$log" 2>&1 || fail "$name configure" "$log"
  cmake --build "$src/build-android" -j"$JOBS" >>"$log" 2>&1 || fail "$name build" "$log"
  cmake --install "$src/build-android" >>"$log" 2>&1 || fail "$name install" "$log"
  ls -lh "$PREFIX/lib/$lib"
}
cmake_dep json-c https://github.com/json-c/json-c/archive/refs/tags/json-c-0.17-20230812.tar.gz 1 libjson-c.a \
  -DBUILD_STATIC_LIBS=ON -DBUILD_TESTING=OFF -DDISABLE_WERROR=ON -DCMAKE_C_FLAGS="-Wno-error"
cmake_dep miniupnpc https://github.com/miniupnp/miniupnp/archive/refs/tags/miniupnpc_2_2_8.tar.gz 2 libminiupnpc.a \
  -DUPNPC_BUILD_STATIC=ON -DUPNPC_BUILD_SHARED=OFF -DUPNPC_BUILD_TESTS=OFF -DUPNPC_BUILD_SAMPLE=OFF
printf 'prefix=%s\nexec_prefix=${prefix}\nlibdir=${prefix}/lib\nincludedir=${prefix}/include\n\nName: miniupnpc\nDescription: UPnP client\nVersion: 2.2.8\nLibs: -L${libdir} -lminiupnpc\nCflags: -I${includedir}\n' "$PREFIX" > "$PREFIX/lib/pkgconfig/miniupnpc.pc"
cmake_dep libevent https://github.com/libevent/libevent/releases/download/release-2.1.12-stable/libevent-2.1.12-stable.tar.gz 1 libevent.a \
  -DEVENT__DISABLE_OPENSSL=ON -DEVENT__DISABLE_REGRESS=ON -DEVENT__DISABLE_SAMPLES=ON -DEVENT__DISABLE_BENCHMARK=ON -DEVENT__LIBRARY_TYPE=STATIC
# OpenSSL 3.x（使用自带的 android-arm64 target，不走 CMake）
build_openssl() {
  say openssl; [ -f "$PREFIX/lib/libcrypto.a" ] && { echo "openssl 已安装，跳过"; return 0; }
  fetch_src openssl https://github.com/openssl/openssl/archive/refs/tags/openssl-3.0.15.tar.gz 1
  local log="$LOGDIR/openssl.log"; (
    cd "$SRCDIR/openssl"
    export PATH="$TOOLCHAIN:$PATH" ANDROID_NDK_ROOT="$NDK"
    ./Configure android-arm64 no-shared no-tests --prefix="$PREFIX" --openssldir="$PREFIX/ssl" -D__ANDROID_API__="$API" >"$log" 2>&1 || fail "openssl configure" "$log"
    make -j"$JOBS" >>"$log" 2>&1 || fail "openssl build" "$log"
    make install_sw >>"$log" 2>&1 || fail "openssl install" "$log"
  )
  ls -lh "$PREFIX/lib/libcrypto.a"
}
build_openssl
# curl 8.10.1（带 WebSocket，chiaki 的 CURL::libcurl 需要 HTTP/HTTPS/WS/WSS 组件）
build_curl() {
  say curl; [ -f "$PREFIX/lib/libcurl.a" ] && { echo "curl 已安装，跳过"; return 0; }
  fetch_src curl https://github.com/curl/curl/releases/download/curl-8_10_1/curl-8.10.1.tar.gz 1
  local log="$LOGDIR/curl.log" pc
  cmake -B "$SRCDIR/curl/build-android" -S "$SRCDIR/curl" "${CMAKE_ARGS[@]}" \
    -DBUILD_SHARED_LIBS=OFF -DBUILD_CURL_EXE=OFF -DCURL_USE_OPENSSL=ON -DOPENSSL_ROOT_DIR="$PREFIX" \
    -DOPENSSL_INCLUDE_DIR="$PREFIX/include" -DOPENSSL_CRYPTO_LIBRARY="$PREFIX/lib/libcrypto.a" -DOPENSSL_SSL_LIBRARY="$PREFIX/lib/libssl.a" \
    -DCURL_CA_BUNDLE=none -DUSE_LIBIDN2=OFF -DCURL_USE_LIBPSL=OFF -DENABLE_WEBSOCKETS=ON \
    -DCURL_DISABLE_LDAP=ON -DCURL_DISABLE_TELNET=ON -DCURL_DISABLE_FTP=ON -DCURL_DISABLE_RTSP=ON -DCURL_DISABLE_SMB=ON \
    -DCURL_DISABLE_SMTP=ON -DCURL_DISABLE_POP3=ON -DCURL_DISABLE_IMAP=ON -DCURL_DISABLE_GOPHER=ON >"$log" 2>&1 || fail "curl configure" "$log"
  cmake --build "$SRCDIR/curl/build-android" -j"$JOBS" >>"$log" 2>&1 || fail "curl build" "$log"
  cmake --install "$SRCDIR/curl/build-android" >>"$log" 2>&1 || fail "curl install" "$log"
  pc="$(find "$PREFIX" -name "libcurl.pc" | head -1)"
  if [ -n "$pc" ] && [ "$pc" != "$PREFIX/lib/pkgconfig/libcurl.pc" ]; then cp "$pc" "$PREFIX/lib/pkgconfig/libcurl.pc"; fi
  ls -lh "$PREFIX/lib/libcurl.a"
}
build_curl
cmake_dep opus https://github.com/xiph/opus/releases/download/v1.5.2/opus-1.5.2.tar.gz 1 libopus.a \
  -DOPUS_BUILD_SHARED_LIBRARY=OFF -DOPUS_BUILD_TESTING=OFF -DOPUS_BUILD_PROGRAMS=OFF
# chiaki-lib：系统依赖来自 PREFIX，jerasure/nanopb/gf-complete 来自源码自带子模块
build_chiaki() {
  say chiaki-lib
  if [ -f "$PREFIX/lib/libchiaki.a" ] && [ -f "$PREFIX/include/chiaki/session.h" ]; then echo "chiaki-lib 已安装，跳过"; return 0; fi
  local log="$LOGDIR/chiaki.log" lib found
  export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig" CMAKE_PREFIX_PATH="$PREFIX"
  cmake -B "$CHIAKI_SRC/build-android" -S "$CHIAKI_SRC" "${CMAKE_ARGS[@]}" \
    -DCMAKE_PREFIX_PATH="$PREFIX" -DPython_EXECUTABLE="$PYTHON_BIN" -DPYTHON_EXECUTABLE="$PYTHON_BIN" -DPKG_CONFIG_EXECUTABLE="$(command -v pkg-config)" \
    -DCHIAKI_ENABLE_TESTS=OFF -DCHIAKI_ENABLE_CLI=OFF -DCHIAKI_ENABLE_GUI=OFF -DCHIAKI_ENABLE_SETSU=OFF -DCHIAKI_ENABLE_ANDROID=OFF \
    -DCHIAKI_ENABLE_FFMPEG_DECODER=OFF -DCHIAKI_ENABLE_PI_DECODER=OFF -DCHIAKI_ENABLE_STEAM_SHORTCUT=OFF -DCHIAKI_ENABLE_STEAMDECK_NATIVE=OFF \
    -DCHIAKI_LIB_ENABLE_OPUS=ON -DCHIAKI_LIB_ENABLE_MBEDTLS=OFF -DCHIAKI_USE_SYSTEM_CURL=ON -DCURL_LIBRARY="$PREFIX/lib/libcurl.a" -DCURL_INCLUDE_DIR="$PREFIX/include" \
    -DOpus_INCLUDE_DIRS="$PREFIX/include" -DOpus_LIBRARIES="$PREFIX/lib/libopus.a" -DOPENSSL_ROOT_DIR="$PREFIX" -DOPENSSL_INCLUDE_DIR="$PREFIX/include" \
    -DOPENSSL_CRYPTO_LIBRARY="$PREFIX/lib/libcrypto.a" -DOPENSSL_SSL_LIBRARY="$PREFIX/lib/libssl.a" -DCHIAKI_USE_SYSTEM_NANOPB=OFF -DCHIAKI_USE_SYSTEM_JERASURE=OFF >"$log" 2>&1 || fail "chiaki configure" "$log"
  cmake --build "$CHIAKI_SRC/build-android" --target chiaki-lib -j"$JOBS" >>"$log" 2>&1 || fail "chiaki build" "$log"
  # 手动安装头文件与静态库到 PREFIX（upstream install 规则会带上无关 target）
  mkdir -p "$PREFIX/include/chiaki" "$PREFIX/lib"
  cp -R "$CHIAKI_SRC/lib/include/chiaki/." "$PREFIX/include/chiaki/"
  cp -R "$CHIAKI_SRC/build-android/lib/include/chiaki/." "$PREFIX/include/chiaki/" 2>/dev/null || true
  for lib in chiaki protobuf-nanopb jerasure gf_complete; do
    found="$(find "$CHIAKI_SRC/build-android" -name "lib${lib}.a" | head -1)"
    [ -n "$found" ] && cp "$found" "$PREFIX/lib/lib${lib}.a"
  done
  ls -lh "$PREFIX/lib/libchiaki.a" "$PREFIX/include/chiaki/session.h"
}
build_chiaki
say 完成
echo "产物目录：$PREFIX"
echo "构建 APK 时追加：-PGAMESUB_HAS_CHIAKI=true -PCHIAKI_DIST_DIR=$PREFIX"
