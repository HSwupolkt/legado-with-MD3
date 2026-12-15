#!/usr/bin/env bash
# 把 ci/ 里的三段补丁按顺序应用到 3.26.34 源码。
# 用法： bash apply-all-patches.sh /path/to/legado-3.26.34
set -euo pipefail

SRC="${1:-.}"
PATCH_REPO="https://github.com/HSwupolkt/legado-with-MD3.git"

cd "$SRC"
git rev-parse --is-inside-work-tree >/dev/null

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

git fetch "$PATCH_REPO" main --depth=1

echo '[1/3] search OOM fix'
git show FETCH_HEAD:ci/search-oom-fix.patch.gz.b64 | base64 -d | gunzip > "$TMP/1.patch"
git apply --3way "$TMP/1.patch"

echo '[2/3] book source bulk export/import fix'
for part in 00 01 02 03; do
  git show "FETCH_HEAD:ci/book-source-bulk-fix/part-$part"
done | base64 -d | gunzip > "$TMP/2.patch"
echo "d12a75b82f368771f531fd31ebc4996a4d0f9d4bc470627503d930f8c49a7e67  $TMP/2.patch" | sha256sum -c -
git apply --3way "$TMP/2.patch"

echo '[3/3] export test on plain JVM'
git show FETCH_HEAD:ci/book-source-bulk-fix/part-04 | base64 -d | gunzip > "$TMP/3.patch"
echo "e6d7848ee815b59e094199c89aa342e57f41d7755a19e16c7d93180aff67e51b  $TMP/3.patch" | sha256sum -c -
git apply --3way "$TMP/3.patch"

echo 'all patches applied'
