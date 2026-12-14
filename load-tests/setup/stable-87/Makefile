namespace ?= __NAMESPACE__
secondary_storage ?= __STORAGE_TYPE__
enable_optimize ?= __ENABLE_OPTIMIZE__

# Overrides from common defaults:
# - RDBMS, OpenSearch installation, and physical tenants are not supported for this version.
# - Optimize still needs the Elasticsearch overlay even with Elasticsearch secondary storage.
# - The stress scenario uses the 8.7 Zeebe extraConfiguration map key.
# - 8.7 keeps gRPC (rather than the REST default of newer setups) for the load testers.
# - 8.7 doesn't have the `/cluster/v2/rebalance` endpoint.
# - 8.7 doesn't have the `/v2/process-definitions/search` endpoint, used by the k6 `data-read` test.
rdbms_storages =
optimize_self_sufficient_storages =
scenario_stress_override_key = zeebe.extraConfiguration.application-override\.yml=
install_storage_target =
physical_tenants_supported = false
prefer_rest = false
cluster_rebalance_supported = false
k6_data_read_supported = false

# No Camunda Exporter helm value for the archiver wait in this version.
scenario_stress_archive_wait_flag =
include ../common.mk
