# Shared Makefile logic for load-tests/setup/{main,stable-*}.
#
# Defaults represent the latest setup behavior. Older version Makefiles keep only
# values that belong to that version:
# - values baked by newLoadTest.sh, such as namespace, secondary_storage, and
#   enable_optimize
# - overrides for capabilities or Helm values that differ from the latest setup
#
# The including Makefile may override these variables before `include`:
#
# - rdbms_storages
#   Space-separated secondary_storage values backed by an RDBMS. Leave empty for
#   versions without RDBMS support.
#
# - optimize_self_sufficient_storages
#   Space-separated secondary_storage values that already provide their own
#   Elasticsearch/OpenSearch cluster, so Optimize does not need the
#   camunda-platform-values-optimize-elasticsearch.yaml fallback file.
#
# - scenario_stress_override_key
#   Helm --set-file key, including the trailing '=', used by the `stress` scenario
#   to override platform configuration. This differs by chart version.
#
# - install_storage_target
#   Set to `install-storage` for versions that deploy their own secondary
#   storage database/cluster. Leave empty when the target does not apply.
#
# - physical_tenants_supported
#   Set to `false` for versions without product-side physical-tenant config
#   support, so physical_tenant_count > 0 fails fast instead of silently
#   rendering an incomplete overlay.
#
# - camunda-platform-values-dual-region.yaml (and the camunda-platform-values-dual-region-*.tmpl.yaml fragments)
#   Dual region is supported by the versions that have these files in their values folder, which
#   newLoadTest.sh copies like the other values files: their platform chart supports the zone-aware
#   `orchestration.partitioning` values (chart v15, Camunda 8.10, and later), so dual_region=true
#   fails fast elsewhere instead of failing the render. The fragments are chart specific, so each
#   version keeps its own.
#
# - prefer_rest
#   Whether the load testers prefer REST over gRPC (matches the load-tester
#   application default). Set to `false` on versions that should keep gRPC (8.7).
#
# - k6_data_read_supported
#   Set to `false` for versions without the `/v2/process-definitions/search` endpoint (8.7),
#   which disables the k6 `data-read` test.
#
# - scenario_stress_archive_wait_flag, scenario_stress_archive_wait
#   Helm flag the `stress` scenario uses to archive after 1 minute instead of the Camunda default
#   of 1 hour. A stress test lasts 45 minutes, so with the default it would never archive.
#   The dual region exporters take the wait period (scenario_stress_archive_wait) directly, because
#   they replace the exporter that the flag configures.
#   Set it empty for versions that do not take the helm flag (8.8 sets it in its override
#   file, 8.7 has no Camunda Exporter).
#
# - cluster_rebalance_supported
#   Set to `false` for versions without the `/cluster/v2/rebalance` endpoint (before 8.10),
#   so the `leader-balancer` CronJob falls back to the deprecated actuator endpoint.

rdbms_storages ?= postgresql mysql mariadb mssql oracle
optimize_self_sufficient_storages ?= elasticsearch opensearch
scenario_stress_override_key ?= orchestration.extraConfiguration[1].content=
install_storage_target ?= install-storage
physical_tenants_supported ?= true
prefer_rest ?= true
cluster_rebalance_supported ?= true
k6_data_read_supported ?= true
scenario_stress_archive_wait ?= 1m
scenario_stress_archive_wait_flag ?= --set orchestration.history.waitPeriodBeforeArchiving=$(scenario_stress_archive_wait)

template_output_dir ?= .
# Enable the chaos-killer CronJob (randomly deletes one matching pod per run).
# Use named targets (make install-chaos) or pass directly: make install chaos=true
chaos ?= false
# Deploy pt1..ptN physical tenants alongside the default one, sharing the same
# secondary storage (rdbms/elasticsearch/opensearch/none) as the default tenant,
# isolated by RDBMS table prefix / ES-OS index prefix (or, for secondary_storage=none,
# by REST-routing/authorization only).
# Pass directly: make install physical_tenant_count=3 secondary_storage=postgresql
physical_tenant_count ?= 0
# Make this namespace one half of a cluster that spans two namespaces, <name>-ra (region A) and
# <name>-rb (region B), the suffix selects the half (see camunda-platform-values-dual-region*.yaml). Run
# `make install dual_region=true` in both. Needs secondary_storage=elasticsearch or none, and no
# physical tenants. With elasticsearch every broker exports to the Elasticsearch of both regions, and
# with enable_optimize=true also what Optimize imports, which runs in region A only.
dual_region ?= false
# The cluster name is shared by both namespaces (brokers only join a cluster of their own name).
_dual_region_letter = $(if $(filter %-ra,$(namespace)),a,$(if $(filter %-rb,$(namespace)),b))
_dual_region_cluster_name = $(patsubst %-r$(_dual_region_letter),%,$(namespace))
_dual_region_namespace_a = $(_dual_region_cluster_name)-ra
_dual_region_namespace_b = $(_dual_region_cluster_name)-rb
# Optional per-tenant traffic profiles for pt1..ptN: a space-separated list of
# <starter-rate>[:<worker-replicas>] entries, the i-th entry applying to pt<i>. A tenant without an
# entry keeps the scenario defaults. The default tenant is configured via the usual load test flags.
# Pass directly: make install physical_tenant_count=3 physical_tenant_profiles="150:6 50:3 5:1"
physical_tenant_profiles ?=
# Exported so recipes read it from the environment, never pasted into shell source.
export physical_tenant_profiles
# Optional: additional Helm configuration for the Camunda Platform release.
# Use this to pass extra `--set`/`-f` flags, for example:
#   make install additional_platform_configuration="--set zeebeGateway.env[0].name=FOO --set zeebeGateway.env[0].value=bar"
# See the load test README for more examples and details.
additional_platform_configuration ?=
# Optional: additional Helm configuration for the load test release.
# Use this to pass extra `--set`/`-f` flags when installing/upgrading the load tests.
# See the load test README for example values and guidance.
additional_load_test_configuration ?=

helm_chart_platform = charts/camunda-platform

# Scenario: controls the workload profile for the load test.
# Options: latency, realistic, typical, stress, archiver
# Use named targets (make stress) or pass directly: make install scenario=stress
scenario ?=

ifeq ($(scenario),latency)
_scenario_load_test_flags = --set load-tester.starter.rate=1 --set load-tester.workers.worker.replicas=1
_scenario_platform_flags =
else ifeq ($(scenario),realistic)
_scenario_load_test_flags = -f load-tester-values-realistic-benchmark.yaml
_scenario_platform_flags =
else ifeq ($(scenario),typical)
_scenario_load_test_flags = --set load-tester.starter.rate=50 --set load-tester.workers.worker.replicas=6 --set load-tester.starter.bpmnXmlPath=bpmn/typical_process.bpmn
_scenario_platform_flags =
else ifeq ($(scenario),stress)
ifeq ($(scenario_stress_override_key),)
$(error scenario=stress requires scenario_stress_override_key to be declared by the version Makefile)
endif
# Regression rate by secondary storage, below the measured capacity, see
# https://github.com/camunda/camunda/issues/73728. Elasticsearch holds 650 PI/s on gRPC and REST. No
# secondary storage holds 700 PI/s on both. Every other storage gets 550 PI/s, the rate that held on
# REST for OpenSearch and PostgreSQL. The protocol is not part of the choice, REST is the default.
# Keep the rates in sync with load-tests/docs/scripts/optimal.json, which the PR benchmark comment shows.
_stress_rate = 550
ifeq ($(secondary_storage),elasticsearch)
_stress_rate = 650
endif
ifeq ($(secondary_storage),none)
_stress_rate = 700
endif
_scenario_load_test_flags = --set load-tester.starter.rate=$(_stress_rate)
# CUSTOMIZATION: archive after 1 minute so the 45 minute stress test exercises the archiver, the
# default of 1 hour would never archive within the test.
_scenario_platform_flags = --set-file '$(scenario_stress_override_key)./camunda-platform-override-values.yaml' $(scenario_stress_archive_wait_flag)
else ifeq ($(scenario),archiver)
_scenario_load_test_flags = --set load-tester.starter.rate=1 --set load-tester.starter.rateDuration=10m --set load-tester.starter.processId=multiInstanceElements --set load-tester.starter.bpmnXmlPath=bpmn/multiInstanceElements.bpmn --set load-tester.starter.payloadPath=bpmn/multiInstanceElementsPayload.json --set load-tester.workers.worker.replicas=0
_scenario_platform_flags =
else
_scenario_load_test_flags =
_scenario_platform_flags =
endif

# A dual region cluster fills the application-override.yml slot that scenario=stress would set, through
# the same key; the generate-dual-region-values target merges the scenario=stress overrides into its
# file. The zone topology itself goes through chart values (camunda-platform-values-dual-region.yaml, below).
ifeq ($(dual_region),true)
ifeq ($(scenario_stress_override_key),)
$(error dual_region=true requires scenario_stress_override_key to be declared by the version Makefile)
endif
_scenario_platform_flags = --set-file '$(scenario_stress_override_key)./camunda-platform-values-dual-region-override.yaml'
endif

# Construct platform values files based on configuration
# Starting with the defaults, which are always applied and set common baseline configuration for all
# set ups. The other values files are focused and only contain the necessary overrides for each storage type.
platform_values = -f camunda-platform-values-defaults.yaml

# The configuration for the "load test setup" local Helm Chart
helm_chart_load_test_setup = charts/load-test-setup
load_test_setup_values = -f load-test-setup-values.yaml
additional_load_test_setup_configuration ?=
# Makefile-side load-test-setup flags. Separate from `additional_load_test_setup_configuration`,
# which CI sets on the make command line and would suppress `+=` here.
_load_test_setup_flags =

# Folder with a custom workload (process models and payloads). The folder can be anywhere, so that
# the files do not need to be in the chart. See "How to run a custom workload" in README.md.
workload_dir ?=
# The values.yaml in workload_dir is a Helm values file. It sets the process, the payloads and the
# job types. Thus the command needs only workload_dir.
_workload_values = $(if $(and $(workload_dir),$(wildcard $(workload_dir)/values.yaml)),-f $(workload_dir)/values.yaml)
# Always mount the custom workload, so that you can add files to a running load test.
# The volume is optional: without the ConfigMap, the folder is empty and the pods start normally.
_load_test_setup_flags += --set global.extraVolumes[0].name=load-test-workload \
    --set global.extraVolumes[0].configMap.name=load-test-workload \
    --set global.extraVolumes[0].configMap.optional=true \
    --set global.extraVolumeMounts[0].name=load-test-workload \
    --set global.extraVolumeMounts[0].mountPath=/workload \
    --set global.extraVolumeMounts[0].readOnly=true

# load-tester-values-defaults.yaml defaults preferRest to true. Only emit an explicit
# override when a version opts out of the REST default (e.g. 8.7, which keeps gRPC).
ifneq ($(prefer_rest),true)
_load_test_setup_flags += --set global.preferRest.enabled=$(prefer_rest)
endif

# The leader-balancer CronJob is off by default, so the long running tests run without periodic
# leader rebalancing. The stress scenario (regression and performance tests) turns it on, because
# unbalanced leaders skew throughput numbers.
ifeq ($(scenario),stress)
_load_test_setup_flags += --set leaderBalancer.enabled=true
endif

# charts/load-test-setup/values.yaml defaults leaderBalancer.endpoint to the new "v2" endpoint.
# Only emit an explicit override for versions without it, so the leader-balancer CronJob falls
# back to the deprecated actuator endpoint.
ifneq ($(cluster_rebalance_supported),true)
_load_test_setup_flags += --set leaderBalancer.endpoint=actuator
endif

# The k6 tests are enabled by default in charts/load-test-setup/values.yaml. Only emit an
# explicit override for versions without the endpoint they use.
ifneq ($(k6_data_read_supported),true)
_load_test_setup_flags += --set k6.tests.data-read.enabled=false
endif

# The Docker image tag for the load test metrics exporter
metrics_exporter_image_tag = latest

# physical_tenant_count > 0 requires product-side physical-tenant config support.
# Fail fast on versions that don't have it instead of silently rendering an incomplete overlay.
# (Nested conditionals are left-aligned: a leading tab would make `$(error ...)` look like a recipe.)
ifneq ($(physical_tenant_count),0)
ifneq ($(physical_tenants_supported),true)
$(error physical_tenant_count > 0 is not supported for this Camunda version)
endif
endif
ifeq ($(physical_tenant_count),0)
ifneq ($(strip $(physical_tenant_profiles)),)
$(error physical_tenant_profiles is set but physical_tenant_count is 0)
endif
endif

# dual_region=true needs a version whose chart supports it, and the settings that tell this
# namespace which half it is. (Nested conditionals are left-aligned, see above.)
ifeq ($(dual_region),true)
ifeq ($(wildcard camunda-platform-values-dual-region.yaml),)
$(error dual_region=true is not supported for this Camunda version)
endif
ifeq ($(_dual_region_letter),)
$(error dual_region=true requires a namespace ending in -ra or -rb)
endif
ifeq ($(filter $(secondary_storage),elasticsearch none),)
$(error dual_region=true requires secondary_storage=elasticsearch or none)
endif
ifneq ($(physical_tenant_count),0)
$(error dual_region=true does not support physical_tenant_count > 0)
endif
# Region A runs the load generators and the leader balancer for the whole cluster, so region B starts
# without them: no load tester or k6 tests, and no leader balancer CronJob. Optimize runs in
# region A only, as the docs deploy it in a single region next to a dual region cluster, so region B
# does not deploy it. enable_optimize stays true there, which makes the generated override export
# the zeebe-record indices from the brokers of both regions.
# additional_load_test_configuration comes after these flags, so it can turn them back on.
ifeq ($(_dual_region_letter),b)
platform_values += --set optimize.enabled=false
_load_test_setup_flags += --set load-tester.enabled=false
_load_test_setup_flags += --set k6.tests.default.enabled=false --set k6.tests.data-read.enabled=false
_load_test_setup_flags += --set leaderBalancer.enabled=false
endif
endif

# Add secondary storage values
ifneq ($(filter $(secondary_storage),$(rdbms_storages)),)
	platform_values += -f camunda-platform-values-rdbms.yaml
else ifeq ($(secondary_storage),none)
	_load_test_setup_flags += --set global.extraConfig.load-tester.monitor-data-availability=false
	_load_test_setup_flags += --set global.performReadBenchmarks=false
	_load_test_setup_flags += --set k6.tests.data-read.enabled=false
endif
platform_values += -f camunda-platform-values-$(secondary_storage).yaml

# Layer the pt1..ptN physical-tenant overlay on top, generated at install/template time
# (not scaffold time) so re-running `make install` with a different physical_tenant_count
# on an existing namespace doesn't require re-scaffolding via newLoadTest.sh. See the
# generate-physical-tenant-values target below and generate-physical-tenant-values.sh.
ifneq ($(physical_tenant_count),0)
platform_values += -f camunda-platform-physical-tenants.yaml
# The broker fetches the OIDC discovery document from the issuer URL, so with tenants the pinned
# Keycloak hostname must be reachable from inside the cluster (see generate-physical-tenant-values.sh).
_load_test_setup_flags += --set keycloak.hostname=keycloak
endif

# Layer the zone-aware topology of a dual region cluster on top: the same static values in both
# namespaces, with only the local zone and the shared cluster name set per namespace.
ifeq ($(dual_region),true)
platform_values += -f camunda-platform-values-dual-region.yaml \
	--set orchestration.partitioning.zone=region-$(_dual_region_letter) \
	--set-string global.zeebeClusterName=$(_dual_region_cluster_name)
endif

# Disable Optimize if not enabled (or when there is no secondary storage backend;
# stable-branch workflows pass `enable_optimize=true` on the make command line,
# which overrides the `enable_optimize ?= false` baked by newLoadTest.sh).
ifeq ($(secondary_storage),none)
	platform_values += --set optimize.enabled=false
else ifneq ($(enable_optimize),true)
	platform_values += --set optimize.enabled=false
else
	platform_values += -f camunda-platform-values-optimize.yaml

    ifeq ($(secondary_storage),opensearch)
        # When deploying the OpenSearch secondary storage, Optimize needs the
        # OpenSearch-specific exporter/client configuration.
        ifneq ($(wildcard camunda-platform-values-optimize-opensearch.yaml),)
            platform_values += -f camunda-platform-values-optimize-opensearch.yaml
        endif

    else ifeq ($(secondary_storage),elasticsearch)
        # When deploying the Elasticsearch secondary storage, Optimize needs the
        # Elasticsearch-specific exporter/client configuration.
        platform_values += -f camunda-platform-values-optimize-elasticsearch.yaml
    else
        ifeq ($(filter $(secondary_storage),$(optimize_self_sufficient_storages)),)
            # If we are not using Elasticsearch/OpenSearch as a secondary storage, Optimize will
            # be configured with the Elasticsearch backend, either:
            # * Using the same Elasticsearch cluster as the secondary storage, if
            #   the secondary storage is also Elasticsearch.
            # * Or using its dedicated Elasticsearch cluster, different from the
            #   configured secondary storage.
            platform_values += -f camunda-platform-values-optimize-elasticsearch.yaml
        endif
    endif
endif

# Platform values with stable configuration
platform_values_stable = $(platform_values) -f values-stable.yaml

ifeq ($(chaos),true)
	_load_test_setup_flags += --set chaosKiller.enabled=true
endif

# Shared helm flags for the load-test-setup chart, used by both install and template targets.
load_test_setup_flags = $(load_test_setup_values) \
    -f load-tester-values-defaults.yaml \
    $(_load_test_setup_flags) \
    $(_scenario_load_test_flags) \
    $(_workload_values) \
    $(additional_load_test_setup_configuration) \
    $(additional_load_test_configuration)

.PHONY: all
all: install

.PHONY: install
install: check-deadline install-load-test-setup $(install_storage_target) install-platform

.PHONY: install-stable
install-stable: check-deadline install-load-test-setup $(install_storage_target) install-platform-stable

ifeq ($(dual_region),true)
# Generated before anything is installed, so a failure (for example a missing yq) leaves no
# half-installed namespace behind.
install-load-test-setup: generate-dual-region-values
install-platform: generate-dual-region-values
install-platform-stable: generate-dual-region-values
template: generate-dual-region-values
template-stable: generate-dual-region-values
endif

# When physical_tenant_count > 0, also deploy pt1..ptN's own load testers. Appended as the
# last prerequisite so it runs after the platform is up and the load-test-credentials secret
# exists. Only versions with physical_tenants_supported=true define
# install-load-test-physical-tenants; harmless no-op declaration everywhere else since the
# fail-fast gate above already rejects physical_tenant_count > 0 there.
ifneq ($(physical_tenant_count),0)
install: install-load-test-physical-tenants
install-stable: install-load-test-physical-tenants
install-platform: generate-physical-tenant-values
install-platform-stable: generate-physical-tenant-values
template: generate-physical-tenant-values
template-stable: generate-physical-tenant-values
endif

# Fail fast if the namespace TTL deadline (read from load-test-setup-values.yaml,
# the single source of truth) is today or in the past — the TTL cleanup
# workflow will delete the namespace and undo the install. To extend, edit
# `deadlineDate` in load-test-setup-values.yaml and `make install-load-test-setup`.
.PHONY: check-deadline
check-deadline:
	@deadline_date=$$(awk -F'"' '/^[[:space:]]*deadlineDate:/ {print $$2; exit}' load-test-setup-values.yaml); \
	if [ -z "$$deadline_date" ]; then \
		echo "ERROR: could not parse deadlineDate from load-test-setup-values.yaml."; \
		exit 1; \
	fi; \
	today=$$(date +%Y-%m-%d); \
	if [ "$$today" \> "$$deadline_date" ] || [ "$$today" = "$$deadline_date" ]; then \
		echo "ERROR: namespace deadline date ($$deadline_date) is today or earlier (today: $$today)."; \
		echo "       The TTL cleanup workflow will delete this namespace."; \
		echo "       To extend, edit deadlineDate in load-test-setup-values.yaml and run:"; \
		echo "         make install-load-test-setup"; \
		exit 1; \
	fi

# The namespace **must** exist before trying to install/upgrade with Helm:
# normally, Helm should be able to create it itself, but our camunda-benchmark
# Teleport/RBAC configuration returns "permission denied" when trying to list
# secrets on a non-existent namespace (instead of "not found"), which stop Helm
# prematurely with an error instead of proceeding with the creation of a new
# namespace.
# The namespace gets the deadline of today at creation, so that the TTL cleanup deletes it if the
# install fails. The chart then sets the real deadline (see templates/namespace.yaml).
today := $(shell date +%Y-%m-%d)
define create_namespace_body
apiVersion: v1
kind: Namespace
metadata:
  name: $(namespace)
  labels:
    deadline-date: "$(today)"
endef
export create_namespace_body

.PHONY: create-namespace
create-namespace:
	@echo "Making sure the namespace $(namespace) exists..."
	@# Sleep a bit to let Kubernetes finish the creation of the namespace and make it fully consistent for read and write operations.
	@kubectl get namespace "$(namespace)" > /dev/null 2>&1 || (echo "$$create_namespace_body" | kubectl create -f - && sleep 1)

ifneq ($(install_storage_target),)
# Install secondary storage based on configuration
.PHONY: install-storage
install-storage:
ifeq ($(secondary_storage),mysql)
	@echo "Installing MySQL database for namespace $(namespace)..."
	# Install MySQL database - configuration provided via camunda-platform-values-defaults.yaml, camunda-platform-values-rdbms.yaml and camunda-platform-values-mysql.yaml
	helm upgrade --install mysql oci://registry-1.docker.io/bitnamicharts/mysql \
		--namespace $(namespace) \
		$(platform_values)
else ifeq ($(secondary_storage),mariadb)
	@echo "Installing MariaDB database for namespace $(namespace)..."
	# Install MariaDB database - configuration provided via camunda-platform-values-defaults.yaml, camunda-platform-values-rdbms.yaml and camunda-platform-values-mariadb.yaml
	helm upgrade --install mariadb oci://registry-1.docker.io/bitnamicharts/mariadb \
		--namespace $(namespace) \
		$(platform_values)
else ifeq ($(secondary_storage),mssql)
	@echo "Installing MSSQL database for namespace $(namespace)..."
	# Deploy MSSQL via plain Kubernetes manifests (mssql.yaml) since no good public chart is available
	kubectl apply --namespace $(namespace) -f databases/mssql.yaml
else ifeq ($(secondary_storage),oracle)
	@echo "Installing Oracle database for namespace $(namespace)..."
	# Deploy Oracle Free 23c via plain Kubernetes manifests (oracle.yaml) since no maintained public chart is available
	kubectl apply --namespace $(namespace) -f databases/oracle.yaml
endif
endif

ifeq ($(physical_tenants_supported),true)
# Generates camunda-platform-physical-tenants.yaml (see generate-physical-tenant-values.sh)
# when physical_tenant_count > 0. A no-op (the script removes any stale file) otherwise, so
# this can be an unconditional prerequisite of install-platform(-stable)/template(-stable).
.PHONY: generate-physical-tenant-values
generate-physical-tenant-values:
	../generate-physical-tenant-values.sh "$(secondary_storage)" "$(physical_tenant_count)" "$(rdbms_storages)"

# Deploy pt1..ptN's own load testers, sharing the default tenant's secondary storage. The
# camunda-load-tests subchart hardcodes the starter/worker resource names, so a second Helm
# release per tenant would collide — instead render only those two templates, rename to
# *-pt<i>, and apply, looped over pt1..ptN. Each tenant gets its own
# CAMUNDA_CLIENT_PHYSICAL_TENANT_ID env var, which routes both gRPC and REST to that tenant.
#
# extraEnvVars[4]: index 4 because scenarios/load-tester-values-defaults.yaml already sets
# indices 0-3. Helm merges --set list indices positionally, so reusing one would silently
# overwrite it instead of adding a new entry — bump this index if that file's list grows.
.PHONY: install-load-test-physical-tenants
install-load-test-physical-tenants:
	@profiles="$$physical_tenant_profiles"; \
	if [ $$(echo "$$profiles" | wc -w) -gt $(physical_tenant_count) ]; then \
	  echo "Error: physical_tenant_profiles has more entries than physical_tenant_count ($(physical_tenant_count))" >&2; exit 1; \
	fi; \
	for i in $$(seq 1 $(physical_tenant_count)); do \
	  tenant="pt$$i"; \
	  profile=$$(echo "$$profiles" | awk -v n="$$i" '{print $$n}'); \
	  profile_flags=""; \
	  if [ -n "$$profile" ]; then \
	    if ! echo "$$profile" | grep -Eq '^[0-9]+(:[0-9]+)?$$'; then \
	      echo "Error: physical_tenant_profiles entry '$$profile' for $$tenant must look like <rate>[:<worker-replicas>]" >&2; exit 1; \
	    fi; \
	    profile_flags="--set load-tester.starter.rate=$${profile%%:*}"; \
	    case "$$profile" in *:*) profile_flags="$$profile_flags --set load-tester.workers.worker.replicas=$${profile##*:}";; esac; \
	  fi; \
	  echo "Deploying the $$tenant physical-tenant load tester for namespace $(namespace) (profile: $${profile:-scenario default})..."; \
	  helm template load-test-setup $(helm_chart_load_test_setup) \
	      --namespace $(namespace) \
	      -s charts/load-tester/templates/starter.yaml \
	      -s charts/load-tester/templates/workers.yaml \
	      $(load_test_setup_flags) \
	      $$profile_flags \
	      --set load-tester.enabled=true \
	      --set-string 'global.extraEnvVars[4].name=CAMUNDA_CLIENT_PHYSICAL_TENANT_ID' \
	      --set-string "global.extraEnvVars[4].value=$$tenant" \
	    | sed -E "s/: starter$$/: starter-$$tenant/; s/: worker$$/: worker-$$tenant/" \
	    | kubectl apply -n $(namespace) -f - ; \
	done
endif

# Assembles camunda-platform-values-dual-region-override.yaml, the application-override.yml of a dual region
# cluster, from the camunda-platform-values-dual-region-*.tmpl.yaml fragments: the scenario=stress overrides (if any), the
# contact points of all brokers, and with elasticsearch the exporters, plus the one Optimize reads
# when it is enabled. Namespaces and the history/retention blocks of the defaults file are
# substituted into them, then the fragments are merged into one document.
_dual_region_fragments = $(if $(filter stress,$(scenario)),camunda-platform-override-values.yaml) \
	camunda-platform-values-dual-region-contact-points.tmpl.yaml \
	$(if $(filter elasticsearch,$(secondary_storage)),camunda-platform-values-dual-region-exporters.tmpl.yaml \
	$(if $(filter true,$(enable_optimize)),camunda-platform-values-dual-region-optimize-exporter.tmpl.yaml))
_dual_region_archive_wait = $(if $(filter stress,$(scenario)),$(scenario_stress_archive_wait))

.PHONY: generate-dual-region-values
generate-dual-region-values:
	set -e; \
	command -v envsubst >/dev/null || { echo 'Error: envsubst (gettext) is required for dual_region=true' >&2; exit 1; }; \
	for fragment in $(_dual_region_fragments); do \
	  [ -f "$$fragment" ] || { echo "Error: $$fragment is missing, scaffold the namespace again with newLoadTest.sh" >&2; exit 1; }; \
	done; \
	export REGION_A_NAMESPACE='$(_dual_region_namespace_a)' REGION_B_NAMESPACE='$(_dual_region_namespace_b)'; \
	if [ '$(secondary_storage)' = elasticsearch ]; then \
	  HISTORY="$$(yq eval --exit-status --output-format=json --indent=0 '.orchestration.history' camunda-platform-values-defaults.yaml)"; \
	  if [ -n '$(_dual_region_archive_wait)' ]; then \
	    HISTORY="$$(printf '%s' "$$HISTORY" | yq eval --output-format=json --indent=0 '.waitPeriodBeforeArchiving = "$(_dual_region_archive_wait)"' -)"; \
	  fi; \
	  LEGACY_RETENTION="$$(yq eval --exit-status --output-format=json --indent=0 '.orchestration.retention | .policyName = "zeebe-record-retention-policy"' camunda-platform-values-defaults.yaml)"; \
	  export HISTORY LEGACY_RETENTION; \
	fi; \
	for fragment in $(_dual_region_fragments); do \
	  envsubst '$$REGION_A_NAMESPACE $$REGION_B_NAMESPACE $$HISTORY $$LEGACY_RETENTION' < "$$fragment"; echo '---'; \
	done | yq eval-all '(. as $$fragment ireduce ({}; . * $$fragment)) | ... comments=""' > camunda-platform-values-dual-region-override.yaml

# Install/upgrade Camunda Platform helm chart
.PHONY: install-platform
install-platform:
	helm upgrade $(namespace) $(helm_chart_platform) \
		--install \
		--force-conflicts \
		--namespace $(namespace) \
		--reset-then-reuse-values \
		--render-subchart-notes \
		$(platform_values) \
		$(_scenario_platform_flags) \
		$(additional_platform_configuration)

# Install/upgrade Camunda Platform on stable VMs
.PHONY: install-platform-stable
install-platform-stable:
	helm upgrade $(namespace) $(helm_chart_platform) \
		--install \
		--force-conflicts \
		--namespace $(namespace) \
		--reset-then-reuse-values \
		--render-subchart-notes \
		$(platform_values_stable) \
		$(_scenario_platform_flags) \
		$(additional_platform_configuration)

# Install the load-test-setup Helm Chart (includes the camunda-load-tests subchart).
# Load-test scenario flags and values are passed here; no separate install-load-test target needed.
.PHONY: install-load-test-setup
# Helm reads files only from inside the chart, so kubectl creates the ConfigMap from workload_dir.
# Apply updates the ConfigMap if it exists already. Server-side apply does not copy the data into an
# annotation, which has a limit of 256 KiB.
.PHONY: install-workload
install-workload: create-namespace
ifneq ($(workload_dir),)
	kubectl create configmap load-test-workload --namespace $(namespace) \
		--from-file="$(workload_dir)" --dry-run=client -o yaml | \
		kubectl apply --server-side --field-manager=load-test-setup -f -
endif

install-load-test-setup: create-namespace install-workload
	helm upgrade load-test-setup $(helm_chart_load_test_setup) \
		--install \
		--force-conflicts \
		--namespace $(namespace) \
		--reset-then-reuse-values \
		--render-subchart-notes \
		--take-ownership --create-namespace \
		$(load_test_setup_flags)

# Generates templates from the Camunda Platform helm chart
.PHONY: template
template:
	helm template $(namespace) $(helm_chart_platform) \
		--namespace $(namespace) \
		$(platform_values) \
		$(_scenario_platform_flags) \
		$(additional_platform_configuration) \
		--output-dir $(template_output_dir)

.PHONY: template-stable
template-stable:
	helm template $(namespace) $(helm_chart_platform) \
		--namespace $(namespace) \
		$(platform_values_stable) \
		$(_scenario_platform_flags) \
		$(additional_platform_configuration) \
		--output-dir $(template_output_dir)

.PHONY: template-load-test-setup
template-load-test-setup:
	helm template load-test-setup $(helm_chart_load_test_setup) \
		--namespace $(namespace) \
		$(load_test_setup_flags) \
		--output-dir $(template_output_dir)

# Renders the load-test-setup chart with the chaos-killer enabled.
.PHONY: template-load-test-setup-chaos
template-load-test-setup-chaos:
	$(MAKE) template-load-test-setup chaos=true

# Print the resolved scenario flags without running any Helm commands
.PHONY: print-scenario
print-scenario:
	@echo "Scenario:         $(if $(scenario),$(scenario),(none — chart defaults apply))"
	@echo "Load test flags:  $(if $(_scenario_load_test_flags),$(_scenario_load_test_flags),(none))"
	@echo "Platform flags:   $(if $(_scenario_platform_flags),$(_scenario_platform_flags),(none))"

# Chaos shortcuts — install (or render) with the chaos-killer CronJob enabled.
.PHONY: install-chaos install-stable-chaos
install-chaos:
	$(MAKE) install chaos=true
install-stable-chaos:
	$(MAKE) install-stable chaos=true

# Workload scenario shortcuts — each runs 'make install' with the corresponding scenario profile.
# For stable VMs, use: make install-stable scenario=<name>
.PHONY: latency realistic typical stress archiver
latency:
	$(MAKE) install scenario=latency
realistic:
	$(MAKE) install scenario=realistic
typical:
	$(MAKE) install scenario=typical
stress:
	$(MAKE) install scenario=stress
archiver:
	$(MAKE) install scenario=archiver

.PHONY: clean
clean:
	@# `--wait` (default) blocks until the namespace is fully gone. We intentionally
	@# wait so that a subsequent `make install` (or `make clean install`) doesn't
	@# race against finalizers — applying manifests into a still-terminating
	@# namespace errors out with "namespace X is being terminated".
	@echo "Deleting namespace $(namespace) and waiting for finalization..."
	-kubectl delete namespace $(namespace) --ignore-not-found --wait
