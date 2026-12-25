#!/bin/sh
# Fake container CLI for the image-wiring fixture. BuildDockerImage invokes it as
# <cli> build --target app -f camunda.Dockerfile -t <image> --iidfile <file> --build-arg
# DISTBALL=<path> [.] — it derives the image id from the dist tar's checksum, so changing the
# tar changes the image and the tests depending on it rerun, like a real rebuild would.
set -eu

iidfile=
distball=
while [ $# -gt 0 ]; do
  case "$1" in
    --iidfile) iidfile=$2; shift 2 ;;
    DISTBALL=*) distball=${1#DISTBALL=}; shift ;;
    *) shift ;;
  esac
done

mkdir -p "$(dirname "$iidfile")"
sha256sum "$distball" | cut -d' ' -f1 | sed 's/^/sha256:/' > "$iidfile"
