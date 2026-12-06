#!/usr/bin/env bash
# 저장소의 로컬 Git 훅(.githooks)을 활성화해요.
set -euo pipefail
cd "$(dirname "$0")/.."
chmod +x .githooks/pre-commit .githooks/pre-push
git config core.hooksPath .githooks
echo "로컬 Git 훅을 활성화했어요: $(git config --get core.hooksPath)"
