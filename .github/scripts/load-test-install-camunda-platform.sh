#!/usr/bin/env bash
# owner: @camunda/reliability-testing
#
# Builds the Helm value overrides for both the Camunda platform and the load-tester
# deployments from the workflow's inputs, then runs `make install`/`make install-stable`
# against the rendered load-test folder. Centralized here because the override logic
# branches on several independent, optional inputs (custom vs. Docker Hub images per
# component, read benchmarks, Optimize metrics, user-supplied Helm values, whether the
# metrics-exporter image has its own tag).
#
# Usage: load-test-install-camunda-platform.sh <namespace> <install-target> <image-tag> \
#          <image-repository> <image-registry> <camunda-repo> <optimize-repo> \
#          <perform-read-benchmarks> <enable-optimize> <enable-optimize-metrics> \
#          <enable-chaos> <physical-tenant-count> [OPTIONS]
#
#   namespace                  Load-test namespace (also the setup folder name)
#   install-target             Make target to run (install or install-stable)
#   image-tag                  Calculated image tag for the orchestration, starter and worker images,
#                              and for the Optimize image when it is built from source
#   image-repository           Repository for the load-tester (starter/worker) images
#   image-registry             Registry for the orchestration/optimize images
#   camunda-repo               Repository for the orchestration image
#   optimize-repo              Repository for the optimize image (custom build path)
#   perform-read-benchmarks    Run continuous read benchmarks (true/false)
#   enable-optimize            Whether Optimize is part of this deployment (true/false)
#   enable-optimize-metrics    Enable the load-tester Optimize report-evaluation meter (true/false)
#   enable-chaos               Enable chaos-killer (true/false)
#   physical-tenant-count      Number of extra physical tenants (pt1..ptN) to deploy (0 = disabled)
#
# Options (all optional, empty by default):
#   --optimize-tag TAG            Explicit Optimize image tag (empty to use the built image)
#   --orchestration-tag TAG       Explicit orchestration image tag (empty to use image-tag)
#   --identity-tag TAG            Explicit Identity image tag (empty to use the chart default)
#   --connectors-tag TAG          Explicit Connectors image tag (empty to use the chart default)
#   --metrics-exporter-tag TAG    Explicit metrics exporter image tag (empty to use the chart default)
#   --physical-tenant-profiles VALUE  Per-tenant "<starter-rate>:<worker-replicas>" entries for pt1..ptN
#   --load-test-load VALUE        Extra --set args for the load-tester Helm chart
#   --platform-helm-values VALUE  Extra --set args for the platform Helm chart
#   --load-test-setup-helm-values VALUE  Extra --set args for the load-test-setup Helm chart
#   --scenario SCENARIO           Workload scenario to run
#   --dual-region                 Make the namespace one half of a dual region cluster. It must end in
#                                 -ra or -rb; see the dual region section of load-tests/setup/README.md

set -euo pipefail

namespace="$1"
install_target="$2"
image_tag="$3"
image_repository="$4"
image_registry="$5"
camunda_repo="$6"
optimize_repo="$7"
perform_read_benchmarks="$8"
enable_optimize="$9"
enable_optimize_metrics="${10}"
enable_chaos="${11}"
physical_tenant_count="${12}"
shift 12

optimize_tag=""
orchestration_tag=""
identity_tag=""
connectors_tag=""
metrics_exporter_tag=""
load_test_load=""
physical_tenant_profiles=""
platform_helm_values=""
load_test_setup_helm_values=""
scenario=""
dual_region=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --optimize-tag) optimize_tag="$2"; shift 2 ;;
    --orchestration-tag) orchestration_tag="$2"; shift 2 ;;
    --identity-tag) identity_tag="$2"; shift 2 ;;
    --connectors-tag) connectors_tag="$2"; shift 2 ;;
    --metrics-exporter-tag) metrics_exporter_tag="$2"; shift 2 ;;
    --load-test-load) load_test_load="$2"; shift 2 ;;
    --physical-tenant-profiles) physical_tenant_profiles="$2"; shift 2 ;;
    --platform-helm-values) platform_helm_values="$2"; shift 2 ;;
    --load-test-setup-helm-values) load_test_setup_helm_values="$2"; shift 2 ;;
    --scenario) scenario="$2"; shift 2 ;;
    --dual-region) dual_region=true; shift ;;
    *) echo "::error::Unknown argument: $1" >&2; exit 1 ;;
  esac
done

cd "load-tests/setup/${namespace}"

# Build load test configuration
load_test_config=(
  --set "global.image.tag=${image_tag}"
  --set "global.image.repository=${image_repository}"
  --set "global.image.pullSecrets[0].name=harbor-registry"
)

# Only pass the value to turn read benchmarks off. This flag is rendered after the Makefile flags,
# so always passing it (including "true") would override the Makefile, which turns read benchmarks
# off for scenarios without secondary storage. When on, the chart default and the Makefile decide.
# The k6 data-read test reads from secondary storage, like the read benchmarks.
if [[ "${perform_read_benchmarks}" != "true" ]]; then
  load_test_config+=(--set global.performReadBenchmarks=false)
  load_test_config+=(--set k6.tests.data-read.enabled=false)
fi

# Enable the load-tester Optimize report-evaluation meter via chart extraConfig
# (binds to the Spring property load-tester.optimize.report-evaluation-enabled; off by default).
if [[ "${enable_optimize_metrics}" == "true" ]]; then
  load_test_config+=(--set global.extraConfig.load-tester.optimize.report-evaluation-enabled=true)
fi

# Append custom load test inputs
if [[ -n "${load_test_load}" ]]; then
  load_test_config+=("${load_test_load}")
fi

# Build platform configuration
additional_platform_config=(
  --set "orchestration.image.registry=${image_registry}"
  --set "orchestration.image.repository=${camunda_repo}"
  --set "orchestration.image.tag=${orchestration_tag:-${image_tag}}"
)

additional_load_test_setup_config=()
if [[ -n "${load_test_setup_helm_values}" ]]; then
  additional_load_test_setup_config+=("${load_test_setup_helm_values}")
fi

if [[ "${enable_optimize}" == "true" ]]; then
  if [[ -n "${optimize_tag}" ]]; then
    additional_platform_config+=(--set "optimize.image.tag=${optimize_tag}")
  elif [[ -z "${orchestration_tag}" ]]; then
    additional_platform_config+=(
      --set "optimize.image.registry=${image_registry}"
      --set "optimize.image.repository=${optimize_repo}"
      --set "optimize.image.tag=${image_tag}"
    )
  fi
fi

if [[ -n "${identity_tag}" ]]; then
  additional_platform_config+=(--set "identity.image.tag=${identity_tag}")
fi

if [[ -n "${connectors_tag}" ]]; then
  additional_platform_config+=(--set "connectors.image.tag=${connectors_tag}")
fi

# Append user-provided helm values if present
if [[ -n "${platform_helm_values}" ]]; then
  additional_platform_config+=("${platform_helm_values}")
fi

if [[ -n "${metrics_exporter_tag}" ]]; then
  additional_load_test_setup_config+=(--set "metricsExporter.image.tag=${metrics_exporter_tag}")
fi

make_args=(
  "${install_target}"
  scenario="${scenario}"
  chaos="${enable_chaos}"
  physical_tenant_count="${physical_tenant_count}"
  physical_tenant_profiles="${physical_tenant_profiles}"
  additional_platform_configuration="$(IFS=" "; echo "${additional_platform_config[*]}")"
  additional_load_test_configuration="$(IFS=" "; echo "${load_test_config[*]}")"
  additional_load_test_setup_configuration="$(IFS=" "; echo "${additional_load_test_setup_config[*]}")"
)

# common.mk validates the namespace suffix and the other dual region requirements.
if [[ "${dual_region}" == "true" ]]; then
  make_args+=(dual_region=true)
fi

make "${make_args[@]}"
