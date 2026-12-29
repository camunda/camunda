"""Find and delete load test namespaces whose deadline has passed."""

import json
import re
from dataclasses import dataclass
from dataclasses import field
from datetime import date

ISO_DATE = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}")

from loadtestctl.verify.context import kubectl
from loadtestctl.verify.context import log

DEADLINE_LABEL = "deadline-date"
KEYCLOAK_NAMESPACE = "keycloak-operator"
LOAD_TEST_NAMESPACE_LABEL = "camunda.io/load-test-namespace"


class CleanupError(Exception):
    """The namespaces could not be listed."""


@dataclass(frozen=True)
class LoadTestNamespace:
    name: str
    deadline: str


@dataclass
class CleanupResult:
    total: int = 0
    deleted: list[LoadTestNamespace] = field(default_factory=list)
    retained: int = 0
    failed: list[str] = field(default_factory=list)

    def output(self) -> str:
        """The NAMESPACES and STATS step outputs in the multi-line `$GITHUB_OUTPUT` syntax.

        NAMESPACES separates the entries with a literal backslash-n, not a newline: the Slack step embeds the
        value in a double-quoted YAML string, which turns `\\n` into a line break but folds a real newline
        into a space.
        """
        namespaces = "".join(f" * {namespace.name} (deadline: {namespace.deadline})\\n" for namespace in self.deleted)
        stats = f"*Total namespaces:* {self.total}  |  *Deleted:* {len(self.deleted)}  |  *Retained:* {self.retained}"
        return f"NAMESPACES<<EOF\n{namespaces}\nEOF\nSTATS<<EOF\n{stats}\nEOF\n"


def list_namespaces() -> list[LoadTestNamespace]:
    result = kubectl("get", "namespace", "-l", DEADLINE_LABEL, "-o", "json")
    if result.returncode != 0:
        raise CleanupError(f"Could not list the namespaces: {result.stderr.strip()}")
    try:
        items = json.loads(result.stdout)["items"]
        return [
            LoadTestNamespace(item["metadata"]["name"], item["metadata"]["labels"][DEADLINE_LABEL]) for item in items
        ]
    except (KeyError, TypeError, ValueError) as error:
        raise CleanupError(f"Unexpected output of kubectl get namespace: {error!r}") from error


def is_expired(namespace: LoadTestNamespace, cutoff: date) -> bool:
    """Whether the deadline is on or before the cutoff, so a namespace is still deleted when a run was missed.

    A deadline that is not an ISO date (YYYY-MM-DD) is never expired, so a mistyped label cannot delete a namespace.
    """
    try:
        # fromisoformat alone also takes 20261221 or week dates such as 2026-W51-1.
        if not ISO_DATE.fullmatch(namespace.deadline):
            raise ValueError(namespace.deadline)
        deadline = date.fromisoformat(namespace.deadline)
    except ValueError:
        log(f"Retaining namespace {namespace.name}: label {DEADLINE_LABEL}={namespace.deadline!r} is not an ISO date")
        return False
    return deadline <= cutoff


def delete_namespace(name: str) -> bool:
    """Delete the namespace and the Keycloak instance and secrets the load test has in the Keycloak operator namespace.

    TODO: drop the Keycloak deletion once no load test deploys Keycloak into the keycloak-operator namespace.
    """
    succeeded = True
    for command in (
        ("delete", "namespace", name, "--wait=false"),
        (
            "delete",
            "keycloak,secret",
            "--ignore-not-found",
            "--namespace",
            KEYCLOAK_NAMESPACE,
            "--selector",
            f"{LOAD_TEST_NAMESPACE_LABEL}={name}",
        ),
    ):
        result = kubectl(*command, merge_stderr=True)
        if result.stdout.strip():
            log(result.stdout.rstrip())
        if result.returncode != 0:
            log(f"Failed: kubectl {' '.join(command)}")
            succeeded = False
    return succeeded


def clean_up(cutoff: date, execute: bool) -> CleanupResult:
    log(f"Date used for deletion: {cutoff.isoformat()}")
    if not execute:
        log("Running in DRY-RUN mode. No namespaces will be deleted. Pass --execute to delete.")

    result = CleanupResult()
    for namespace in list_namespaces():
        result.total += 1
        if not is_expired(namespace, cutoff):
            result.retained += 1
            continue
        result.deleted.append(namespace)
        if not execute:
            log(f"[DRY-RUN] Would delete namespace: {namespace.name} (deadline: {namespace.deadline})")
        elif not delete_namespace(namespace.name):
            result.failed.append(namespace.name)

    eligible = "".join(f"\n * {namespace.name} (deadline: {namespace.deadline})" for namespace in result.deleted)
    log(f"Namespaces eligible for deletion:{eligible}")
    log(f"Stats: total={result.total} deleted={len(result.deleted)} retained={result.retained}")
    return result
