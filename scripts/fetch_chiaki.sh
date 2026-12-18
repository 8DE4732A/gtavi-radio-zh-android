#!/usr/bin/env bash
# 拉取 chiaki-ng 源码（含子模块：jerasure/gf-complete/nanopb 等）
set -euo pipefail
VERSION="${CHIAKI_VERSION:-main}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/vendor/chiaki-ng"
if [ -d "$DEST/lib/.git" ] || [ -f "$DEST/CMakeLists.txt" ]; then
  echo "chiaki-ng 已存在：$DEST"
  exit 0
fi
mkdir -p "$ROOT/vendor"
echo "克隆 chiaki-ng（分支 ${VERSION}，含子模块）..."
git clone --depth 1 --branch "$VERSION" --recurse-submodules https://github.com/chiaki-ng/chiaki-ng.git "$DEST"
echo "chiaki-ng -> $DEST"
