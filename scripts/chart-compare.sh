#!/usr/bin/env bash
# Compares the chart with what datalake-v2 renders today: tests/same_as_datalake.py, which says more.
#
#   scripts/chart-compare.sh [CHECKOUT]      without one, the commit below is fetched into build/
set -euo pipefail
cd "$(dirname "$0")/.."
# What runs in production on 2026-12-25.
commit=99b41ce3dafdf0f062db6fd208a23f5980b4f20a
checkout=${1:-build/datalake-v2}
if [ $# = 0 ] && [ "$(git -C "$checkout" rev-parse HEAD 2>/dev/null)" != "$commit" ]; then
  rm -rf "$checkout"
  git init --quiet "$checkout"
  git -C "$checkout" fetch --quiet --depth 1 https://github.com/agh-alice/datalake-v2.git "$commit"
  git -C "$checkout" checkout --quiet FETCH_HEAD
fi
build/check/bin/python tests/same_as_datalake.py "$checkout"
