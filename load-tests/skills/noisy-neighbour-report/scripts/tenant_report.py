#!/usr/bin/env python3
# owner: @camunda/reliability-testing
"""Per physical tenant report of a load test, for the noisy neighbour work.

Answers, for one namespace and one time window: how is the load shared between the tenants, how many
tenants still get the service their own load asks for, and how much do load, latency, secondary storage
latency and the export queue vary between the tenants.

Data comes from Prometheus (the load test one, see `loadtestctl prometheus`):
  * the load tester pods `starter[-ptN]-*` and `worker[-ptN]-*`, one set per tenant, aggregated by tenant
    name (no tenant in the pod name means the default tenant);
  * the broker metrics, which carry the `physicalTenant` label, for the export queue and the context.

Usage:
  tenant_report.py <namespace> [--duration 900] [--end <rfc3339|epoch>] [--reference <namespace>]
                   [--saturating pt1,pt2] [--weights pt2=3] [--output report.md] [--json report.json]

The Prometheus URL, user and password come from LOADTESTCTL_PROMETHEUS_URL, _USER and _PASSWORD, like the
other loadtestctl commands, or from --prometheus-url.
"""

from __future__ import annotations

import argparse
import base64
import json
import math
import os
import re
import statistics
import sys
import time
import urllib.parse
import urllib.request
from collections.abc import Callable
from dataclasses import asdict, dataclass, field
from datetime import datetime

QueryFn = Callable[[str, float | None], list[dict]]

QUANTILES = (0.5, 0.9, 0.99, 0.999)
SLO_QUANTILE = 0.99
DEFAULT_SLO_SECONDS = 5.0
BACKPRESSURE_ERRORS = ("resource_exhausted", "503", "429")
NAMESPACE_RE = re.compile(r"^[a-z0-9]([-a-z0-9]*[a-z0-9])?$")
# A tenant that offers at least this many times the median load of all tenants is the noisy one.
SATURATING_FACTOR = 2.0


class InputError(ValueError):
    """The arguments cannot describe a valid report."""


@dataclass(frozen=True)
class LatencyTargets:
    response: float = DEFAULT_SLO_SECONDS
    availability: float | None = DEFAULT_SLO_SECONDS


@dataclass
class LatencyTail:
    sample_count: float | None = None
    last_finite_bucket_seconds: float | None = None
    overflow_share: float | None = None
    observed_max_seconds: float | None = None

    def lower_bound(self, quantile: float) -> float | None:
        if self.overflow_share is not None and quantile > 1 - self.overflow_share:
            return self.last_finite_bucket_seconds
        return None


@dataclass
class Tenant:
    name: str
    weight: float = 1.0
    role: str = "quiet"
    submitted: float = 0.0
    skipped: float = 0.0
    success: float = 0.0
    failed: float = 0.0
    backpressured: float = 0.0
    response: dict[float, float] = field(default_factory=dict)
    availability: dict[float, float] = field(default_factory=dict)
    response_tail: LatencyTail = field(default_factory=LatencyTail)
    availability_tail: LatencyTail = field(default_factory=LatencyTail)
    # share of the requests, resp. instances, that finished within the latency target (None: not measurable)
    response_within: float | None = None
    availability_within: float | None = None
    pending_avg: float | None = None
    in_flight_avg: float | None = None
    jobs_handled: float = 0.0
    jobs_activated: float = 0.0
    export_backlog: float | None = None
    export_backlog_start: float | None = None
    export_backlog_max: float | None = None
    export_rate: float | None = None
    # partition -> {"backlog": records not yet exported, "rate": exported per second (slowest exporter)}
    export_partitions: dict[str, dict[str, float]] = field(default_factory=dict)

    @property
    def offered(self) -> float:
        return self.submitted + self.skipped or self.success + self.failed

    @property
    def service_ratio(self) -> float | None:
        return self.success / self.offered if self.offered > 0 else None

    @property
    def rejected_ratio(self) -> float | None:
        answered = self.success + self.failed
        return self.failed / answered if answered > 0 else None

    @property
    def skipped_ratio(self) -> float | None:
        scheduled = self.submitted + self.skipped
        return self.skipped / scheduled if scheduled > 0 else None

    @property
    def export_growth(self) -> float | None:
        if self.export_backlog is None or self.export_backlog_start is None:
            return None
        return self.export_backlog - self.export_backlog_start

    def partition_lag_seconds(self, partition: str) -> float | None:
        values = self.export_partitions.get(partition, {})
        return lag_seconds(values.get("backlog"), values.get("rate"))

    @property
    def export_lag_seconds(self) -> float | None:
        """Time the slowest partition needs to clear its queue at the rate it exports at.

        Use tenant totals only if there are no partition metrics. If a known partition is
        missing its queue or rate, the worst lag cannot be measured unless a stall is confirmed."""
        if not self.export_partitions:
            return lag_seconds(self.export_backlog, self.export_rate)

        worst = 0.0
        incomplete = False
        for partition in self.export_partitions:
            lag = self.partition_lag_seconds(partition)
            if lag is None:
                incomplete = True
            elif lag == math.inf:
                return lag
            else:
                worst = max(worst, lag)
        return None if incomplete else worst


def lag_seconds(backlog: float | None, rate: float | None) -> float | None:
    """Seconds to clear a queue. Infinite when records wait and nothing is exported (a stall), None when
    the queue or the rate was not measured."""
    if backlog is None or rate is None:
        return None
    if backlog <= 0:
        return 0.0
    return backlog / rate if rate > 0 else math.inf


def check_namespace(namespace: str) -> str:
    if not NAMESPACE_RE.match(namespace):
        raise InputError(f"'{namespace}' is not a valid namespace name")
    return namespace


def tenant_expr(inner: str, kind: str) -> str:
    """Add a `tenant` label to the series of `kind` pods: pt<N> from the pod name, else default."""
    return (
        f'label_replace(label_replace({inner}, "tenant", "$1", "pod", "{kind}-(pt[0-9]+)-.*"), '
        f'"tenant", "default", "tenant", "")'
    )


def sample_value(result: dict) -> float | None:
    try:
        value = float(result["value"][1])
    except (KeyError, IndexError, TypeError, ValueError):
        return None
    return None if math.isnan(value) or math.isinf(value) else value


def parse_weights(raw: str, tenants: list[str]) -> dict[str, float]:
    weights: dict[str, float] = {}
    for entry in filter(None, (part.strip() for part in raw.split(","))):
        name, sep, value = entry.partition("=")
        name = name.strip()
        try:
            number = float(value)
        except ValueError:
            number = 0.0
        if not sep or name not in tenants or number <= 0:
            raise InputError(f"--weights: bad entry '{entry}' (tenants: {', '.join(sorted(tenants))})")
        weights[name] = number
    return weights


def collect_client(
    query: QueryFn, namespace: str, window_s: int, at: float | None, targets: LatencyTargets = LatencyTargets()
) -> dict[str, Tenant]:
    """Per tenant load, outcome, latency and storage availability, as the load testers saw them."""
    sel = f'namespace="{check_namespace(namespace)}"'
    w = f"{window_s}s"
    tenants: dict[str, Tenant] = {}

    def tenant(result: dict) -> Tenant:
        name = result["metric"].get("tenant") or "default"
        return tenants.setdefault(name, Tenant(name))

    def by_tenant(inner: str, kind: str, by: str, func: str = "sum") -> list[dict]:
        return query(f"{func} by ({by}) ({tenant_expr(inner, kind)})", at)

    starter = f'{{{sel}, pod=~"starter-.*"}}'
    worker = f'{{{sel}, pod=~"worker-.*"}}'

    for r in by_tenant(
        f"rate(starter_process_instances_submissions_total{starter}[{w}])", "starter", "tenant, outcome"
    ):
        if (v := sample_value(r)) is not None:
            if r["metric"].get("outcome") == "skipped":
                tenant(r).skipped += v
            else:
                tenant(r).submitted += v

    for r in by_tenant(
        f"rate(starter_process_instances_started_total{starter}[{w}])", "starter", "tenant, outcome, error"
    ):
        if (v := sample_value(r)) is None:
            continue
        t = tenant(r)
        if r["metric"].get("outcome") == "success":
            t.success += v
        else:
            t.failed += v
            if any(k in r["metric"].get("error", "").lower() for k in BACKPRESSURE_ERRORS):
                t.backpressured += v

    for metric, target, slo in (
        ("starter_response_latency_seconds", "response", targets.response),
        ("starter_data_availability_latency_seconds", "availability", targets.availability),
    ):
        if slo is None:
            continue
        inner = f"increase({metric}_bucket{starter}[{w}])"
        histogram = f"sum by (tenant, le) ({tenant_expr(inner, 'starter')})"
        buckets: dict[str, dict[float, float]] = {}
        for r in query(histogram, at):
            if (v := sample_value(r)) is not None:
                bounds = buckets.setdefault(tenant(r).name, {})
                bound = float(r["metric"]["le"])
                bounds[bound] = bounds.get(bound, 0.0) + v
        for name, bounds in buckets.items():
            t = tenants[name]
            tail = getattr(t, f"{target}_tail")
            tail.sample_count = total = bounds.get(math.inf)
            if not total:
                continue
            last = max((b for b in bounds if math.isfinite(b)), default=None)
            if last is not None:
                tail.last_finite_bucket_seconds = last
                tail.overflow_share = max(0.0, 1 - bounds[last] / total)
            if slo in bounds:
                setattr(t, f"{target}_within", bounds[slo] / total)
        for q in QUANTILES:
            for r in query(f"histogram_quantile({q}, {histogram})", at):
                if (v := sample_value(r)) is not None:
                    t = tenant(r)
                    # Prometheus returns the last finite bound for a quantile in +Inf, not an estimate.
                    if getattr(t, f"{target}_tail").lower_bound(q) is None:
                        getattr(t, target)[q] = v
        for r in by_tenant(f"max_over_time({metric}_max{starter}[{w}])", "starter", "tenant", "max"):
            if (v := sample_value(r)) is not None and v > 0:
                getattr(tenant(r), f"{target}_tail").observed_max_seconds = v

    if targets.availability is not None:
        for r in by_tenant(
            f"avg_over_time(starter_data_availability_pending_process_instances{starter}[{w}])",
            "starter",
            "tenant",
        ):
            tenant(r).pending_avg = sample_value(r)
    for r in by_tenant(f"avg_over_time(starter_process_instances_in_flight{starter}[{w}])", "starter", "tenant"):
        tenant(r).in_flight_avg = sample_value(r)

    for metric, target in (
        ("camunda_client_worker_job_handled_total", "jobs_handled"),
        ("camunda_client_worker_job_activated_total", "jobs_activated"),
    ):
        for r in by_tenant(f"rate({metric}{worker}[{w}])", "worker", "tenant"):
            if (v := sample_value(r)) is not None:
                setattr(tenant(r), target, v)
    return tenants


def collect_export(query: QueryFn, namespace: str, window_s: int, at: float, tenants: dict[str, Tenant]) -> list[str]:
    """Queue of records committed but not yet exported to the secondary storage, per tenant.

    Returns notes about what could not be measured."""
    sel = f'namespace="{check_namespace(namespace)}"'
    w = f"{window_s}s"
    partition_backlog = (
        f"max by (physicalTenant, partition) (zeebe_log_appender_last_committed_position{{{sel}}})"
        f" - min by (physicalTenant, partition) (zeebe_exporter_last_exported_position{{{sel}}})"
    )
    backlog = f"sum by (physicalTenant) ({partition_backlog})"
    position_rate = f"delta(zeebe_exporter_last_exported_position{{{sel}}}[{w}]) / {window_s}"
    # Combine the old and new leader's contributions before picking the slowest exporter.
    partition_rate = (
        f"min by (physicalTenant, partition) (sum by (physicalTenant, partition, exporter) ({position_rate}))"
    )
    notes: list[str] = []

    def apply(results: list[dict], attribute: str) -> int:
        count = 0
        for r in results:
            name = r["metric"].get("physicalTenant")
            if name is None or (v := sample_value(r)) is None:
                continue
            setattr(tenants.setdefault(name, Tenant(name)), attribute, v)
            count += 1
        return count

    found = apply(query(backlog, at), "export_backlog")
    apply(query(backlog, at - window_s), "export_backlog_start")
    apply(query(f"max_over_time(({backlog})[{w}:1m])", at), "export_backlog_max")
    apply(query(f"sum by (physicalTenant) ({position_rate})", at), "export_rate")
    for attribute, promql in (("backlog", partition_backlog), ("rate", partition_rate)):
        for r in query(promql, at):
            name, partition = r["metric"].get("physicalTenant"), r["metric"].get("partition")
            if name is None or partition is None or (v := sample_value(r)) is None:
                continue
            tenants.setdefault(name, Tenant(name)).export_partitions.setdefault(partition, {})[attribute] = v
    for t in tenants.values():
        rates = [v["rate"] for v in t.export_partitions.values() if "rate" in v]
        if rates:  # the slowest exporter of each partition, so the exporters of a partition are not added up
            t.export_rate = sum(rates)
    if not found:
        notes.append(
            "No export queue with a `physicalTenant` label was found: the broker metrics of this build or "
            "namespace carry no tenant label (or the exporter is not running). Check "
            "`count by (physicalTenant) (zeebe_exporter_last_exported_position)`."
        )
    return notes


def collect_context(query: QueryFn, namespace: str, window_s: int, at: float) -> dict:
    """Cluster wide numbers that explain the per tenant ones: backpressure, CPU and throttling."""
    sel = f'namespace="{check_namespace(namespace)}"'
    w = f"{window_s}s"

    def first(promql: str) -> float | None:
        results = query(promql, at)
        return sample_value(results[0]) if results else None

    def per_pod(promql: str) -> dict[str, float]:
        return {r["metric"].get("pod", "?"): v for r in query(promql, at) if (v := sample_value(r)) is not None}

    brokers = f'{sel}, pod=~"camunda-[0-9]+", container!=""'
    return {
        "dropped_ratio": first(
            f"sum(rate(zeebe_dropped_request_count_total{{{sel}}}[{w}]))"
            f" / sum(rate(zeebe_received_request_count_total{{{sel}}}[{w}]))"
        ),
        "cpu_cores": per_pod(f"sum by (pod) (rate(container_cpu_usage_seconds_total{{{brokers}}}[{w}]))"),
        "throttled_ratio": per_pod(
            f"sum by (pod) (rate(container_cpu_cfs_throttled_periods_total{{{brokers}}}[{w}]))"
            f" / sum by (pod) (rate(container_cpu_cfs_periods_total{{{brokers}}}[{w}]))"
        ),
    }


def classify(tenants: dict[str, Tenant], saturating: list[str] | None) -> None:
    """Mark the noisy tenants: the given ones, else those offering far more than the median load."""
    for t in tenants.values():
        if t.offered <= 0 and not (t.response or t.response_tail.sample_count):
            t.role = "no load"  # a tenant without a load tester: only its export queue is known
    if saturating is not None:
        for name in saturating:
            if name not in tenants:
                raise InputError(f"--saturating: unknown tenant '{name}' (tenants: {', '.join(sorted(tenants))})")
            if tenants[name].role == "no load":
                raise InputError(f"--saturating: tenant '{name}' has no load to be saturating")
            tenants[name].role = "saturating"
        return
    offered = [t.offered for t in tenants.values() if t.role != "no load"]
    if len(offered) < 3:
        return
    median = statistics.median(offered)
    for t in tenants.values():
        if median > 0 and t.offered >= SATURATING_FACTOR * median:
            t.role = "saturating"


@dataclass
class Verdict:
    failing: dict[str, list[str]]
    unmeasured: dict[str, list[str]]

    def passing(self, criterion: str | None = None) -> list[str]:
        return sorted(n for n, reasons in self.failing.items() if (not reasons if criterion is None else criterion not in reasons))


def evaluate(
    tenants: dict[str, Tenant], min_service: float, max_lag_seconds: float, targets: LatencyTargets = LatencyTargets()
) -> Verdict:
    failing: dict[str, list[str]] = {}
    unmeasured: dict[str, list[str]] = {}
    for name, t in tenants.items():
        checks = []
        if t.role != "no load":
            checks.extend((("served", t.service_ratio, min_service), ("response", t.response_within, SLO_QUANTILE)))
            if targets.availability is not None:
                checks.append(("availability", t.availability_within, SLO_QUANTILE))
        failing[name] = [key for key, value, minimum in checks if value is None or value < minimum]
        missing = [key for key, value, _ in checks if value is None]
        lag = t.export_lag_seconds
        if lag is None or lag > max_lag_seconds:
            failing[name].append("export")
        if lag is None:
            missing.append("export")
        if missing:
            unmeasured[name] = missing
    return Verdict(failing, unmeasured)


def spread(values: list[float]) -> dict[str, float] | None:
    if not values:
        return None
    mean = statistics.fmean(values)
    stdev = statistics.pstdev(values)
    return {
        "n": len(values),
        "mean": mean,
        "min": min(values),
        "max": max(values),
        "stdev": stdev,
        "cv": stdev / mean if mean > 0 else 0.0,
    }


def jain(values: list[float]) -> float | None:
    """Jain's fairness index: 1 when all equal, 1/n when one gets everything."""
    if not values or sum(v * v for v in values) == 0:
        return None
    return sum(values) ** 2 / (len(values) * sum(v * v for v in values))


def variance_table(tenants: list[Tenant], targets: LatencyTargets) -> dict[str, dict[str, float] | None]:
    def values(getter: Callable[[Tenant], float | None]) -> list[float]:
        return [v for t in tenants if (v := getter(t)) is not None]

    rows = {
        "offered load (PI/s)": spread(values(lambda t: t.offered)),
        "served ratio": spread(values(lambda t: t.service_ratio)),
        "response latency p99 (s)": spread(values(lambda t: t.response.get(0.99))),
    }
    if targets.availability is not None:
        rows["data visibility p99 (s)"] = spread(values(lambda t: t.availability.get(0.99)))
        rows["instances waiting for storage (avg)"] = spread(values(lambda t: t.pending_avg))
    rows["export queue (records)"] = spread(values(lambda t: t.export_backlog))
    rows["export lag (s)"] = spread([v for v in values(lambda t: t.export_lag_seconds) if math.isfinite(v)])
    return rows


def interference(noisy: dict[str, Tenant], reference: dict[str, Tenant]) -> list[dict]:
    """How much worse each quiet tenant is than in the reference run (the same tenant, no noise)."""
    rows = []
    for name, t in sorted(noisy.items()):
        ref = reference.get(name)
        if ref is None or t.role != "quiet":
            continue

        def ratio(now: float | None, before: float | None) -> float | None:
            if now is None or before in (None, 0) or math.isinf(now) or math.isinf(before):
                return None
            return now / before

        rows.append(
            {
                "tenant": name,
                "served": ratio(t.service_ratio, ref.service_ratio),
                "response_p99": ratio(t.response.get(0.99), ref.response.get(0.99)),
                "response_p999": ratio(t.response.get(0.999), ref.response.get(0.999)),
                "response_observed_max": ratio(t.response_tail.observed_max_seconds, ref.response_tail.observed_max_seconds),
                "availability_p99": ratio(t.availability.get(0.99), ref.availability.get(0.99)),
                "availability_p999": ratio(t.availability.get(0.999), ref.availability.get(0.999)),
                "availability_observed_max": ratio(t.availability_tail.observed_max_seconds, ref.availability_tail.observed_max_seconds),
                "export_lag": ratio(t.export_lag_seconds, ref.export_lag_seconds),
                "export_stalled": t.export_lag_seconds == math.inf,
            }
        )
    return rows


def fmt(value: float | None, unit: str = "", digits: int = 1) -> str:
    if value is None:
        return "n/a"
    if math.isinf(value):
        return "stalled"
    if unit == "%":
        return f"{100 * value:.0f}%"
    if unit == "s":
        return f"{value * 1000:.0f} ms" if value < 1 else f"{value:.1f} s"
    if unit == "x":
        return f"{value:.2f}x"
    return f"{value:.{digits}f}" if abs(value) < 1000 else f"{value:,.0f}"


def latency_rows(tenants: list[Tenant], targets: LatencyTargets) -> list[str]:
    rows = [
        "| Tenant | Metric | p50 | p99 | p99.9 | Observed max | Samples (est.) | Last finite bucket | Above last bucket |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for t in tenants:
        metrics = [("Start response", t.response, t.response_tail)]
        if targets.availability is not None:
            metrics.append(("Data visibility", t.availability, t.availability_tail))
        for name, quantiles, tail in metrics:
            values = [
                f">{bound:g} s" if (bound := tail.lower_bound(q)) is not None else fmt(quantiles.get(q), "s")
                for q in (0.5, 0.99, 0.999)
            ]
            overflow = "n/a" if tail.overflow_share is None else f"{100 * tail.overflow_share:.3g}%"
            rows.append(
                f"| {t.name} | {name} | {' | '.join(values)} | {fmt(tail.observed_max_seconds, 's')} | "
                f"{fmt(tail.sample_count, digits=0)} | {fmt(tail.last_finite_bucket_seconds, 's')} | {overflow} |"
            )
    return rows


def export_throughput_section(ordered: list[Tenant]) -> list[str]:
    """Export rate of every tenant (the sum of its partitions) and the total over the tenants."""
    rated = [t for t in ordered if t.export_rate is not None]
    if not rated:
        return []
    total = sum(t.export_rate for t in rated)
    out = [
        "## Export throughput",
        "",
        "Positions exported per second, averaged over the window: the sum of the partitions of the tenant, "
        "each at the speed of its slowest exporter. Every tenant has its own partitions, and a position is not "
        "a record, so the numbers compare tenants but are not a count of records.",
        "",
        "| Tenant | Role | Export rate (/s) | Share of the total |",
        "| --- | --- | --- | --- |",
    ]
    for t in rated:
        out.append(f"| {t.name} | {t.role} | {fmt(t.export_rate)} | {fmt(t.export_rate / total if total else None, '%')} |")
    out.append(f"| **All tenants** | | {fmt(total)} | 100% |")
    stats = spread([t.export_rate for t in rated])
    if stats and len(rated) > 1:
        out += [
            "",
            f"Per tenant: mean {fmt(stats['mean'])}/s, min {fmt(stats['min'])}/s, max {fmt(stats['max'])}/s, CV {stats['cv']:.2f}.",
        ]
    out.append("")
    return out


def render(
    namespace: str,
    window: str,
    tenants: dict[str, Tenant],
    verdict: Verdict,
    context: dict,
    notes: list[str],
    args: argparse.Namespace,
    targets: LatencyTargets,
    reference: list[Tenant],
    comparison: list[dict],
) -> str:
    ordered = sorted(tenants.values(), key=lambda t: (t.role != "saturating", t.name != "default", int(t.name[2:]) if t.name.startswith("pt") and t.name[2:].isdigit() else 0))
    quiet = [t for t in ordered if t.role == "quiet"]
    n = len(ordered)
    total_offered = sum(t.offered for t in ordered)
    total_served = sum(t.success for t in ordered)
    total_weight = sum(t.weight for t in ordered if t.role != "no load")
    out = [f"# Noisy neighbour report: `{namespace}`", "", f"Window: {window}.", ""]

    out += ["## Do the tenants get the service their own load asks for?", ""]
    labels = {
        "served": f"served at least {args.min_service:.0%} of their load",
        "response": f"response latency p99 within {targets.response:g} s",
    }
    if targets.availability is not None:
        labels["availability"] = f"data in the secondary storage within {targets.availability:g} s (p99)"
    else:
        out.append("- Data visibility: not applicable (explicitly disabled).")
    labels["export"] = f"export queue clears within {args.lag_seconds:g} s"
    for key, text in labels.items():
        # evaluate() does not check served/response/availability for tenants without load
        scope = set(tenants) if key == "export" else {name for name, t in tenants.items() if t.role != "no load"}
        ok = scope.intersection(verdict.passing(key))
        missing = {name for name in scope if key in verdict.unmeasured.get(name, ())}
        failed = scope - ok - missing
        line = f"- **{len(ok)} of {len(scope)}** tenants {text}."
        if failed:
            line += f" Missed: {', '.join(sorted(failed))}."
        if missing:
            line += f" Not measured (not a pass): {', '.join(sorted(missing))}."
        out.append(line)
    everything = verdict.passing()
    out += [f"- **{len(everything)} of {n}** tenants meet every target that applies to them.", ""]
    failing_quiet = [t.name for t in quiet if verdict.failing[t.name]]
    if failing_quiet:
        out += ["Quiet tenants that missed a target or could not be measured:", ""]
        for name in failing_quiet:
            missing = verdict.unmeasured.get(name, ())
            reasons = [f"{key} (unmeasured)" if key in missing else key for key in verdict.failing[name]]
            out.append(f"- `{name}`: {', '.join(reasons)}")
        out.append("")

    out += [
        "## Per tenant",
        "",
        "| Tenant | Role | Offered (PI/s) | Served (PI/s) | Served | Rejected | Skipped | Waiting for storage | Export queue | Export lag | Jobs handled (/s) |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for t in ordered:
        growth = t.export_growth
        queue = fmt(t.export_backlog) + (f" ({'+' if growth >= 0 else ''}{fmt(growth)})" if growth is not None else "")
        out.append(
            f"| {t.name} | {t.role} | {fmt(t.offered)} | {fmt(t.success)} | {fmt(t.service_ratio, '%')} | "
            f"{fmt(t.rejected_ratio, '%')} | {fmt(t.skipped_ratio, '%')} | "
            f"{fmt(t.pending_avg, digits=0)} | {queue} | {fmt(t.export_lag_seconds, 's')} | {fmt(t.jobs_handled)} |"
        )
    out += ["", "Served is the share of the offered load answered with success. Rejected is the share of answered requests that failed (backpressure is `resource exhausted` or HTTP 503/429). Skipped is load the starter could not even send. The export queue is records committed but not yet exported, with its change over the window in brackets.", ""]

    out += [
        "## Latency tails",
        "",
        "Percentiles above the last finite histogram bucket are lower bounds (`>…`), not estimates. "
        "Sample counts are extrapolated from counter increases. The observed max is the largest scraped rolling max, "
        "not necessarily the exact maximum inside the report window. Response latency includes failed requests.",
        "",
        *latency_rows(ordered, targets),
        "",
    ]

    out += export_throughput_section(ordered)

    partitioned = [t for t in ordered if t.role == "saturating" and t.export_partitions]
    if partitioned:
        out += ["## Export per partition", ""]
        for t in partitioned:
            out += [
                f"`{t.name}`: the export lag of a tenant is its slowest partition.",
                "",
                "| Partition | Export queue | Export rate (/s) | Export lag |",
                "| --- | --- | --- | --- |",
            ]
            for partition in sorted(t.export_partitions, key=lambda p: int(p) if p.isdigit() else 0):
                values = t.export_partitions[partition]
                out.append(
                    f"| {partition} | {fmt(values.get('backlog'))} | {fmt(values.get('rate'))} | "
                    f"{fmt(t.partition_lag_seconds(partition), 's')} |"
                )
            out.append("")

    out += ["## How the load is shared", "", "| Tenant | Offered share | Served share | Fair share (weight) |", "| --- | --- | --- | --- |"]
    for t in ordered:
        out.append(
            f"| {t.name} | {fmt(t.offered / total_offered if total_offered else None, '%')} | "
            f"{fmt(t.success / total_served if total_served else None, '%')} | {fmt(t.weight / total_weight if t.role != 'no load' else None, '%')} |"
        )
    saturating = [t for t in ordered if t.role == "saturating"]
    if saturating and total_served:
        taken = sum(t.success for t in saturating) / total_served
        out += ["", f"The saturating tenants take {taken:.0%} of the served load and offer {sum(t.offered for t in saturating) / total_offered:.0%} of it." if total_offered else ""]
    out.append("")

    out += ["## Variance between the quiet tenants", ""]
    jain_served = jain([t.service_ratio for t in quiet if t.service_ratio is not None])
    if len(quiet) < 2:
        out += ["Fewer than two quiet tenants, so there is nothing to compare.", ""]
    else:
        out += [
            f"Quiet tenants: {len(quiet)}. Jain's fairness index of their served ratio: {fmt(jain_served, digits=3)} (1 is perfectly even).",
            "",
            "| Metric | Tenants measured | Mean | Min | Max | Std dev | CV |",
            "| --- | --- | --- | --- | --- | --- | --- |"
        ]
        for name, s in variance_table(quiet, targets).items():
            if s is None:
                out.append(f"| {name} | 0 | n/a | | | | |")
                continue
            unit = "%" if name == "served ratio" else "s" if "(s)" in name else ""
            out.append(
                f"| {name} | {s['n']} | {fmt(s['mean'], unit)} | {fmt(s['min'], unit)} | {fmt(s['max'], unit)} | "
                f"{fmt(s['stdev'], unit)} | {s['cv']:.2f} |"
            )
        stalled = [t.name for t in quiet if t.export_lag_seconds == math.inf]
        if stalled:
            out += ["", f"Export stalled (a queue and no export) and left out of the export lag row: {', '.join(f'`{n}`' for n in stalled)}."]
        out += [
            "",
            "Missing or clipped percentile values are excluded. CV is the standard deviation divided by the mean.",
            "",
        ]

    if comparison:
        metrics = [("response", "Response")]
        if targets.availability is not None:
            metrics.append(("availability", "Data visibility"))
        columns = [f"{label} {stat}" for _, label in metrics for stat in ("p99", "p99.9", "observed max")]
        out += [
            f"## Against the reference run `{args.reference}`",
            "",
            "Ratios for the same quiet tenants (noisy / reference). Served below 1 or latency and lag above 1 show "
            "degradation. No ratio is reported for a clipped percentile.",
            "",
            "| Tenant | Served | " + " | ".join(columns) + " | Export lag |",
            "| " + " | ".join(["---"] * (len(columns) + 3)) + " |",
        ]
        for row in comparison:
            ratios = [fmt(row[f"{key}_{stat}"], "x") for key, _ in metrics for stat in ("p99", "p999", "observed_max")]
            lag = "stalled" if row["export_stalled"] else fmt(row["export_lag"], "x")
            out.append(f"| {row['tenant']} | {fmt(row['served'], 'x')} | {' | '.join(ratios)} | {lag} |")
        out += ["", "### Reference latency tails", "", *latency_rows(reference, targets), ""]

    out += ["## Cluster context", ""]
    out.append(f"- Requests dropped by backpressure: {fmt(context.get('dropped_ratio'), '%')}")
    cpu, throttled = context.get("cpu_cores", {}), context.get("throttled_ratio", {})
    for pod in sorted(set(cpu) | set(throttled)):
        out.append(f"- `{pod}`: {fmt(cpu.get(pod), digits=2)} CPU cores, throttled {fmt(throttled.get(pod), '%')} of the time")
    if notes:
        out += ["", "## Notes", ""] + [f"- {note}" for note in notes]
    return "\n".join(out) + "\n"


def parse_time(raw: str | None) -> float:
    if raw is None:
        return time.time()
    try:
        return float(raw)
    except ValueError:
        return datetime.fromisoformat(raw.replace("Z", "+00:00")).timestamp()


def http_query(url: str, user: str | None, password: str | None) -> QueryFn:
    def query(promql: str, at: float | None) -> list[dict]:
        params = {"query": promql}
        if at is not None:
            params["time"] = f"{at:.3f}"
        request = urllib.request.Request(f"{url.rstrip('/')}/api/v1/query?{urllib.parse.urlencode(params)}")
        if user:
            token = base64.b64encode(f"{user}:{password or ''}".encode()).decode()
            request.add_header("Authorization", f"Basic {token}")
        with urllib.request.urlopen(request, timeout=60) as response:  # noqa: S310 (URL given by the user)
            body = json.load(response)
        if body.get("status") != "success":
            raise RuntimeError(f"Prometheus error for {promql[:80]}: {body}")
        return body["data"]["result"]

    return query


def build_report(query: QueryFn, args: argparse.Namespace) -> tuple[str, dict]:
    end = parse_time(args.end)
    window_s = args.duration
    window = f"{datetime.fromtimestamp(end - window_s):%Y-%m-%d %H:%M} to {datetime.fromtimestamp(end):%H:%M} ({window_s // 60} min)"
    if args.skip_storage_visibility and args.storage_slo_seconds is not None:
        raise InputError("--storage-slo-seconds cannot be used with --skip-storage-visibility")
    targets = LatencyTargets(
        args.response_slo_seconds or args.slo_seconds,
        None if args.skip_storage_visibility else args.storage_slo_seconds or args.slo_seconds,
    )
    tenants = collect_client(query, args.namespace, window_s, end, targets)
    if not tenants:
        raise InputError(f"No load tester metrics found for namespace '{args.namespace}' in this window")
    notes = collect_export(query, args.namespace, window_s, end, tenants)
    weights = parse_weights(args.weights, list(tenants))
    for name, weight in weights.items():
        tenants[name].weight = weight
    classify(tenants, [s.strip() for s in args.saturating.split(",") if s.strip()] if args.saturating else None)
    verdict = evaluate(tenants, args.min_service, args.lag_seconds, targets)
    context = collect_context(query, args.namespace, window_s, end)
    for t in tenants.values():
        missing = verdict.unmeasured.get(t.name, ())
        for key, what, slo, tail in (
            ("response", "response latency", targets.response, t.response_tail),
            ("availability", "data visibility", targets.availability, t.availability_tail),
        ):
            if slo is not None and key in missing:
                reason = "no histogram observations" if not tail.sample_count else "no histogram bucket ends at this bound"
                notes.append(f"{what.capitalize()} for `{t.name}` was not measured against {slo:g} s ({reason}).")
        if t.export_lag_seconds is None:
            notes.append(f"Missing export queue or rate data for `{t.name}`: the export target cannot be measured.")
        if t.jobs_handled == 0 and t.jobs_activated == 0:
            notes.append(f"No worker job metrics for `{t.name}` (the client metrics may not be scraped).")
    comparison: list[dict] = []
    matched_reference: list[Tenant] = []
    if args.reference:
        ref_end = parse_time(args.reference_end) if args.reference_end else end
        reference = collect_client(query, args.reference, window_s, ref_end, targets)
        collect_export(query, args.reference, window_s, ref_end, reference)
        comparison = interference(tenants, reference)
        matched_reference = [reference[row["tenant"]] for row in comparison]
    markdown = render(args.namespace, window, tenants, verdict, context, sorted(set(notes)), args, targets, matched_reference, comparison)
    data = {
        "namespace": args.namespace,
        "window_seconds": window_s,
        "latency_targets_seconds": asdict(targets),
        "tenants": {n: {**asdict(t), "offered": t.offered, "service_ratio": t.service_ratio} for n, t in tenants.items()},
        "failing": verdict.failing,
        "unmeasured": verdict.unmeasured,
        "context": context,
        "comparison": comparison,
        "reference_tenants": {t.name: asdict(t) for t in matched_reference},
    }
    return markdown, data


def positive_seconds(raw: str) -> float:
    value = float(raw)
    if not math.isfinite(value) or value <= 0:
        raise argparse.ArgumentTypeError("expected a finite number of seconds greater than zero")
    return value


def parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("namespace")
    p.add_argument("--duration", type=int, default=900, help="window length in seconds (default 900)")
    p.add_argument("--end", help="end of the window, RFC3339 or epoch seconds (default now)")
    p.add_argument("--reference", help="namespace of the run without a noisy tenant, to compare against")
    p.add_argument("--reference-end", help="end of the reference window (default: same as --end)")
    p.add_argument("--saturating", help="comma separated noisy tenants (default: detected by their load)")
    p.add_argument("--weights", default="", help="relative shares, e.g. pt2=3,default=2")
    p.add_argument("--min-service", type=float, default=0.95, help="served share that counts as served")
    p.add_argument(
        "--slo-seconds",
        type=positive_seconds,
        default=DEFAULT_SLO_SECONDS,
        help="fallback p99 limit for both latency metrics (default 5 s)",
    )
    p.add_argument("--response-slo-seconds", type=positive_seconds, help="start-response p99 limit; must match a bucket bound")
    p.add_argument("--storage-slo-seconds", type=positive_seconds, help="data visibility p99 limit; must match a bucket bound")
    p.add_argument("--skip-storage-visibility", action="store_true", help="mark data visibility as not applicable in both runs")
    p.add_argument("--lag-seconds", type=float, default=5.0, help="export queue limit, in seconds to clear")
    p.add_argument("--prometheus-url", default=os.environ.get("LOADTESTCTL_PROMETHEUS_URL", "http://localhost:9090"))
    p.add_argument("--output", help="write the Markdown report to this file")
    p.add_argument("--json", dest="json_path", help="also write the numbers as JSON to this file")
    return p


def main(argv: list[str] | None = None) -> int:
    args = parser().parse_args(argv)
    query = http_query(args.prometheus_url, os.environ.get("LOADTESTCTL_PROMETHEUS_USER"), os.environ.get("LOADTESTCTL_PROMETHEUS_PASSWORD"))
    try:
        markdown, data = build_report(query, args)
    except (InputError, RuntimeError, OSError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 1
    if args.output:
        with open(args.output, "w", encoding="utf-8") as file:
            file.write(markdown)
    else:
        sys.stdout.write(markdown)
    if args.json_path:
        with open(args.json_path, "w", encoding="utf-8") as file:
            json.dump(data, file, indent=2, default=str)
    return 0


if __name__ == "__main__":
    sys.exit(main())
