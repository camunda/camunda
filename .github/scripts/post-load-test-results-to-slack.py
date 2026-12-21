#!/usr/bin/env python3
"""Build and post a load-test results table (daily or stable-branch stress tests) to Slack.

Renders a side-by-side metrics table (a Slack `table` block), one column per variant, from the
end-of-soak metric snapshots and posts it to the reliability-testing Slack channel via an incoming
webhook. Invoked by the `notify-results` job of
`.github/workflows/load-test-publish-results.yml`, which `camunda-daily-load-tests.yml` and
`camunda-stable-stress-tests.yml` call.

Metric names, descriptions, and display formats are sourced from `queries.yaml`, which holds the
display metadata of the metrics that `loadtestctl report` collects with
`report-queries-comparison.yaml`. Adding a metric needs an entry in both files. Metrics tied to secondary storage (e.g. importer/exporter lag) naturally render as n/a
for a no-secondary-storage variant.

The table has one column per entry in the variants manifest (VARIANTS_JSON_FILE, or VARIANTS_JSON
as a fallback). Adding a variant (a new matrix entry in camunda-daily-load-tests.yml or
camunda-stable-stress-tests.yml) needs no change here.

Required environment variables:
  BENCHMARK           Benchmark name, e.g. medic-daily-YYYY-MM-DD-<sha>-test.
  SLACK_WEBHOOK_URL   Incoming-webhook URL to post to.
  REPO                GitHub repo slug, e.g. camunda/camunda.
  RUN_ID              GitHub Actions run id (used to link the workflow run).
  WARMUP_SECONDS      Warmup before the metrics window, as the stress test applies it.
  METRICS_WINDOW_SECONDS  Length of the metrics window.

Optional:
  SLACK_TITLE         Message title, default "Daily Load Test Results".
  VARIANTS_JSON_FILE  Path to the variants manifest JSON file (see aggregate-metrics in
                      load-test-publish-results.yml). Falls back to the VARIANTS_JSON env var
                      (a literal JSON string) if unset, for manual/local invocation. Empty or
                      missing data exits cleanly without posting to Slack.
  QUERIES_YAML        Path to queries.yaml. Default:
                      load-tests/loadtestctl/src/loadtestctl/report/report-queries-comparison-display.yaml
  FLAMEGRAPH_LINKS    Pre-rendered Slack mrkdwn links to this run's flamegraph
                      artifacts, one bullet per line (e.g.
                      "• <url|name>\n• <url|name>"), built by the
                      `List flamegraph artifacts` step in the calling job via
                      actions/github-script + listWorkflowRunArtifacts. Empty
                      or unset omits the flamegraphs line.
"""
import json
import os
import socket
import sys
import time
import urllib.error
import urllib.request

import yaml

variants_json_file = os.environ.get('VARIANTS_JSON_FILE')
if variants_json_file and os.path.exists(variants_json_file):
    with open(variants_json_file) as f:
        variants_raw = f.read().strip() or '[]'
else:
    variants_raw = (os.environ.get('VARIANTS_JSON') or '').strip() or '[]'
variants = json.loads(variants_raw)

if not variants:
    print('No variant metrics available — skipping Slack post.')
    sys.exit(0)
bench    = os.environ['BENCHMARK']
repo     = os.environ['REPO']
run_id   = os.environ['RUN_ID']
warmup_s = int(os.environ['WARMUP_SECONDS'])
window_s = int(os.environ['METRICS_WINDOW_SECONDS'])
webhook  = os.environ['SLACK_WEBHOOK_URL']
flamegraph_links = os.environ.get('FLAMEGRAPH_LINKS', '').strip()
title    = os.environ.get('SLACK_TITLE', 'Daily Load Test Results')

queries_yaml = os.environ.get('QUERIES_YAML', 'load-tests/loadtestctl/src/loadtestctl/report/report-queries-comparison-display.yaml')

# Extract YYYY-MM-DD from medic-daily-YYYY-MM-DD-<sha>-test
parts = bench.split('-')
date  = '-'.join(parts[2:5]) if len(parts) >= 5 else bench

# Derive table rows from queries.yaml — single source of truth for
# metric names, descriptions, and display formats.
with open(queries_yaml) as f:
    queries = yaml.safe_load(f)['queries']


def fmt(v, q):
    if v is None:
        return 'n/a'
    try:
        n = float(v)
    except (TypeError, ValueError):
        return 'n/a'
    fmt_type = q.get('format', 'float')
    dec  = q.get('decimals', 2)
    unit = q.get('unit') or ''
    if fmt_type == 'integer':
        return f'{round(n):,}'
    elif fmt_type == 'percent':
        return f'{n:.{dec}f}{unit or "%"}'
    else:
        return f'{n:.{dec}f}{(" " + unit) if unit else ""}'


# Native Slack table block: renders as a real table instead of padded monospace text.
# Slack rejects empty cells, and fmt() never returns an empty string.
labels = [v['label'] for v in variants]
table_rows = [[{'type': 'raw_text', 'text': 'Metric'}] + [{'type': 'raw_text', 'text': label} for label in labels]]
table_rows += [
    [{'type': 'raw_text', 'text': q['description']}]
    + [{'type': 'raw_text', 'text': fmt(v['results'].get(q['name']), q)} for v in variants]
    for q in queries
]
table_block = {
    'type': 'table',
    'column_settings': [{'is_wrapped': True}] + [{'align': 'right'}] * len(variants),
    'rows': table_rows,
}

# All variants' Grafana links share one time range, anchored to the first (primary) variant's
# soak end — mirrors prior behavior, which always anchored the range on gRPC's soak end.
soak_end = int(variants[0]['soakEndEpoch']) if variants else int(time.time())
from_ms  = (soak_end - warmup_s - window_s) * 1000
to_ms    = soak_end * 1000
run_url  = f'https://github.com/{repo}/actions/runs/{run_id}'

dash_links = ' · '.join(
    f"<https://dashboard.benchmark.camunda.cloud/d/zeebe-dashboard/zeebe?var-namespace={v['namespace']}&from={from_ms}&to={to_ms}|Grafana {v['label']}>"
    for v in variants
)

blocks = [
    {
        'type': 'section',
        'text': {
            'type': 'mrkdwn',
            'text': f':bar_chart: *{title} — {date}*\nMetrics: {window_s // 60} min after {warmup_s // 60} min warmup · <{run_url}|Workflow run>',
        },
    },
]

# Slack rejects a section block with empty text — dash_links is empty only when variants is
# empty, and the early exit above already handles that case (see the empty/missing-data check
# near the top of this file). Kept as a defensive check in case that invariant ever changes.
if dash_links:
    blocks.append({
        'type': 'section',
        'text': {
            'type': 'mrkdwn',
            'text': dash_links,
        },
    })

blocks.append(table_block)

# Slack rejects a section whose text exceeds 3000 characters, so the links are split into several
# sections, one link per line, each safely below that limit.
MAX_SECTION_CHARS = 2800
if flamegraph_links:
    chunks, current = [], ':fire: *Flamegraphs:*'
    for link in flamegraph_links.splitlines():
        if len(current) + 1 + len(link) > MAX_SECTION_CHARS:
            chunks.append(current)
            current = link
        else:
            current += '\n' + link
    chunks.append(current)
    blocks.extend({'type': 'section', 'text': {'type': 'mrkdwn', 'text': c}} for c in chunks)

payload = {'blocks': blocks}

body = json.dumps(payload).encode()
req  = urllib.request.Request(
    webhook, data=body, headers={'Content-Type': 'application/json'}
)
try:
    with urllib.request.urlopen(req, timeout=30) as resp:
        print(f'Slack response: {resp.status}')
except urllib.error.HTTPError as e:
    print(f'Slack HTTP error: {e.code} {e.read().decode()}')
    raise
except (urllib.error.URLError, socket.timeout) as e:
    print(f'Slack connection error: {e}')
    raise
