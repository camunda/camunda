"""Builds the `make` arguments that install a scaffolded load test folder.

common.mk declares every variable passed here with `?=`. A variable given on the `make` command line
ignores later `+=` in the Makefiles, even when its value is empty, so the three `additional_*`
variables are always passed: an omitted one would change which Makefile flags survive.
"""

from dataclasses import dataclass


@dataclass(frozen=True)
class InstallInputs:
    namespace: str
    target: str
    image_tag: str
    image_repository: str
    image_registry: str
    camunda_repository: str
    optimize_repository: str
    enable_optimize: bool
    metrics_exporter_built: bool
    chaos: bool
    physical_tenant_count: int
    optimize_tag: str = ""
    orchestration_tag: str = ""
    identity_tag: str = ""
    connectors_tag: str = ""
    physical_tenant_profiles: str = ""
    load_test_load: str = ""
    platform_helm_values: str = ""
    load_test_setup_helm_values: str = ""
    scenario: str = ""
    dual_region: bool = False


def _join(flags: list[str]) -> str:
    return " ".join(flag for flag in flags if flag)


def _bool(value: bool) -> str:
    return "true" if value else "false"


def load_test_flags(inputs: InstallInputs) -> list[str]:
    """Flags of the load tester chart: the images built for this run, then the caller's flags."""
    return [
        f"--set global.image.tag={inputs.image_tag}",
        f"--set global.image.repository={inputs.image_repository}",
        "--set global.image.pullSecrets[0].name=harbor-registry",
        inputs.load_test_load,
    ]


def platform_flags(inputs: InstallInputs) -> list[str]:
    """Flags of the Camunda platform chart: the component images, then the caller's flags."""
    flags = [
        f"--set orchestration.image.registry={inputs.image_registry}",
        f"--set orchestration.image.repository={inputs.camunda_repository}",
        f"--set orchestration.image.tag={inputs.orchestration_tag or inputs.image_tag}",
    ]
    if inputs.enable_optimize:
        if inputs.optimize_tag:
            # An explicit tag selects the Docker Hub image the chart points at.
            flags.append(f"--set optimize.image.tag={inputs.optimize_tag}")
        elif not inputs.orchestration_tag:
            # A custom build without an explicit tag uses the image built for this run.
            flags += [
                f"--set optimize.image.registry={inputs.image_registry}",
                f"--set optimize.image.repository={inputs.optimize_repository}",
                f"--set optimize.image.tag={inputs.image_tag}",
            ]
    if inputs.identity_tag:
        flags.append(f"--set identity.image.tag={inputs.identity_tag}")
    if inputs.connectors_tag:
        flags.append(f"--set connectors.image.tag={inputs.connectors_tag}")
    flags.append(inputs.platform_helm_values)
    return flags


def load_test_setup_flags(inputs: InstallInputs) -> list[str]:
    """Flags of the load test setup chart: the caller's flags, then the metrics exporter image.

    Without a metrics exporter build in this run, the chart keeps its `latest` tag, which the main
    branch CI publishes.
    """
    flags = [inputs.load_test_setup_helm_values]
    if inputs.metrics_exporter_built:
        flags.append(f"--set metricsExporter.image.tag={inputs.image_tag}")
    return flags


def make_arguments(inputs: InstallInputs) -> list[str]:
    arguments = [
        inputs.target,
        f"scenario={inputs.scenario}",
        f"chaos={_bool(inputs.chaos)}",
        f"physical_tenant_count={inputs.physical_tenant_count}",
        f"physical_tenant_profiles={inputs.physical_tenant_profiles}",
        f"additional_platform_configuration={_join(platform_flags(inputs))}",
        f"additional_load_test_configuration={_join(load_test_flags(inputs))}",
        f"additional_load_test_setup_configuration={_join(load_test_setup_flags(inputs))}",
    ]
    # common.mk validates the namespace suffix and the other dual region requirements.
    if inputs.dual_region:
        arguments.append("dual_region=true")
    return arguments
