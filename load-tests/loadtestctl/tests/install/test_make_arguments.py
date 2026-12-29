from dataclasses import replace

from loadtestctl.install.make_arguments import InstallInputs
from loadtestctl.install.make_arguments import make_arguments

CUSTOM_BUILD = InstallInputs(
    namespace="c8-test",
    target="install",
    image_tag="ck-abc",
    image_repository="registry.camunda.cloud/team-zeebe",
    image_registry="registry.camunda.cloud",
    camunda_repository="team-zeebe/camunda",
    optimize_repository="team-zeebe/optimize",
    enable_optimize=False,
    metrics_exporter_built=False,
    chaos=False,
    physical_tenant_count=0,
)

LOAD_TEST = (
    "additional_load_test_configuration=--set global.image.tag=ck-abc "
    "--set global.image.repository=registry.camunda.cloud/team-zeebe "
    "--set global.image.pullSecrets[0].name=harbor-registry"
)
ORCHESTRATION = (
    "--set orchestration.image.registry=registry.camunda.cloud "
    "--set orchestration.image.repository=team-zeebe/camunda "
    "--set orchestration.image.tag=ck-abc"
)


def variables(inputs: InstallInputs) -> dict[str, str]:
    return dict(argument.split("=", 1) for argument in make_arguments(inputs)[1:])


def test_should_pass_every_variable_even_when_empty() -> None:
    assert make_arguments(CUSTOM_BUILD) == [
        "install",
        "scenario=",
        "chaos=false",
        "physical_tenant_count=0",
        "physical_tenant_profiles=",
        f"additional_platform_configuration={ORCHESTRATION}",
        LOAD_TEST,
        "additional_load_test_setup_configuration=",
    ]


def test_should_pass_the_run_options_unchanged() -> None:
    inputs = replace(
        CUSTOM_BUILD,
        target="install-stable",
        scenario="stress",
        chaos=True,
        physical_tenant_count=3,
        physical_tenant_profiles="150:6 50:3",
    )

    arguments = make_arguments(inputs)

    assert arguments[:5] == [
        "install-stable",
        "scenario=stress",
        "chaos=true",
        "physical_tenant_count=3",
        "physical_tenant_profiles=150:6 50:3",
    ]


def test_should_use_the_docker_hub_orchestration_tag_over_the_image_tag() -> None:
    inputs = replace(
        CUSTOM_BUILD, image_registry="docker.io", camunda_repository="camunda/camunda", orchestration_tag="8.10.0"
    )

    assert variables(inputs)["additional_platform_configuration"] == (
        "--set orchestration.image.registry=docker.io "
        "--set orchestration.image.repository=camunda/camunda "
        "--set orchestration.image.tag=8.10.0"
    )


def test_should_use_the_built_optimize_image_for_a_custom_build() -> None:
    inputs = replace(CUSTOM_BUILD, enable_optimize=True)

    assert variables(inputs)["additional_platform_configuration"] == (
        f"{ORCHESTRATION} --set optimize.image.registry=registry.camunda.cloud "
        "--set optimize.image.repository=team-zeebe/optimize --set optimize.image.tag=ck-abc"
    )


def test_should_prefer_the_explicit_optimize_tag() -> None:
    for orchestration_tag in ["", "8.10.0"]:
        inputs = replace(CUSTOM_BUILD, enable_optimize=True, optimize_tag="8.10.1", orchestration_tag=orchestration_tag)

        assert variables(inputs)["additional_platform_configuration"].endswith(
            "orchestration.image.tag=" + (orchestration_tag or "ck-abc") + " --set optimize.image.tag=8.10.1"
        )


def test_should_keep_the_chart_optimize_image_for_a_docker_hub_orchestration_tag() -> None:
    inputs = replace(CUSTOM_BUILD, enable_optimize=True, orchestration_tag="8.10.0")

    assert "optimize" not in variables(inputs)["additional_platform_configuration"]


def test_should_ignore_the_optimize_tag_without_optimize() -> None:
    inputs = replace(CUSTOM_BUILD, optimize_tag="8.10.1")

    assert variables(inputs)["additional_platform_configuration"] == ORCHESTRATION


def test_should_append_the_component_tags_and_the_platform_values_last() -> None:
    inputs = replace(
        CUSTOM_BUILD, identity_tag="8.10.2", connectors_tag="8.10.3", platform_helm_values="--set a=1 --set b='x y'"
    )

    assert variables(inputs)["additional_platform_configuration"] == (
        f"{ORCHESTRATION} --set identity.image.tag=8.10.2 --set connectors.image.tag=8.10.3 --set a=1 --set b='x y'"
    )


def test_should_append_the_load_test_load_after_the_images() -> None:
    inputs = replace(CUSTOM_BUILD, load_test_load="--set load-tester.starter.rate=10")

    assert f"additional_load_test_configuration={variables(inputs)['additional_load_test_configuration']}" == (
        f"{LOAD_TEST} --set load-tester.starter.rate=10"
    )


def test_should_pin_the_metrics_exporter_after_the_setup_values() -> None:
    inputs = replace(CUSTOM_BUILD, metrics_exporter_built=True, load_test_setup_helm_values="--set x=1")

    assert variables(inputs)["additional_load_test_setup_configuration"] == (
        "--set x=1 --set metricsExporter.image.tag=ck-abc"
    )


def test_should_add_dual_region_last() -> None:
    arguments = make_arguments(replace(CUSTOM_BUILD, dual_region=True))

    assert arguments[-1] == "dual_region=true"
    assert "dual_region=true" not in make_arguments(CUSTOM_BUILD)
