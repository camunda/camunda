#!/usr/bin/env bash
set -euo pipefail

image="${1:?usage: build-image.sh <image>}"

if [ -e /.dockerenv ] || [ -e /run/.containerenv ] || [ -n "${container:-}" ] || [ -n "${KUBERNETES_SERVICE_HOST:-}" ] || grep -Eq 'docker|kubepods|containerd|podman|libpod' /proc/1/cgroup 2>/dev/null; then
  echo "Skipping container CPU test image build: running inside a container." >&2
  exit 0
fi

if [ -n "${CONTAINER_CLI:-}" ]; then
  candidates=("${CONTAINER_CLI}")
else
  candidates=(docker podman)
fi

cli=""
for candidate in "${candidates[@]}"; do
  if command -v "${candidate}" >/dev/null 2>&1 && "${candidate}" info >/dev/null 2>&1; then
    cli="${candidate}"
    break
  fi
done

if [ -z "${cli}" ]; then
  echo "Skipping container CPU test image build: no working Docker or Podman CLI." >&2
  exit 0
fi

exec "${cli}" build -f src/test/resources/container-cpu/Dockerfile -t "${image}" .
