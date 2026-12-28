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


SCRIPTS = ("start-verify-env.sh", "stop-verify-env.sh")


def staged_names():
    """Script names the Stage step copies from main, checked against the ones it hides from git."""
    text = WORKFLOW.read_text()
    copy = re.search(r'^\s*cp ((?:"\$SUITE_PATH/scripts/[^"]+" )+)"\$SUITE_DIR/scripts/"$', text, re.M)
    copied = re.findall(r'scripts/([^"]+)"', copy.group(1))
    hidden = re.findall(r'echo "\$\{SUITE_PATH\}/scripts/([^"]+)"', text)
    assert sorted(copied) == sorted(hidden)
    return copied


def export_pathspec():
    text = WORKFLOW.read_text()
    block = re.search(r'staged=\((.*?)\)\n', text, re.S).group(1)
    specs = re.findall(r'"([^"]+)"', block)
    assert f'diff --cached --no-ext-diff --no-textconv "$START_SHA" -- . "${{staged[@]}}"' in text
    return [spec.replace("${SUITE_PATH}", SUITE) for spec in specs]


def test_every_script_staged_from_main_is_left_out_of_the_patch():
    excluded = sorted(spec.rsplit("/", 1)[1] for spec in export_pathspec())
    assert excluded == sorted(staged_names())
    assert sorted(staged_names()) == sorted(SCRIPTS)


def git(repo, *args):
    return subprocess.run(["git", "-C", str(repo), *args], check=True, capture_output=True,
                          text=True).stdout


def export(tmp_path, tracked, agent_edits):
    """The patch the Export step writes, on a branch that does or does not track the scripts."""
    repo = tmp_path / "repo"
    scripts = repo / SUITE / "scripts"
    scripts.mkdir(parents=True)
    git(repo, "init", "-q")
    if tracked:
        for name in SCRIPTS:
            (scripts / name).write_text("branch copy\n")
    (repo / SUITE / "a.spec.ts").write_text("test.skip()\n")
    git(repo, "add", "-A")
    git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "base")
    start = git(repo, "rev-parse", "HEAD").strip()

    # The Stage step: main's copies, hidden from git where the branch does not track them.
    for name in SCRIPTS:
        (scripts / name).write_text("main's copy\n")
    with open(repo / ".git" / "info" / "exclude", "a") as exclude:
        exclude.writelines(f"{SUITE}/scripts/{name}\n" for name in SCRIPTS)
    if agent_edits:
        (repo / SUITE / "a.spec.ts").write_text("test()\n")

    git(repo, "add", "-A")
    return git(repo, "diff", "--cached", "--no-ext-diff", "--no-textconv", start, "--", ".",
               *export_pathspec())


def test_main_s_staged_scripts_on_a_branch_that_tracks_them_stay_out_of_the_patch(tmp_path):
    patch = export(tmp_path, tracked=True, agent_edits=True)
    assert "a.spec.ts" in patch
    assert "verify-env" not in patch


def test_a_run_without_edits_exports_an_empty_patch_on_a_branch_that_tracks_them(tmp_path):
    assert export(tmp_path, tracked=True, agent_edits=False) == ""


def test_a_branch_that_does_not_track_the_scripts_exports_only_the_agent_s_change(tmp_path):
    patch = export(tmp_path, tracked=False, agent_edits=True)
    assert "a.spec.ts" in patch
    assert "verify-env" not in patch


def test_a_run_without_edits_exports_an_empty_patch_on_a_branch_that_does_not_track_them(tmp_path):
    assert export(tmp_path, tracked=False, agent_edits=False) == ""
