#!/usr/bin/env python3
"""Read Kubernetes logs, events, audit logs and preemptions from Cloud Logging.

Usage: gcp-logs.py <container|events|audit|preempt> <namespace> [options]
Run with --help for the options. The output has one tab-separated entry per line, with local times.
Container logs require --output, and a file is summarized. The skill documentation is in SKILL.md.
"""

import argparse
import json
import re
import subprocess
import sys
from collections import Counter
from datetime import UTC, datetime, timedelta
from pathlib import Path
from urllib.parse import quote

# Name of the GKE cluster, which is also the name of its GCP project.
CLUSTER = "camunda-benchmark"
# Format of the entry time in the output, in the local timezone.
OUTPUT_TIME_FORMAT = "%Y-%m-%d %H:%M:%S %Z"
# Event reasons that explain why a pod stopped or did not start, as a filter regex.
TRIAGE_REASONS = "OOMKilling|BackOff|Evicted|FailedScheduling|Killing"
# Hours read when --start is not set.
DEFAULT_WINDOW_HOURS = 6
EXPLORER_URL = "https://console.cloud.google.com/logs/query"


def parse_args() -> argparse.Namespace:
    """Parse the command line."""
    parser = argparse.ArgumentParser(
        description="Read logs from the camunda-benchmark cluster."
    )
    parser.add_argument("mode", choices=["container", "events", "audit", "preempt"])
    parser.add_argument("namespace", help="Kubernetes namespace")
    parser.add_argument(
        "--start",
        help=f'local time, for example "2026-12-11 14:25" (default: {DEFAULT_WINDOW_HOURS} hours before --end)',
    )
    parser.add_argument("--end", help="local time (default: now)")
    parser.add_argument(
        "--pod", action="append", help="container, events: a pod (repeatable)"
    )
    parser.add_argument(
        "--container", action="append", help="container: a container (repeatable)"
    )
    parser.add_argument(
        "--severity",
        default="ERROR",
        help="container: minimum severity, ALL removes the filter",
    )
    parser.add_argument("--match", help="container: free-text match on the message")
    parser.add_argument(
        "--triage", action="store_true", help=f"events: only {TRIAGE_REASONS}"
    )
    parser.add_argument("--limit", type=int, help="maximum number of entries")
    parser.add_argument("--order", choices=["asc", "desc"], default="desc")
    parser.add_argument(
        "--links",
        action="store_true",
        help="add a Logs Explorer link to each entry as the last field",
    )
    parser.add_argument(
        "--output",
        type=Path,
        help="file to write the logs to, or - for stdout (required for container)",
    )
    args = parser.parse_args()
    if args.mode == "container" and args.output is None:
        parser.error("container requires --output")
    if args.output == Path("-"):
        args.output = None
    args.window = time_window(args)
    return args


def all_of(clauses: list[str]) -> str:
    """Join filter clauses with AND, one per line."""
    return "\n".join(f"AND {c}" if i else c for i, c in enumerate(clauses))


def quoted(text: str) -> str:
    """Escape text for a quoted string of a Cloud Logging filter."""
    return text.replace("\\", "\\\\").replace('"', '\\"')


def any_of(field: str, values: list[str]) -> str:
    """Match a field against any of the values."""
    matches = " OR ".join(f'{field}="{quoted(value)}"' for value in values)
    return f"({matches})" if len(values) > 1 else matches


def build_filter(args: argparse.Namespace, with_time: bool = True) -> str:
    """Build the Cloud Logging filter of the mode, namespace and options, with the time window if asked."""

    match args.mode:
        case "container":
            clauses = [
                'resource.type="k8s_container"',
                f'resource.labels.cluster_name="{CLUSTER}"',
                f'resource.labels.namespace_name="{args.namespace}"',
            ]
            if args.severity != "ALL":
                clauses.append(f"severity>={args.severity}")
            if args.pod:
                clauses.append(any_of("resource.labels.pod_name", args.pod))
            if args.container:
                clauses.append(any_of("resource.labels.container_name", args.container))
            if args.match:
                clauses.append(
                    f'(textPayload:"{quoted(args.match)}" OR jsonPayload.message:"{quoted(args.match)}")'
                )

        case "events":
            clauses = [
                f'logName="projects/{CLUSTER}/logs/events"',
                f'resource.labels.cluster_name="{CLUSTER}"',
            ]
            scoped = [f'jsonPayload.involvedObject.namespace="{args.namespace}"']
            if args.pod:
                scoped.append(any_of("jsonPayload.involvedObject.name", args.pod))
            if args.triage:
                scoped.append(f'jsonPayload.reason=~"{TRIAGE_REASONS}"')
                # GKE reports OOMKilling against the node, whose involvedObject has no namespace.
                clauses.append(
                    f'(({" AND ".join(scoped)}) OR jsonPayload.reason="OOMKilling")'
                )
            else:
                clauses.extend(scoped)

        case "audit":
            clauses = [
                'resource.type="k8s_cluster"',
                f'resource.labels.cluster_name="{CLUSTER}"',
                f'protoPayload.resourceName=~"(^|/)namespaces/{args.namespace}(/|$)"',
                r'protoPayload.methodName!~"\.(get|list|watch)$"',
            ]

        case "preempt":
            clauses = [
                'resource.type="gce_instance"',
                'protoPayload.methodName="compute.instances.preempted"',
            ]

    if with_time:
        start, end = args.window
        clauses.append(f'timestamp>="{start}"')
        clauses.append(f'timestamp<="{end}"')

    return all_of(clauses)


# gcloud fields printed for each mode, in output order.
FIELDS: dict[str, list[str]] = {
    "container": [
        "timestamp",
        "resource.labels.pod_name",
        "resource.labels.container_name",
        "severity",
        "jsonPayload.message",
        "textPayload",
    ],
    "events": [
        "timestamp",
        "jsonPayload.involvedObject.name",
        "jsonPayload.reason",
        "jsonPayload.message",
    ],
    "audit": [
        "timestamp",
        "protoPayload.methodName",
        "protoPayload.resourceName",
        "protoPayload.authenticationInfo.principalEmail",
        "protoPayload.authenticationInfo.authoritySelector",
        "protoPayload.status.code",
        "protoPayload.status.message",
    ],
    "preempt": [
        "timestamp",
        "protoPayload.resourceName",
    ],
}
# Maximum number of entries per mode when --limit is not set.
DEFAULT_LIMITS: dict[str, int] = {
    "container": 10000,
    "events": 1000,
    "audit": 1000,
    "preempt": 1000,
}


def read_logs(args: argparse.Namespace) -> list[dict]:
    """Run `gcloud logging read` and return its entries; exit with its code on failure."""
    command = [
        "gcloud",
        "--project",
        CLUSTER,
        "logging",
        "read",
        build_filter(args),
        f"--limit={args.limit or DEFAULT_LIMITS[args.mode]}",
        f"--order={args.order}",
        "--format=json",
    ]

    try:
        return json.loads(
            subprocess.run(
                command, check=True, stdout=subprocess.PIPE, text=True
            ).stdout
        )
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)


def utc_timestamp(moment: datetime) -> str:
    """Format a time for Cloud Logging filters and Logs Explorer links, with milliseconds."""
    return (
        moment.astimezone(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    )


def time_window(args: argparse.Namespace) -> tuple[str, str]:
    """Return the absolute UTC start and end of the queried window."""
    end = (
        datetime.fromisoformat(args.end).astimezone(UTC)
        if args.end
        else datetime.now(UTC)
    )
    start = (
        datetime.fromisoformat(args.start).astimezone(UTC)
        if args.start
        else end - timedelta(hours=DEFAULT_WINDOW_HOURS)
    )
    return utc_timestamp(start), utc_timestamp(end)


def explorer_url(query: str, start: str, end: str) -> str:
    """Build a Logs Explorer link to a query over an absolute time range."""
    return (
        f"{EXPLORER_URL};query={quote(query, safe='')};timeRange={start}%2F{end}"
        f"?project={CLUSTER}"
    )


def parse_timestamp(timestamp: str) -> datetime:
    """Parse an entry timestamp into an aware datetime."""
    return datetime.fromisoformat(timestamp)


def field(entry: dict, path: str) -> str:
    """Return the value at a dotted path of an entry, or an empty string, on a single line."""
    value = entry
    for key in path.split("."):
        if not isinstance(value, dict):
            return ""
        value = value.get(key, "")
    return str(value).replace("\t", " ").replace("\r", "").replace("\n", "\\n")


def entry_link(entry: dict) -> str:
    """Build a Logs Explorer link to one entry, with a window of 5 minutes around it."""
    moment = parse_timestamp(entry["timestamp"]).astimezone(UTC)
    start = utc_timestamp(moment - timedelta(minutes=5))
    end = utc_timestamp(moment + timedelta(minutes=5))
    return explorer_url(f'insertId="{entry["insertId"]}"', start, end)


def format_entries(args: argparse.Namespace, entries: list[dict]) -> str:
    """Format each entry as one tab-separated line, with newlines of messages escaped as \\n."""
    lines = []
    for entry in entries:
        time = (
            parse_timestamp(entry["timestamp"])
            .astimezone()
            .strftime(OUTPUT_TIME_FORMAT)
        )
        values = [time] + [field(entry, path) for path in FIELDS[args.mode][1:]]
        if args.links:
            values.append(entry_link(entry))
        lines.append("\t".join(values))
    return "".join(f"{line}\n" for line in lines)


def save_logs(path: Path, output: str) -> None:
    """Save the logs to a file and print its path and line count."""
    path.write_text(output)
    print(f"file: {path}")
    print(f"lines: {len(output.splitlines())}")


def print_top_messages(output: str) -> None:
    """Print the most frequent container messages, with numbers replaced by N."""
    messages = Counter(
        re.sub(r"\d+", "N", "\t".join(line.split("\t")[4:6]))
        for line in output.splitlines()
    )
    print("top messages:")
    for message, count in messages.most_common(20):
        print(f"{count:7d} {message}")


def main() -> None:
    """Read the logs, print or save them, then print a Logs Explorer link to the queried range."""
    args = parse_args()
    output = format_entries(args, read_logs(args))
    if args.output is None:
        print(output, end="")
    else:
        save_logs(args.output, output)
        if args.mode == "container":
            print_top_messages(output)
    start, end = args.window
    print(f"explorer: {explorer_url(build_filter(args, with_time=False), start, end)}")


if __name__ == "__main__":
    main()
