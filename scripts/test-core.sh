#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mapfile -d '' sources < <(find core/src -name '*.kt' -print0)
kotlinc "${sources[@]}" -jvm-target 17 -include-runtime -d "$tmp/core-tests.jar"
java -jar "$tmp/core-tests.jar"
