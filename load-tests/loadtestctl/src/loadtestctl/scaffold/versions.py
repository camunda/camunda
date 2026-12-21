from dataclasses import dataclass

ALL_STORAGE = ("elasticsearch", "opensearch", "postgresql", "mysql", "mariadb", "mssql", "oracle", "none")
RDBMS_STORAGE = ("postgresql", "mysql", "mariadb", "mssql", "oracle")


@dataclass(frozen=True)
class SetupVersion:
    """A versioned setup folder under load-tests/setup/, with the platform chart it installs."""

    name: str
    camunda_platform_helm_chart_version: str
    allowed_storage: tuple[str, ...] = ALL_STORAGE
    # Pinned on the load-test-setup chart's Elasticsearch; empty keeps the chart's default.
    elasticsearch_version: str = ""


# Renovate bumps the chart versions through the `renovate:` comments
# (.github/renovate/team-reliability-testing.json5): keep each comment right above its version.
VERSIONS = (
    SetupVersion(
        name="main",
        # renovate: version=camunda-platform-8.10
        camunda_platform_helm_chart_version="15.4.7",
    ),
    SetupVersion(
        name="stable-87",
        # renovate: version=camunda-platform-8.7
        camunda_platform_helm_chart_version="12.14.7",
        allowed_storage=("elasticsearch", "none"),
        elasticsearch_version="8.17.4",
    ),
    SetupVersion(
        name="stable-88",
        # renovate: version=camunda-platform-8.8
        camunda_platform_helm_chart_version="13.14.10",
        allowed_storage=("elasticsearch", "opensearch", "none"),
        elasticsearch_version="8.18.0",
    ),
    SetupVersion(
        name="stable-89",
        # renovate: version=camunda-platform-8.9
        camunda_platform_helm_chart_version="14.12.7",
        elasticsearch_version="8.18.0",
    ),
    SetupVersion(
        name="stable-810",
        # renovate: version=camunda-platform-8.10
        camunda_platform_helm_chart_version="15.4.7",
        elasticsearch_version="8.18.0",
    ),
)

VERSION_NAMES = tuple(version.name for version in VERSIONS)


def get_version(name: str) -> SetupVersion:
    for version in VERSIONS:
        if version.name == name:
            return version
    raise KeyError(name)
