#!/usr/bin/env bash
# 下载 Tai-e 0.5.4 发行版 jar（约 30MB）到 lib/。
# 如果下载缓慢，可自行到 https://github.com/pascal-lab/Tai-e/releases 下载同名文件放到 lib/。
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p lib
JAR=lib/tai-e-all-0.5.4.jar
URL=https://github.com/pascal-lab/Tai-e/releases/download/v0.5.4/tai-e-all-0.5.4.jar
if [ ! -f "$JAR" ]; then
  echo "downloading $URL ..."
  curl -L --fail --retry 3 -o "$JAR" "$URL"
fi
ls -lh "$JAR"
