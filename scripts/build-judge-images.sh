#!/usr/bin/env bash
# One-time build of the sandbox language images (worker requires them present).
set -euo pipefail
cd "$(dirname "$0")/.."
docker build -t judge-cpp17:latest docker/images/cpp17
docker build -t judge-java17:latest docker/images/java17
docker build -t judge-python3:latest docker/images/python3
echo "judge language images ready"
