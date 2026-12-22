// golden_test.go
package golden

import (
	"flag"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

var update = flag.Bool("update-golden", false,
	"regenerate golden files instead of comparing against them")

// scenario defines one rendering configuration.
// Name is used as the golden subdirectory and Go sub-test name.
// Storage, Optimize, and Stable mirror the Makefile variables
// secondary_storage, enable_optimize, and the install vs install-stable target.
//
// Workload, when set, selects a Makefile workload profile (scenario=<workload>).
// Workload scenarios render the combined load-test-setup chart — workload flags
// pass through the parent chart to the load-tester subchart.
//
// SetupTarget, when set, names an alternative Makefile target for rendering the
// load-test-setup chart only — used to test opt-in chart features that have a
// dedicated make target (e.g. template-load-test-setup-chaos). This avoids
// duplicating the full storage matrix for features that are orthogonal to storage.
//
// PhysicalTenantCount, when > 0, passes physical_tenant_count=<N> to the platform
// template target. Only supported on versions with physical-tenant config support
// (main, stable-810).
//
// Rendered k6 manifests (templates/k6) are left out of every scenario unless
// its PathFilter selects them, as in the "k6" scenario.
//
// DualRegion renders the platform and load-test-setup charts as one half of a dual region cluster
// (dual_region=true). The scenario name must end in -ra (region A) or -rb (region B), as the
// namespace does. A set Workload is passed to both renders, unless PlatformOnly renders only the platform chart
// with PlatformScenario. Only supported on versions with camunda-platform-values-dual-region.yaml
// (main, stable-810).
//
// PlatformOnly, when true, renders only the platform chart. Use it for
// scenarios whose assertions are scoped to platform-only templates.
//
// PlatformScenario, when set, passes scenario=<x> to the platform template target, so the
// platform chart renders with that workload's overrides. Combine it with PlatformOnly and a
// PathFilter, as in "stress-platform-config".
//
// PathFilter, when set, restricts golden comparison (and, under
// -update-golden, what gets committed) to rendered manifest paths that equal one of
// these entries or start with one as a directory prefix, relative to each chart's own output tree — e.g.
// "templates/orchestration" keeps templates/orchestration/statefulset.yaml
// but drops everything else. Use this for scenarios whose purpose is
// verifying one narrow area (a specific bugfix's blast radius): committing
// and diffing the full rendered tree for every combination isn't worth the
// review noise when only a handful of files are actually relevant. Leave
// empty (the default) to keep comparing every rendered file, unchanged from
// today's behavior.
type scenario struct {
	Name                string
	Storage             string // elasticsearch | opensearch | postgresql | none
	Optimize            bool
	Stable              bool
	Workload            string // "" = default profile; e.g. "stress", "realistic"
	SetupTarget         string // named make target for template-load-test-setup variants
	PhysicalTenantCount int
	DualRegion          bool   // one half of a dual region cluster, named by the -ra/-rb suffix
	PlatformOnly        bool
	PathFilter          []string
	ExtraArgs           []string // extra newLoadTest.sh flags, e.g. "--use-pgbouncer"
	MakeVars            []string // extra make variable assignments, e.g. "enable_optimize_report_metrics=true"
	OnlyVersions        []string // when set, the scenario runs on these versions only
	PlatformScenario    string   // when set, passed as scenario=<x> to the platform template target
}

// versionedScenario defines a scenario with a specific version
type versionedScenario struct {
	scenario
	Version string
}

// scenarios covers every unique rendering path produced by the Makefile.
// postgresql is used as the representative rdbms backend (all rdbms types share
// the same rdbms.yaml base; only the storage-specific file differs).
//
// The workload scenarios (stress, realistic) are the profiles we run most often.
// They change the load-tester flags (and, for stress, the leader balancer), so they use
// elasticsearch as a fixed backend and render the combined load-test-setup chart.
// The platform side of stress is covered by stress-platform-config. "realistic" pulls a
// values file from the camunda-load-tests-helm repo at render time — the same
// live-latest policy as the load-tester chart itself, so its golden is
// regenerated when that file changes.
var defaultScenarios = []scenario{
	{Name: "elasticsearch", Storage: "elasticsearch", Optimize: true, Stable: false},
	// no-optimize scenarios only exist to catch the ES/OS exporter/Optimize
	// interaction bug (see PR #57771) — scoped to the orchestration templates
	// where that config actually appears, not the full rendered tree.
	// stable-87 uses the pre-orchestration zeebe template path.
	{Name: "elasticsearch-no-optimize", Storage: "elasticsearch", Optimize: false, Stable: false,
		PlatformOnly: true, PathFilter: []string{"templates/orchestration", "templates/zeebe"}},
	{Name: "opensearch", Storage: "opensearch", Optimize: true, Stable: false},
	{Name: "opensearch-no-optimize", Storage: "opensearch", Optimize: false, Stable: false,
		PlatformOnly: true, PathFilter: []string{"templates/orchestration", "templates/zeebe"}},
	{Name: "rdbms", Storage: "postgresql", Optimize: false, Stable: false},
	{Name: "rdbms-optimize", Storage: "postgresql", Optimize: true, Stable: false},
	{Name: "none", Storage: "none", Optimize: false, Stable: false},
	// Optimize cannot run without a secondary storage backend, so this covers
	// that enable_optimize=true is correctly ignored (rather than crashing or
	// silently misconfiguring the ES/OS exporter) when storage is disabled.
	{Name: "none-optimize", Storage: "none", Optimize: true, Stable: false},
	{Name: "elasticsearch-stable", Storage: "elasticsearch", Optimize: true, Stable: true},
	{Name: "opensearch-stable", Storage: "opensearch", Optimize: true, Stable: true},
	{Name: "rdbms-stable", Storage: "postgresql", Optimize: false, Stable: true},
	{Name: "stress", Storage: "elasticsearch", Optimize: true, Stable: false, Workload: "stress"},
	// The stress rate depends on the storage and protocol, see capacity.json.
	{Name: "stress-none", Storage: "none", Optimize: false, Stable: false, Workload: "stress"},
	{Name: "stress-rdbms", Storage: "postgresql", Optimize: false, Stable: false, Workload: "stress", OnlyVersions: []string{"main"}},
	// The rate per storage and protocol is selected in common.mk from capacity.json. These keep only the
	// starter, which shows the rate and the protocol, for the combinations the scenarios above do not
	// cover: gRPC where it differs from REST, and a storage without a measurement.
	{Name: "stress-rdbms-grpc", Storage: "postgresql", Optimize: false, Stable: false, Workload: "stress",
		MakeVars: []string{"prefer_rest=false"}, PathFilter: []string{"charts/load-tester/templates/starter.yaml"}, OnlyVersions: []string{"main"}},
	{Name: "stress-opensearch", Storage: "opensearch", Optimize: false, Stable: false, Workload: "stress",
		PathFilter: []string{"charts/load-tester/templates/starter.yaml"}, OnlyVersions: []string{"main"}},
	{Name: "stress-opensearch-grpc", Storage: "opensearch", Optimize: false, Stable: false, Workload: "stress",
		MakeVars: []string{"prefer_rest=false"}, PathFilter: []string{"charts/load-tester/templates/starter.yaml"}, OnlyVersions: []string{"main"}},
	{Name: "stress-mysql", Storage: "mysql", Optimize: false, Stable: false, Workload: "stress",
		PathFilter: []string{"charts/load-tester/templates/starter.yaml"}, OnlyVersions: []string{"main"}},
	{Name: "stress-mysql-grpc", Storage: "mysql", Optimize: false, Stable: false, Workload: "stress",
		MakeVars: []string{"prefer_rest=false"}, PathFilter: []string{"charts/load-tester/templates/starter.yaml"}, OnlyVersions: []string{"main"}},
	// The stress workload scenarios above render only the load-test-setup chart. This one renders
	// the platform chart with scenario=stress and keeps only the broker ConfigMap, so the stress
	// overrides that land in the broker configuration (consistency checks off, 1m archiver
	// wait) are snapshot-tested. 8.8 and 8.7 keep their broker ConfigMap in another file.
	{Name: "stress-platform-config", Storage: "elasticsearch", Optimize: true, Stable: false,
		PlatformOnly: true, PlatformScenario: "stress",
		PathFilter: []string{
			"templates/orchestration/configmap.yaml",
			"templates/orchestration/configmap-unified.yaml",
			"templates/zeebe/configmap.yaml",
		}},
	// Without secondary storage the stress config must not mention the Camunda Exporter: a raw
	// zeebe.broker.exporters.camundaexporter property creates an exporter without a className and the
	// brokers fail to start.
	{Name: "stress-platform-config-none", Storage: "none", Optimize: false, Stable: false,
		PlatformOnly: true, PlatformScenario: "stress", OnlyVersions: []string{"stable-88"},
		PathFilter: []string{
			"templates/orchestration/configmap.yaml",
			"templates/orchestration/configmap-unified.yaml",
			"templates/zeebe/configmap.yaml",
		}},
	{Name: "realistic", Storage: "elasticsearch", Optimize: true, Stable: false, Workload: "realistic"},
	// SetupTarget scenarios render only the load-test-setup chart via a named
	// Makefile target, verifying opt-in chart features without duplicating the
	// full storage matrix.
	{Name: "chaos-killer", Storage: "elasticsearch", Optimize: false, SetupTarget: "template-load-test-setup-chaos"},
	// The only scenario that snapshots the k6 manifests (templates/k6). It runs on main only to
	// limit the size of the golden files; remove OnlyVersions to cover other versions.
	{Name: "k6", Storage: "elasticsearch", Optimize: false, SetupTarget: "template-load-test-setup", PathFilter: []string{"templates/k6"}, OnlyVersions: []string{"main"}},
	// The CNPG Pooler (PgBouncer) is baked in at scaffold time via
	// newLoadTest.sh --use-pgbouncer (see ExtraArgs below), and only applies
	// to postgresql, unlike chaos-killer above, so this scaffolds with
	// postgresql storage rather than an arbitrary one.
	{Name: "rdbms-pooler", Storage: "postgresql", Optimize: false, SetupTarget: "template-load-test-setup", ExtraArgs: []string{"--use-pgbouncer"}},
	// physical_tenant_count=1 deploys a pt1 tenant alongside the default one, sharing the
	// default tenant's secondary storage (table prefix for rdbms, index prefix for ES/OS,
	// REST-routing/authorization only for none). One scenario per storage type; N>1 is
	// deliberately not covered by golden snapshots (loop correctness is exercised by a
	// manual load test instead — see the load-tests README).
	{Name: "elasticsearch-physical-tenants", Storage: "elasticsearch", Optimize: true, PhysicalTenantCount: 1},
	{Name: "opensearch-physical-tenants", Storage: "opensearch", Optimize: true, PhysicalTenantCount: 1},
	{Name: "rdbms-physical-tenants", Storage: "postgresql", Optimize: false, PhysicalTenantCount: 1},
	{Name: "none-physical-tenants", Storage: "none", Optimize: false, PhysicalTenantCount: 1},
	// Both halves of a dual region cluster, in the default load test setup (Elasticsearch, Optimize,
	// realistic workload): every exporter id must target the same Elasticsearch in both regions,
	// which only shows when region-a and region-b are compared. Region-b starts without load
	// generators and without the leader balancer. Optimize runs in region A only, but the
	// brokers of both regions export the zeebe-record indices to region A's Elasticsearch, so
	// region-b renders the exporter without deploying Optimize.
	{Name: "optimize-dual-region-ra", Storage: "elasticsearch", Optimize: true, DualRegion: true, Workload: "realistic"},
	{Name: "optimize-dual-region-rb", Storage: "elasticsearch", Optimize: true, DualRegion: true, Workload: "realistic"},
	// scenario=stress adds its broker overrides to the dual region override file and shortens the
	// archiver wait of the exporters, the one branch of the merge the scenarios above do not take.
	// The stress workload itself is covered by the stress scenarios, so only the broker ConfigMap, where
	// the merged override lands, is snapshot-tested.
	{Name: "stress-dual-region-config-ra", Storage: "elasticsearch", Optimize: true, DualRegion: true,
		PlatformOnly: true, PlatformScenario: "stress",
		PathFilter: []string{
			"templates/orchestration/configmap.yaml",
			"templates/orchestration/configmap-unified.yaml",
			"templates/zeebe/configmap.yaml",
		}},
	// Without Optimize the legacy zeebe-record exporter is not generated, only the region exporters.
	{Name: "elasticsearch-dual-region-ra", Storage: "elasticsearch", Optimize: false, DualRegion: true},
	// Without secondary storage there is nothing to export to, so no exporters are generated.
	{Name: "none-dual-region-ra", Storage: "none", DualRegion: true},
}

// dualRegionVersions are the setup versions with camunda-platform-values-dual-region.yaml.
var dualRegionVersions = []string{"main", "stable-810"}

// dualRegionVars are the make variables that render a namespace as one half of a dual region
// cluster, which must end in -ra or -rb.
var dualRegionVars = []string{"dual_region=true"}

// versions lists the setup directories under test, each the name of a directory
// under load-tests/setup/ that contains a newLoadTest.sh.
//
// To add a new version, append its directory name here and run:
//
//	make update-golden PATTERN=<version>
//
// to generate its golden files, then commit them. No other code change is needed.
var versions = []string{
	"main",
	"stable-810",
	"stable-89",
	"stable-88",
	"stable-87",
}

// generateScenarios generates the list of possible scenarios for each
// scenarios, from the list of default scenarios.
// On some versions, a specific scenario may not always be supported ; or we
// may want to drop specific scenarios which are not useful to test.
func generateScenarios(versions []string, scenarios []scenario) []versionedScenario {
	result := make([]versionedScenario, 0)

	for _, v := range versions {
		for _, s := range scenarios {

			if len(s.OnlyVersions) > 0 && !slices.Contains(s.OnlyVersions, v) {
				continue
			}

			// Filter out known invalid scenarios.
			if v == "stable-88" {
				if s.Storage == "postgresql" {
					continue
				}
			}

			if v == "stable-87" {
				if s.Storage != "elasticsearch" && s.Storage != "none" {
					// Only elasticsearch and none are supported on 8.7
					continue
				}
			}

			// physical_tenant_count > 0 requires product-side physical-tenant config
			// support, present on main and stable-810 only.
			if s.PhysicalTenantCount > 0 && v != "main" && v != "stable-810" {
				continue
			}

			if s.DualRegion && !slices.Contains(dualRegionVersions, v) {
				continue
			}

			scenario := versionedScenario{
				Version:  v,
				scenario: s,
			}

			result = append(result, scenario)
		}
	}

	return result
}

func TestGoldenFiles(t *testing.T) {
	scenarios := generateScenarios(versions, defaultScenarios)

	t.Logf("Testing %d setup version(s): %v (%d total scenarios)", len(versions), versions, len(scenarios))

	for _, s := range scenarios {
		// Namespace is unique per (version, scenario) to avoid directory
		// collisions when all sub-tests run in parallel.
		namespace := "c8-golden-" + s.Version + "-" + s.Name

		t.Run(namespace, func(t *testing.T) {
			t.Parallel()

			ns := Scaffold(t, s.Version, namespace, s.Storage, strconv.FormatBool(s.Optimize), s.ExtraArgs...)
			defer ns.Cleanup()

			// Checked before Workload: that branch renders only the load-test-setup chart, while
			// a dual region workload also changes the platform's application-override.yml.
			if s.DualRegion {
				scenario := s.Workload
				if s.PlatformScenario != "" {
					scenario = s.PlatformScenario
				}
				renderAndAssert(t, s.Version, s.Name, "platform", ns, "template", scenario, s.PathFilter, dualRegionVars...)
				if !s.PlatformOnly {
					renderAndAssert(t, s.Version, s.Name, "load-test-setup", ns, "template-load-test-setup", s.Workload, s.PathFilter, dualRegionVars...)
				}
				return
			}

			if s.Workload != "" {
				renderAndAssert(t, s.Version, s.Name, "load-test-setup", ns, "template-load-test-setup", s.Workload, s.PathFilter, s.MakeVars...)
				return
			}

			// SetupTarget scenarios verify opt-in load-test-setup features
			// via their dedicated Makefile target. They render only that
			// chart to avoid duplicating the full platform/load-tester matrix.
			if s.SetupTarget != "" {
				renderAndAssert(t, s.Version, s.Name, "load-test-setup", ns, s.SetupTarget, "", s.PathFilter, s.MakeVars...)
				return
			}

			// The platform chart has separate make targets for the
			// install vs install-stable values composition.
			platformTarget := "template"
			if s.Stable {
				platformTarget = "template-stable"
			}

			var extraVars []string
			if s.PhysicalTenantCount > 0 {
				extraVars = append(extraVars, fmt.Sprintf("physical_tenant_count=%d", s.PhysicalTenantCount))
			}

			renderAndAssert(t, s.Version, s.Name, "platform", ns, platformTarget, s.PlatformScenario, s.PathFilter, extraVars...)
			if s.PlatformOnly {
				return
			}
			renderAndAssert(t, s.Version, s.Name, "load-test-setup", ns, "template-load-test-setup", "", s.PathFilter, extraVars...)
		})
	}
}

// saasScenarios are the Makefile targets of the saas-default setup that render the
// camunda-load-tests chart. Goldens live under golden/saas-default/<name>/.
var saasScenarios = []struct{ Name, Target string }{
	{"default", "template"},
	{"realistic", "realistic-template"},
	{"typical", "typical-template"},
}

func TestSaasGoldenFiles(t *testing.T) {
	for _, s := range saasScenarios {
		namespace := "c8-golden-saas-" + s.Name
		testName := "c8-golden-saas-default-" + s.Name

		t.Run(testName, func(t *testing.T) {
			t.Parallel()

			ns := ScaffoldSaas(t, namespace)
			defer ns.Cleanup()

			renderAndAssert(t, "saas-default", s.Name, "camunda-load-tests", ns, s.Target, "", nil)
		})
	}
}

// TestInstallLoadTestSetupKeepsMakefileFlagsWhenAdditionalConfigurationIsProvided
// simulates the real CI invocation (load-test-install-camunda-platform.sh), which always sets
// additional_load_test_setup_configuration on the make command line. In GNU
// Make, a command-line-origin variable silently suppresses any later `+=` to
// it inside the Makefile, so a makefile-computed default routed through that
// variable would be dropped in real CI while a plain `make` invocation still
// looks fine. Runs across every versioned setup dir so a version-specific
// regression of this pattern (as happened in stable-88/stable-89) fails here
// instead of only surfacing in a manual review pass.
func TestInstallLoadTestSetupKeepsMakefileFlagsWhenAdditionalConfigurationIsProvided(t *testing.T) {
	for _, version := range versions {
		t.Run(version, func(t *testing.T) {
			t.Parallel()

			ns := Scaffold(t, version, "c8-golden-setup-flags-"+version, "elasticsearch", "true")
			defer ns.Cleanup()

			cmd := exec.Command(
				"make",
				"-n",
				"install-load-test-setup",
				"chaos=true",
				"additional_load_test_setup_configuration=--set metricsExporter.image.tag=test-tag",
			)
			cmd.Dir = ns.Dir
			out, err := cmd.CombinedOutput()
			require.NoError(t, err, "make dry-run failed:\n%s", string(out))

			helmCommand := string(out)
			require.Contains(t, helmCommand, "--set chaosKiller.enabled=true")
			require.Contains(t, helmCommand, "--set metricsExporter.image.tag=test-tag")
			require.Less(
				t,
				strings.Index(helmCommand, "--set chaosKiller.enabled=true"),
				strings.Index(helmCommand, "--set metricsExporter.image.tag=test-tag"),
			)
		})
	}
}

// TestShouldSetADeadlineOnTheNamespaceAtCreation checks that the namespace gets the deadline of
// today before the install. If the install fails, the TTL cleanup still deletes the namespace.
// Stubs replace kubectl and helm: kubectl records its calls, and helm fails like a broken install.
func TestShouldSetADeadlineOnTheNamespaceAtCreation(t *testing.T) {
	for _, version := range versions {
		t.Run(version, func(t *testing.T) {
			t.Parallel()

			// given
			ns := Scaffold(t, version, "c8-golden-namespace-deadline-"+version, "elasticsearch", "false")
			defer ns.Cleanup()
			stubs := t.TempDir()
			log := filepath.Join(stubs, "calls.log")
			writeStub(t, stubs, "kubectl", `echo "kubectl $*" >> "$STUB_LOG"
case "$1" in
  get) exit 1 ;;
  create) cat >> "$STUB_LOG" ;;
esac`)
			writeStub(t, stubs, "helm", `echo "helm $*" >> "$STUB_LOG"; exit 1`)

			// when
			cmd := exec.Command("make", "install-load-test-setup")
			cmd.Dir = ns.Dir
			cmd.Env = append(os.Environ(), "PATH="+stubs+":"+os.Getenv("PATH"), "STUB_LOG="+log)
			out, err := cmd.CombinedOutput()

			// then
			require.Error(t, err, "expected the stub helm to fail the install:\n%s", string(out))
			calls, readErr := os.ReadFile(log)
			require.NoError(t, readErr)
			install := strings.Index(string(calls), "helm upgrade load-test-setup")
			require.NotEqual(t, -1, install, "expected an install step:\n%s", calls)
			beforeInstall := string(calls[:install])
			require.Contains(t, beforeInstall, "kubectl create -f -")
			require.Contains(t, beforeInstall, "name: "+ns.Name)
			require.Contains(t, beforeInstall, `deadline-date: "`+time.Now().Format("2006-01-02")+`"`)
		})
	}
}

// TestShouldUseTheValuesOfTheWorkloadFolder makes sure that the values.yaml in workload_dir
// configures the starter and the workers, so that the command needs only workload_dir.
func TestShouldUseTheValuesOfTheWorkloadFolder(t *testing.T) {
	for _, version := range versions {
		t.Run(version, func(t *testing.T) {
			t.Parallel()

			// given
			ns := Scaffold(t, version, "c8-golden-workload-values-"+version, "elasticsearch", "false")
			defer ns.Cleanup()
			workloadDir := t.TempDir()
			require.NoError(t, os.WriteFile(filepath.Join(workloadDir, "values.yaml"), []byte(`load-tester:
  starter:
    bpmnXmlPath: /workload/my-process.bpmn
  workers:
    worker:
      jobType: my-job-type
`), 0o644))

			// when
			root := ns.Render(t, "template-load-test-setup", "", "workload_dir="+workloadDir)

			// then
			starter, err := os.ReadFile(filepath.Join(root, "charts", "load-tester", "templates", "starter.yaml"))
			require.NoError(t, err)
			require.Contains(t, string(starter), `value: "/workload/my-process.bpmn"`)
			workers, err := os.ReadFile(filepath.Join(root, "charts", "load-tester", "templates", "workers.yaml"))
			require.NoError(t, err)
			require.Contains(t, string(workers), `value: "my-job-type"`)
		})
	}
}

// TestShouldCreateTheWorkloadConfigMapFromAnyFolder makes sure that the custom workload can be in
// any folder, and that load tests without a workload do not create the ConfigMap.
func TestShouldCreateTheWorkloadConfigMapFromAnyFolder(t *testing.T) {
	for _, version := range versions {
		for _, withWorkload := range []bool{false, true} {
			name := fmt.Sprintf("%s-workload-%t", version, withWorkload)
			t.Run(name, func(t *testing.T) {
				t.Parallel()

				// given
				ns := Scaffold(t, version, "c8-golden-workload-"+name, "elasticsearch", "false")
				defer ns.Cleanup()
				stubs := t.TempDir()
				log := filepath.Join(stubs, "calls.log")
				writeStub(t, stubs, "kubectl", `echo "kubectl $*" >> "$STUB_LOG"`)
				writeStub(t, stubs, "helm", `echo "helm $*" >> "$STUB_LOG"; exit 1`)
				args := []string{"install-load-test-setup"}
				workloadDir := t.TempDir()
				if withWorkload {
					args = append(args, "workload_dir="+workloadDir)
				}

				// when
				cmd := exec.Command("make", args...)
				cmd.Dir = ns.Dir
				cmd.Env = append(os.Environ(), "PATH="+stubs+":"+os.Getenv("PATH"), "STUB_LOG="+log)
				out, err := cmd.CombinedOutput()

				// then
				require.Error(t, err, "expected the stub helm to fail the install:\n%s", string(out))
				calls, readErr := os.ReadFile(log)
				require.NoError(t, readErr)
				install := strings.Index(string(calls), "helm upgrade load-test-setup")
				require.NotEqual(t, -1, install, "expected an install step:\n%s", calls)
				beforeInstall := string(calls[:install])
				createConfigMap := "kubectl create configmap load-test-workload --namespace " + ns.Name +
					" --from-file=" + workloadDir + " --dry-run=client -o yaml"
				if withWorkload {
					require.Contains(t, beforeInstall, createConfigMap)
					require.Contains(t, beforeInstall, "kubectl apply --server-side --field-manager=load-test-setup -f -")
				} else {
					require.NotContains(t, string(calls), "configmap")
				}
			})
		}
	}
}

// writeStub writes an executable shell script with the given body.
func writeStub(t *testing.T, dir, name, body string) {
	t.Helper()
	path := filepath.Join(dir, name)
	require.NoError(t, os.WriteFile(path, []byte("#!/bin/sh\n"+body+"\n"), 0o755))
}

// TestShouldIgnoreCommandLineEnableOptimizeWhenStorageIsNone simulates a caller that
// passes `secondary_storage=none enable_optimize=true` on the make command line when the
// user leaves enable-optimize at its default. Command-line origin overrides the
// `enable_optimize ?= false` baked by newLoadTest.sh, so common.mk itself must
// skip the un-scaffolded camunda-platform-values-optimize*.yaml files for none.
func TestShouldIgnoreCommandLineEnableOptimizeWhenStorageIsNone(t *testing.T) {
	for _, version := range versions {
		t.Run(version, func(t *testing.T) {
			t.Parallel()

			// given
			ns := Scaffold(t, version, "c8-golden-none-cli-opt-"+version, "none", "true")
			defer ns.Cleanup()

			// when / then: helm template succeeds without looking for optimize values files
			ns.Render(t, "template", "", "secondary_storage=none", "enable_optimize=true")
		})
	}
}

// TestShouldFailToRenderWithoutTopologyZone checks that the load-test-setup chart requires a zone.
func TestShouldFailToRenderWithoutTopologyZone(t *testing.T) {
	for _, version := range versions {
		t.Run(version, func(t *testing.T) {
			t.Parallel()

			// given
			ns := Scaffold(t, version, "c8-golden-no-zone-"+version, "elasticsearch", "false")
			defer ns.Cleanup()

			// when
			cmd := exec.Command(
				"make",
				"template-load-test-setup",
				"template_output_dir="+t.TempDir(),
				"additional_load_test_setup_configuration=--set topologyZone=",
			)
			cmd.Dir = ns.Dir
			out, err := cmd.CombinedOutput()

			// then
			require.Error(t, err, "expected the render to fail without a zone:\n%s", string(out))
			require.Contains(t, string(out), "topologyZone is required")
		})
	}
}

// TestShouldRejectUnsupportedDualRegionConfigurations checks that the Makefile refuses dual region
// combinations it cannot deploy before anything is provisioned. The workflow validates its own
// inputs, but a manual `make install dual_region=true ...` only goes through common.mk. The
// checks are parse-time $(error)s, so `make -n` triggers them without rendering any chart.
func TestShouldRejectUnsupportedDualRegionConfigurations(t *testing.T) {
	// The scaffolded namespaces have Optimize disabled, so the other cases pass it explicitly.
	withOptimize := append(slices.Clone(dualRegionVars), "enable_optimize=true")
	cases := []struct {
		name    string
		version string
		storage string
		vars    []string
		want    string
	}{
		{"unsupported-version", "stable-89", "elasticsearch", withOptimize,
			"dual_region=true is not supported for this Camunda version"},
		{"namespace-without-suffix", "main", "elasticsearch", withOptimize,
			"dual_region=true requires a namespace ending in -ra or -rb"},
		{"opensearch", "main", "opensearch", withOptimize,
			"dual_region=true requires secondary_storage=elasticsearch or none"},
		{"physical-tenants", "main", "elasticsearch", append(slices.Clone(withOptimize), "physical_tenant_count=1"),
			"dual_region=true does not support physical_tenant_count > 0"},
	}

	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			t.Parallel()

			// given
			suffix := "-ra"
			if c.name == "namespace-without-suffix" {
				suffix = ""
			}
			ns := Scaffold(t, c.version, "c8-golden-dual-region-reject-"+c.name+suffix, c.storage, "false")
			defer ns.Cleanup()

			// when
			cmd := exec.Command("make", append([]string{"-n", "template"}, c.vars...)...)
			cmd.Dir = ns.Dir
			out, err := cmd.CombinedOutput()

			// then
			require.Error(t, err, "make accepted the configuration:\n%s", string(out))
			require.Contains(t, string(out), c.want)
		})
	}
}

// renderAndAssert renders a chart via the scaffolded Makefile's make target and
// compares (or writes) the resulting manifest tree against the golden directory.
// pathFilter, when non-empty, restricts the comparison to that subset of
// rendered paths (see scenario.PathFilter). extraVars are additional make
// variable assignments forwarded to Render.
func renderAndAssert(t *testing.T, version, scenario, chartName string, ns *ScaffoldedNamespace, makeTarget, workload string, pathFilter []string, extraVars ...string) {
	t.Helper()

	srcDir := ns.Render(t, makeTarget, workload, extraVars...)
	assertGoldenDir(t, version, scenario, chartName, srcDir, *update, pathFilter)
}

// TestNormalize verifies that the normalize function strips expected fields
// and is idempotent.
func TestNormalize(t *testing.T) {
	input := "metadata:\n" +
		"  labels:\n" +
		"    helm.sh/chart: camunda-platform-10.2.0\n" +
		"    app.kubernetes.io/version: \"8.6.0\"\n" +
		"    deadline-date: \"2025-12-31\"\n" +
		"  annotations:\n" +
		"    checksum/config: abc123def456\n" +
		"    configchecksum: 71293a5155b0c5399ca56ba09dc8c7cd\n" +
		"spec:\n" +
		"  containers:\n" +
		"  - image: registry.example.com/camunda/zeebe:8.6.0\n"

	got := normalize(input)

	require.NotContains(t, got, "helm.sh/chart")
	require.NotContains(t, got, "checksum/config")
	require.NotContains(t, got, "configchecksum")
	require.NotContains(t, got, "app.kubernetes.io/version")
	require.NotContains(t, got, "2025-12-31")            // date value normalized away
	require.Contains(t, got, "deadline-date: TEST_DATE") // label kept, value normalized
	require.Contains(t, got, "image: registry.example.com/camunda/zeebe:8.6.0")

	// Idempotent.
	require.Equal(t, got, normalize(got))
}

func TestShouldCollectAllManifestsWithoutPathFilter(t *testing.T) {
	// given
	root := t.TempDir()
	writeTestManifest(t, root, "Chart.yaml", "name: platform\n")
	writeTestManifest(t, root, "templates/orchestration/deployment.yaml", "kind: Deployment\n")

	// when
	manifests := collectManifests(t, root, nil)

	// then
	require.Equal(t, []string{"Chart.yaml", "templates/orchestration/deployment.yaml"}, sortedKeys(manifests))
}

func TestShouldCollectOnlyPathFilterMatches(t *testing.T) {
	// given
	root := t.TempDir()
	writeTestManifest(t, root, "templates/orchestration/deployment.yaml", "kind: Deployment\n")
	writeTestManifest(t, root, "templates/identity/deployment.yaml", "kind: Deployment\n")

	// when
	manifests := collectManifests(t, root, []string{"templates/orchestration"})

	// then
	require.Equal(t, []string{"templates/orchestration/deployment.yaml"}, sortedKeys(manifests))
}

func TestShouldExcludeK6ManifestsUnlessPathFilterSelectsThem(t *testing.T) {
	// given
	root := t.TempDir()
	writeTestManifest(t, root, "templates/k6/statefulset.yaml", "kind: StatefulSet\n")
	writeTestManifest(t, root, "templates/namespace.yaml", "kind: Namespace\n")

	// when / then
	require.Equal(t, []string{"templates/namespace.yaml"}, sortedKeys(collectManifests(t, root, nil)))
	require.Equal(t, []string{"templates/k6/statefulset.yaml"}, sortedKeys(collectManifests(t, root, []string{"templates/k6"})))
}

func TestShouldExcludeReleaseConfigMap(t *testing.T) {
	// given
	root := t.TempDir()
	writeTestManifest(t, root, "templates/common/configmap-release.yaml", "kind: ConfigMap\n")
	writeTestManifest(t, root, "templates/common/configmap.yaml", "kind: ConfigMap\n")

	// when / then
	require.Equal(t, []string{"templates/common/configmap.yaml"}, sortedKeys(collectManifests(t, root, nil)))
}

func TestShouldReturnNoManifestsWhenPathFilterMatchesNothing(t *testing.T) {
	// given
	root := t.TempDir()
	writeTestManifest(t, root, "templates/orchestration/deployment.yaml", "kind: Deployment\n")

	// when
	manifests := collectManifests(t, root, []string{"templates/missing"})

	// then
	require.Empty(t, manifests)
}

func TestShouldMatchPathFilterByExactFileOrDirectoryPrefix(t *testing.T) {
	// given
	filter := []string{"./Chart.yaml", "templates/orchestration/"}

	// when / then
	require.True(t, matchesPathFilter("Chart.yaml", filter))
	require.True(t, matchesPathFilter("templates/orchestration/deployment.yaml", filter))
	require.False(t, matchesPathFilter("templates/orchestration-extra/deployment.yaml", filter))
	require.False(t, matchesPathFilter("templates/identity/deployment.yaml", filter))
}

func writeTestManifest(t *testing.T, root, rel, content string) {
	t.Helper()

	path := filepath.Join(root, filepath.FromSlash(rel))
	require.NoError(t, os.MkdirAll(filepath.Dir(path), 0o755))
	require.NoError(t, os.WriteFile(path, []byte(content), 0o644))
}
