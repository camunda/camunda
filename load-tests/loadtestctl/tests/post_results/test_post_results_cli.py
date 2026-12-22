import json
import threading
from collections.abc import Iterator
from dataclasses import dataclass
from dataclasses import field
from http.server import BaseHTTPRequestHandler
from http.server import ThreadingHTTPServer
from pathlib import Path
from typing import Any

import pytest
from click.testing import CliRunner
from click.testing import Result

from loadtestctl.cli import cli

VARIANTS = [
    {
        "label": "gRPC",
        "namespace": "ns-grpc",
        "soakEndEpoch": 1800000000,
        "results": {"process-instances-started": 1000},
    }
]
REQUIRED_ARGS = [
    "--benchmark",
    "medic-daily-2026-12-21-abc1234-test",
    "--repo",
    "camunda/camunda",
    "--run-id",
    "42",
    "--warmup-seconds",
    "900",
    "--metrics-window-seconds",
    "1800",
]


@dataclass
class FakeSlack:
    url: str
    status: int = 200
    response_body: str = "ok"
    requests: list[tuple[str, dict[str, Any]]] = field(default_factory=list)


@pytest.fixture
def slack() -> Iterator[FakeSlack]:
    """A real HTTP server standing in for the Slack webhook, so the request goes through urllib."""
    server = ThreadingHTTPServer(("127.0.0.1", 0), BaseHTTPRequestHandler)
    fake = FakeSlack(url=f"http://127.0.0.1:{server.server_address[1]}/services/hook")

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            body = self.rfile.read(int(self.headers["Content-Length"]))
            fake.requests.append((self.headers["Content-Type"], json.loads(body)))
            self.send_response(fake.status)
            self.end_headers()
            self.wfile.write(fake.response_body.encode())

        def log_message(self, format: str, *args: Any) -> None:
            pass

    server.RequestHandlerClass = Handler
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield fake
    finally:
        server.shutdown()
        server.server_close()


def invoke(args: list[str], env: dict[str, str] | None = None) -> Result:
    return CliRunner().invoke(cli, ["post-results", *args], env=env, prog_name="loadtestctl")


def write_variants(tmp_path: Path, variants: Any) -> Path:
    variants_file = tmp_path / "variants.json"
    variants_file.write_text(json.dumps(variants), encoding="utf-8")
    return variants_file


def test_should_post_the_table_to_the_webhook(tmp_path: Path, slack: FakeSlack) -> None:
    # given
    variants_file = write_variants(tmp_path, VARIANTS)

    # when
    result = invoke(
        [
            "--variants-file",
            str(variants_file),
            "--title",
            "Stress",
            "--flamegraph-links",
            "\u2022 <u|f>",
            *REQUIRED_ARGS,
        ],
        env={"LOADTESTCTL_POST_RESULTS_SLACK_WEBHOOK_URL": slack.url},
    )

    # then
    assert result.exit_code == 0, result.output
    assert result.stdout == "Slack response: 200\n"
    [(content_type, payload)] = slack.requests
    assert content_type == "application/json"
    assert [block["type"] for block in payload["blocks"]] == ["section", "section", "table", "section"]
    assert payload["blocks"][0]["text"]["text"].startswith(":bar_chart: *Stress \u2014 2026-12-21*")


def test_should_fail_when_slack_rejects_the_post(tmp_path: Path, slack: FakeSlack) -> None:
    # given
    slack.status = 400
    slack.response_body = "invalid_blocks"

    # when
    result = invoke(
        ["--variants-file", str(write_variants(tmp_path, VARIANTS)), "--slack-webhook-url", slack.url, *REQUIRED_ARGS]
    )

    # then
    assert result.exit_code == 1
    assert result.stdout == ""
    assert "Slack HTTP error: 400 invalid_blocks" in result.stderr


def test_should_fail_when_slack_is_unreachable(tmp_path: Path, slack: FakeSlack) -> None:
    # given
    unreachable = "http://127.0.0.1:1/services/hook"

    # when
    result = invoke(
        ["--variants-file", str(write_variants(tmp_path, VARIANTS)), "--slack-webhook-url", unreachable, *REQUIRED_ARGS]
    )

    # then
    assert result.exit_code == 1
    assert "Slack connection error" in result.stderr
    assert slack.requests == []


@pytest.mark.parametrize("variants_content", ["[]", "", "\n"])
def test_should_skip_the_post_without_variants(tmp_path: Path, slack: FakeSlack, variants_content: str) -> None:
    # given
    variants_file = tmp_path / "variants.json"
    variants_file.write_text(variants_content, encoding="utf-8")

    # when
    result = invoke(["--variants-file", str(variants_file), "--slack-webhook-url", slack.url, *REQUIRED_ARGS])

    # then
    assert result.exit_code == 0
    assert "No variant metrics available" in result.stderr
    assert slack.requests == []


def test_should_fall_back_to_variants_json_when_the_file_is_missing(tmp_path: Path, slack: FakeSlack) -> None:
    # when
    result = invoke(
        [
            "--variants-file",
            str(tmp_path / "missing.json"),
            "--variants-json",
            json.dumps(VARIANTS),
            "--slack-webhook-url",
            slack.url,
            *REQUIRED_ARGS,
        ]
    )

    # then
    assert result.exit_code == 0, result.output
    assert "does not exist" in result.stderr
    assert len(slack.requests) == 1


def test_should_skip_the_post_when_file_and_json_are_missing(tmp_path: Path, slack: FakeSlack) -> None:
    result = invoke(
        ["--variants-file", str(tmp_path / "missing.json"), "--slack-webhook-url", slack.url, *REQUIRED_ARGS]
    )

    assert result.exit_code == 0
    assert slack.requests == []


def test_should_print_the_payload_on_dry_run() -> None:
    # when
    result = invoke(["--dry-run", "--variants-json", json.dumps(VARIANTS), *REQUIRED_ARGS])

    # then
    assert result.exit_code == 0, result.output
    assert json.loads(result.stdout)["blocks"][2]["type"] == "table"


def test_should_require_a_webhook_unless_dry_run() -> None:
    result = invoke(["--variants-json", json.dumps(VARIANTS), *REQUIRED_ARGS])

    assert result.exit_code == 1
    assert "--slack-webhook-url is required" in result.stderr


def test_should_fail_on_an_invalid_manifest(slack: FakeSlack) -> None:
    result = invoke(["--variants-json", '[{"label": "gRPC"}]', "--slack-webhook-url", slack.url, *REQUIRED_ARGS])

    assert result.exit_code == 1
    assert "Variants manifest is invalid" in result.stderr
    assert slack.requests == []


def test_should_read_options_from_the_environment() -> None:
    # when
    result = invoke(
        ["--dry-run"],
        env={
            "LOADTESTCTL_POST_RESULTS_VARIANTS_JSON": json.dumps(VARIANTS),
            "LOADTESTCTL_POST_RESULTS_BENCHMARK": "medic-daily-2026-12-21-abc1234-test",
            "LOADTESTCTL_POST_RESULTS_REPO": "camunda/camunda",
            "LOADTESTCTL_POST_RESULTS_RUN_ID": "7",
            "LOADTESTCTL_POST_RESULTS_WARMUP_SECONDS": "60",
            "LOADTESTCTL_POST_RESULTS_METRICS_WINDOW_SECONDS": "120",
            "LOADTESTCTL_POST_RESULTS_TITLE": "From env",
        },
    )

    # then
    assert result.exit_code == 0, result.output
    header = json.loads(result.stdout)["blocks"][0]["text"]["text"]
    assert header.startswith(":bar_chart: *From env \u2014 2026-12-21*\nMetrics: 2 min after 1 min warmup")
    assert "actions/runs/7|" in header


def test_should_require_the_run_options() -> None:
    result = invoke(["--dry-run", "--variants-json", json.dumps(VARIANTS)])

    assert result.exit_code == 2
    assert "--benchmark" in result.stderr
