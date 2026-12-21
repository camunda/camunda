from collections.abc import Sequence
from pathlib import Path


class RecordingRunner:
    """Stands in for subprocess: records each command and reports success."""

    def __init__(self) -> None:
        self.commands: list[Sequence[str]] = []

    def __call__(self, command: Sequence[str]) -> int:
        self.commands.append(command)
        return 0


def make_setup_dir(root: Path) -> Path:
    """A minimal load-tests/setup folder with a `main` version, enough to scaffold every storage."""
    setup = root / "setup"
    values = setup / "main" / "values"
    values.mkdir(parents=True)
    (setup / "main" / "Makefile").write_text(
        "namespace ?= __NAMESPACE__\nstorage ?= __STORAGE_TYPE__\noptimize ?= __ENABLE_OPTIMIZE__\n"
    )
    (setup / "main" / "databases").mkdir()
    (setup / "main" / "databases" / "postgresql.yaml").write_text("kind: Cluster\n")
    for name in [
        "camunda-platform-override-values.yaml",
        "values-stable.yaml",
        "camunda-platform-values-elasticsearch.yaml",
        "camunda-platform-values-opensearch.yaml",
        "camunda-platform-values-mysql.yaml",
        "camunda-platform-values-none.yaml",
        "camunda-platform-values-rdbms.yaml",
        "camunda-platform-values-optimize.yaml",
        "camunda-platform-values-optimize-elasticsearch.yaml",
        "camunda-platform-values-dual-region.yaml",
    ]:
        (values / name).write_text(f"# {name}\n")
    (values / "camunda-platform-values-defaults.yaml").write_text(
        "zone: __AVAILABILITY_ZONE__\nauthor: __AUTHOR__\nnamespace: __NAMESPACE__\n"
    )
    (values / "camunda-platform-values-postgresql.yaml").write_text(
        "url: jdbc:postgresql://postgresql-rw:5432/camunda\n"
    )
    (setup / "scenarios").mkdir()
    for name in ["load-tester-values-defaults.yaml", "load-tester-values-realistic-benchmark.yaml"]:
        (setup / "scenarios" / name).write_text(f"# {name}\n")
    (setup / "charts" / "load-test-setup").mkdir(parents=True)
    (setup / "charts" / "load-test-setup" / "Chart.yaml").write_text("name: load-test-setup\n")
    return setup
