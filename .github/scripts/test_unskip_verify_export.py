"""The unskip verify export leaves out the verify-env scripts staged from main.

stable/8.10 tracks its own copies of them, so main's would otherwise show as a
change, and publish refuses any patch that touches them.
"""

import re
import subprocess
from pathlib import Path

WORKFLOW = (Path(__file__).resolve().parents[1] / "workflows"
            / "c8-orchestration-cluster-unskip-verify-agent.yml")
SUITE = "qa/suite"


def export_pathspec():
    text = WORKFLOW.read_text()
    block = re.search(r'staged=\((.*?)\)\n', text, re.S).group(1)
    specs = re.findall(r'"([^"]+)"', block)
    assert len(specs) == 2
    assert f'diff --cached --no-ext-diff --no-textconv "$START_SHA" -- . "${{staged[@]}}"' in text
    return [spec.replace("${SUITE_PATH}", SUITE) for spec in specs]


def git(repo, *args):
    return subprocess.run(["git", "-C", str(repo), *args], check=True, capture_output=True,
                          text=True).stdout


def test_main_s_staged_scripts_on_a_branch_that_tracks_them_stay_out_of_the_patch(tmp_path):
    repo = tmp_path / "repo"
    scripts = repo / SUITE / "scripts"
    scripts.mkdir(parents=True)
    git(repo, "init", "-q")
    for name in ("start-verify-env.sh", "stop-verify-env.sh"):
        (scripts / name).write_text("branch copy\n")
    (repo / SUITE / "a.spec.ts").write_text("test.skip()\n")
    git(repo, "add", "-A")
    git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "base")
    start = git(repo, "rev-parse", "HEAD").strip()

    for name in ("start-verify-env.sh", "stop-verify-env.sh"):
        (scripts / name).write_text("main's copy\n")
    (repo / SUITE / "a.spec.ts").write_text("test()\n")

    git(repo, "add", "-A")
    patch = git(repo, "diff", "--cached", "--no-ext-diff", "--no-textconv", start, "--", ".",
                *export_pathspec())
    assert "a.spec.ts" in patch
    assert "verify-env" not in patch
