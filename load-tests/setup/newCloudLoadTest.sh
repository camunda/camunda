#!/bin/bash
set -exo pipefail

# Contains OS specific sed function
. utils.sh

usage() {
  cat <<'EOF'
Usage: newCloudLoadTest.sh <namespace>

Arguments:
  namespace          Base namespace name. Will be lowercased and prefixed with
                     "c8-" if missing.

Options:
  -h, --help         Show this help message.

Examples:
  ./newCloudLoadTest.sh demo
  ./newCloudLoadTest.sh c8-demo
EOF
}

if [ "$1" = "-h" ] || [ "$1" = "--help" ]; then
  usage
  exit 0
fi

if [ -z "$1" ]; then
  echo "Error: Missing namespace name."
  usage
  exit 1
fi

### Cloud load test helper script
### First parameter is used as namespace name
### For a new namespace a new folder will be created


namespace=$1

# Normalize to lowercase (Kubernetes DNS-1123 labels require lowercase)
original_namespace="$namespace"
namespace=$(printf '%s' "$namespace" | tr '[:upper:]' '[:lower:]')
if [[ "$namespace" != "$original_namespace" ]]; then
  echo "Namespace name lowercased: $original_namespace -> $namespace"
fi

# Add c8- prefix if not present
if [[ ! "$namespace" =~ ^c8- ]]; then
  namespace="c8-$namespace"
  echo "Namespace prefix added: $namespace"
fi

git_author=${GIT_AUTHOR:-$(compute_git_author)}

# LOAD_TEST_SKIP_KUBECTL=true only scaffolds the folder, for the golden file tests.
if [ "${LOAD_TEST_SKIP_KUBECTL:-false}" != "true" ]; then
  kubectl create namespace $namespace

  # Label namespace with registry (required to inject image pull secrets)
  kubectl label namespace "$namespace" registry=harbor --overwrite

  # Label namespace with author and purpose
  kubectl label namespace "$namespace" camunda.io/purpose=load-test --overwrite
  kubectl label namespace "$namespace" camunda.io/created-by="$git_author" --overwrite
fi

cp -rv saas-default/ $namespace
# Derive the SaaS realistic-benchmark values from the single shared source.
# The SaaS setup installs the camunda-load-tests chart standalone, so it needs
# the values at the top level; strip the `load-tester` wrapper that the
# self-managed umbrella (load-test-setup) chart requires around the subchart.
yq '.load-tester' scenarios/load-tester-values-realistic-benchmark.yaml > "$namespace/load-test-values-realistic-benchmark.yaml"
cd $namespace


# Update Makefile to use the namespace
sed_inplace "s/__NAMESPACE__/$namespace/" Makefile

# Inject the author as a real Helm value. The Makefile passes this via -f alongside
# load-test-values.yaml, so it deep-merges into global.commonLabels rather than
# being baked into a committed file.
cat <<EOF > load-test-values-generated.yaml
global:
  commonLabels:
    camunda.io/created-by: "$git_author"
EOF
