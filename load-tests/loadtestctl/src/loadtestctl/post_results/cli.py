import json
from pathlib import Path

import click

from loadtestctl.options import option
from loadtestctl.report.cli import HERE as REPORT_DIR

from .slack import DisplayDocument
from .slack import PostResultsError
from .slack import Run
from .slack import build_payload
from .slack import parse_variants
from .slack import post

DEFAULT_DISPLAY_FILE = REPORT_DIR / "report-queries-comparison-display.yaml"

POST_RESULTS_HELP = (
    "Post the results of a set of load test variants to Slack as a table, one column per variant, "
    "one row per metric of the display file."
)

POST_RESULTS_EPILOG = """\b
Input:
  The variants manifest is a JSON list with one object per variant: `label`, `namespace`,
  `soakEndEpoch` and `results` (metric name to value). The aggregate-metrics job of
  load-test-publish-results.yml writes it. An empty or missing manifest posts nothing and exits 0.

\b
Output:
  Progress and errors go to stderr, the Slack HTTP status to stdout. With --dry-run the Slack
  payload is printed to stdout instead of posted. The exit code is 1 when the post fails.

\b
Examples:
  LOADTESTCTL_POST_RESULTS_SLACK_WEBHOOK_URL="$WEBHOOK" loadtestctl post-results \\
    --variants-file variants.json --benchmark medic-daily-2026-12-21-abc1234-test \\
    --repo camunda/camunda --run-id 123 --warmup-seconds 900 --metrics-window-seconds 1800
  loadtestctl post-results --dry-run --variants-file variants.json ... | jq .
"""


def log(message: str) -> None:
    click.echo(message, err=True)


def read_variants(variants_file: Path | None, variants_json: str) -> str:
    if variants_file is not None:
        if variants_file.is_file():
            return variants_file.read_text(encoding="utf-8")
        log(f"Variants file '{variants_file}' does not exist, falling back to --variants-json.")
    return variants_json


@click.command("post-results", help=POST_RESULTS_HELP, epilog=POST_RESULTS_EPILOG)
@option(
    "--variants-file",
    type=click.Path(dir_okay=False, path_type=Path),
    default=None,
    help="Variants manifest JSON file. When unset or missing, --variants-json is used.",
)
@option("--variants-json", default="", help="Variants manifest as a literal JSON string, for local runs.")
@option("--benchmark", required=True, help="Benchmark name, e.g. medic-daily-YYYY-MM-DD-<sha>-test.")
@option("--repo", required=True, help="GitHub repository slug for the workflow run link, e.g. camunda/camunda.")
@option("--run-id", required=True, help="GitHub Actions run id for the workflow run link.")
@option(
    "--warmup-seconds",
    required=True,
    type=click.IntRange(min=0),
    help="Warmup before the metrics window, as the stress test applies it.",
)
@option(
    "--metrics-window-seconds",
    required=True,
    type=click.IntRange(min=0),
    help="Length of the metrics window.",
)
@option("--title", default="Daily Load Test Results", show_default=True, help="Message title.")
@option(
    "--flamegraph-links",
    default="",
    help="Slack mrkdwn links to flamegraph artifacts, one per line. Empty omits the flamegraphs.",
)
@option(
    "--display-file",
    type=click.Path(exists=True, dir_okay=False, path_type=Path),
    default=DEFAULT_DISPLAY_FILE,
    show_default=f"packaged {DEFAULT_DISPLAY_FILE.name}",
    help="YAML file with the rows of the table: metric names, descriptions and formats.",
)
@option(
    "--slack-webhook-url",
    default=None,
    help="Slack incoming webhook URL. Prefer the environment variable, to keep it out of the process list.",
)
@option("--dry-run", is_flag=True, help="Print the Slack payload instead of posting it.")
def post_results(
    variants_file: Path | None,
    variants_json: str,
    benchmark: str,
    repo: str,
    run_id: str,
    warmup_seconds: int,
    metrics_window_seconds: int,
    title: str,
    flamegraph_links: str,
    display_file: Path,
    slack_webhook_url: str | None,
    dry_run: bool,
) -> None:
    try:
        variants = parse_variants(read_variants(variants_file, variants_json))
        if not variants:
            log("No variant metrics available: skipping Slack post.")
            return
        if not dry_run and not slack_webhook_url:
            raise PostResultsError("--slack-webhook-url is required unless --dry-run is given.")
        payload = build_payload(
            Run(
                benchmark=benchmark,
                repo=repo,
                run_id=run_id,
                warmup_seconds=warmup_seconds,
                window_seconds=metrics_window_seconds,
                title=title,
                flamegraph_links=flamegraph_links,
            ),
            variants,
            DisplayDocument.from_file(display_file),
        )
        if dry_run or slack_webhook_url is None:
            click.echo(json.dumps(payload, indent=2))
            return
        click.echo(f"Slack response: {post(slack_webhook_url, payload)}")
    except (PostResultsError, OSError) as error:
        log(f"Error: {error}")
        raise click.exceptions.Exit(1) from error
