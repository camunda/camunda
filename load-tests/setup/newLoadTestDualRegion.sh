#!/bin/bash

set -o errexit -o nounset -o pipefail

# Storages that dual region supports. The exporter fragments of a storage, if it needs any, are
# <version>/dual-region/exporters-<storage>.yaml and optimize-exporter-<storage>.yaml.
dual_region_storages=(elasticsearch none)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

. "${SCRIPT_DIR}/utils.sh"

usage() {
  cat <<USAGE
Usage: newLoadTestDualRegion.sh [--target-version|-t <version>] [--zone-a <zone>] [--zone-b <zone>]
                                 <name> [secondary_storage] [ttl_days] [enable_optimize]

Scaffolds c8-2r-<name>/ (<name> without its c8- prefix) with one single region load test per region (cluster-a for
namespace <name>-ra, cluster-b for <name>-rb) and a Makefile that installs both as one cluster.
The other arguments are the ones of newLoadTest.sh. secondary_storage is one of: ${dual_region_storages[*]}.

Options:
  --zone-a <zone>   Zone of region A. Default: europe-west1-b.
  --zone-b <zone>   Zone of region B. Default: europe-west1-c.
USAGE
}

target_version="main"
zone_a="europe-west1-b"
zone_b="europe-west1-c"
positional=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --target-version|-t) target_version="${2:?--target-version requires a value}"; shift 2 ;;
    --zone-a) zone_a="${2:?--zone-a requires a value}"; shift 2 ;;
    --zone-b) zone_b="${2:?--zone-b requires a value}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) positional+=("$1"); shift ;;
  esac
done

if [[ ${#positional[@]} -eq 0 ]]; then
  usage >&2
  exit 1
fi

VERSION_DIR="$SCRIPT_DIR/$target_version"
if [[ ! -d "$VERSION_DIR/dual-region" ]]; then
  echo "Error: dual region is not supported for version '$target_version'." >&2
  exit 1
fi

name="$(parse_namespace "${positional[0]}")"
secondary_storage="$(parse_secondary_storage "${positional[1]:-elasticsearch}" "${dual_region_storages[@]}")"
# Arguments forwarded to newLoadTest.sh after the namespace.
cluster_args=("${positional[@]:1}")

for tool in yq envsubst; do
  command -v "$tool" >/dev/null || { echo "Error: $tool is required." >&2; exit 1; }
done

TARGET_DIRECTORY="${SCRIPT_DIR}/c8-2r-${name#c8-}"
echo "Creating new dual region load test in: $TARGET_DIRECTORY"
mkdir -p "$TARGET_DIRECTORY"

# The cluster Makefiles include ../common.mk.
cp -v "$SCRIPT_DIR/common.mk"                           "$TARGET_DIRECTORY/"
cp -v "$SCRIPT_DIR/dual-region/Makefile"                "$TARGET_DIRECTORY/"
cp -v "$VERSION_DIR/dual-region/zone-aware-values.yaml" "$TARGET_DIRECTORY/"

# Each region is a regular single region scaffold. The first one pulls the Helm charts and refreshes
# the repository index, the second one reuses them.
"$SCRIPT_DIR/newLoadTest.sh" --target-version "$target_version" --availability-zone "$zone_a" \
  --output-dir "$TARGET_DIRECTORY/cluster-a" "${name}-ra" "${cluster_args[@]}"
LOAD_TEST_SKIP_REPO_UPDATE=true "$SCRIPT_DIR/newLoadTest.sh" --target-version "$target_version" --availability-zone "$zone_b" \
  --output-dir "$TARGET_DIRECTORY/cluster-b" "${name}-rb" "${cluster_args[@]}"

# Value of a variable as the Makefile of cluster-a resolves it (version specific or baked in).
query_makefile="$(mktemp)"
trap 'rm -f "$query_makefile"' EXIT
printf 'query:\n\t@echo '"'"'$($(var))'"'"'\n' > "$query_makefile"
cluster_var() {
  make --no-print-directory -s -C "$TARGET_DIRECTORY/cluster-a" -f Makefile -f "$query_makefile" query var="$1"
}
enable_optimize="$(cluster_var enable_optimize)"
override_key="$(cluster_var scenario_stress_override_key)"
archive_wait="$(cluster_var scenario_stress_archive_wait)"
cluster_defaults="$TARGET_DIRECTORY/cluster-a/camunda-platform-values-defaults.yaml"

# Writes the application-override.yml of every broker, the same for both clusters: the contact points
# of both regions, the exporters of the secondary storage (the Optimize one only with Optimize) and
# the extra fragments given as arguments. The namespaces and, for Elasticsearch, the history and
# retention blocks of the defaults file are substituted into the fragments. The first argument is
# the output file, the second the archive wait period, if any.
generate_override() {
  local output="$1" wait_period="$2"
  shift 2
  local fragments=("$@")
  fragments+=("$VERSION_DIR/dual-region/contact-points.yaml")
  local exporters="$VERSION_DIR/dual-region/exporters-$secondary_storage.yaml"
  local optimize_exporter="$VERSION_DIR/dual-region/optimize-exporter-$secondary_storage.yaml"
  [[ -f "$exporters" ]] && fragments+=("$exporters")
  if [[ "$enable_optimize" == "true" && -f "$optimize_exporter" ]]; then
    fragments+=("$optimize_exporter")
  fi

  export REGION_A_NAMESPACE="${name}-ra" REGION_B_NAMESPACE="${name}-rb"
  if [[ "$secondary_storage" == "elasticsearch" ]]; then
    HISTORY="$(yq eval --exit-status --output-format=json --indent=0 '.orchestration.history' "$cluster_defaults")"
    if [[ -n "$wait_period" ]]; then
      HISTORY="$(yq eval --output-format=json --indent=0 ".waitPeriodBeforeArchiving = \"$wait_period\"" - <<<"$HISTORY")"
    fi
    LEGACY_RETENTION="$(yq eval --exit-status --output-format=json --indent=0 '.orchestration.retention | .policyName = "zeebe-record-retention-policy"' "$cluster_defaults")"
    export HISTORY LEGACY_RETENTION
  fi

  local fragment
  for fragment in "${fragments[@]}"; do
    envsubst '$REGION_A_NAMESPACE $REGION_B_NAMESPACE $HISTORY $LEGACY_RETENTION' < "$fragment"
    echo '---'
  done | yq eval-all '(. as $fragment ireduce ({}; . * $fragment)) | ... comments=""' > "$output"
}

generate_override "$TARGET_DIRECTORY/application-override.yaml" ""
# scenario=stress sets its consistency checks through the same slot and archives after $archive_wait.
generate_override "$TARGET_DIRECTORY/application-override-stress.yaml" "$archive_wait" \
  "$TARGET_DIRECTORY/cluster-a/camunda-platform-override-values.yaml"

sed_inplace "s/__NAME__/$name/" "$TARGET_DIRECTORY/Makefile"
sed_inplace "s|__OVERRIDE_KEY__|${override_key//\\/\\\\}|" "$TARGET_DIRECTORY/Makefile"

echo
echo "Dual region scaffolding complete. Next steps:"
echo "  cd $TARGET_DIRECTORY"
echo "  make install"
