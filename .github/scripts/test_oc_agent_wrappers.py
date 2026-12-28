"""Tests for the OC agent sandbox wrappers and the PreToolUse hook.

The wrappers are installed under /usr/libexec/oc-agent and read /etc/oc-agent; each
test runs a copy whose fixed paths point into tmp_path, with sudo, npx and
oc-agent-kill replaced by stubs, so what is checked is the wrappers' own
argument and environment handling, not the sandbox user they hand off to.
"""

import json
import re
import subprocess
import sys
from pathlib import Path

import pytest

SCRIPTS = Path(__file__).resolve().parent
SECRET = "sk-test-not-a-real-key"


def stub(path, body):
    path.write_text("#!/usr/bin/env bash\n" + body, encoding="utf-8")
    path.chmod(0o755)


class Sandbox:
    """A tmp_path layout standing in for the paths the wrappers hard-code."""

    def __init__(self, tmp_path):
        self.root = tmp_path
        self.bin = tmp_path / "bin"
        self.etc = tmp_path / "etc"
        self.unskip = tmp_path / "etc-unskip"
        self.lock = tmp_path / "run"
        self.agent_run = tmp_path / "agent-run"
        self.agent_home = tmp_path / "agent-home"
        self.repo = tmp_path / "repo"
        self.suite = self.repo / "suite"
        self.log = tmp_path / "calls.log"
        for d in (self.bin, self.etc, self.unskip, self.lock, self.suite):
            d.mkdir(parents=True, exist_ok=True)
        (self.etc / "repo").write_text(str(self.repo))
        (self.etc / "suite").write_text(str(self.suite))
        (self.etc / "path").write_text(f"{self.bin}:/usr/bin:/bin")
        # sudo -n -u agent -- <cmd>: logged, then run as the current user.
        stub(self.bin / "sudo",
             f'echo "sudo $*" >> "{self.log}"\n'
             'while [ "$#" -gt 0 ] && [ "$1" != "--" ]; do shift; done\nshift\nexec "$@"\n')
        stub(self.bin / "oc-agent-kill", f'echo kill >> "{self.log}"\n')
        # npx records its arguments and environment, one call per line.
        stub(self.bin / "npx",
             f'printf "npx %s\\n" "$*" >> "{self.log}"\nenv >> "{self.root}/npx.env"\n')

    def install(self, script, name=None):
        text = (SCRIPTS / script).read_text(encoding="utf-8")
        for old, new in (("/etc/oc-agent", str(self.etc)),
                         ("/etc/unskip-run", str(self.unskip)),
                         ("/run/oc-agent", str(self.lock)),
                         ("/home/agent/run", str(self.agent_run)),
                         ("/home/agent/home", str(self.agent_home)),
                         ("/usr/libexec/oc-agent/", f"{self.bin}/")):
            text = text.replace(old, new)
        path = self.bin / (name or script.rsplit(".", 1)[0])
        path.write_text(text, encoding="utf-8")
        path.chmod(0o755)
        return path

    def run(self, script, *args, cwd=None, env=None):
        full_env = {"PATH": f"{self.bin}:/usr/bin:/bin", "HOME": str(self.root),
                    "ANTHROPIC_API_KEY": SECRET, "GITHUB_TOKEN": SECRET}
        full_env.update(env or {})
        return subprocess.run([str(script), *args], capture_output=True, text=True,
                              cwd=cwd or self.root, env=full_env, timeout=60)

    def calls(self):
        return self.log.read_text() if self.log.exists() else ""


@pytest.fixture
def box(tmp_path):
    return Sandbox(tmp_path)


# --- agent-ro ---------------------------------------------------------------

@pytest.mark.parametrize("args", [
    ["git", "log", "-1"], ["git", "diff"], ["git", "status"], ["git", "grep", "x"],
    ["git", "ls-files"], ["cat", "x.txt"], ["jq", "."], ["find", "."], ["wc", "-l", "x.txt"],
])
def test_agent_ro_runs_an_offered_command_as_the_agent_user(box, args):
    subprocess.run(["git", "init", "-q", str(box.repo)], check=True)
    (box.repo / "x.txt").write_text("{}\n")
    result = box.run(box.install("oc-agent-ro.sh"), *args)
    assert "not offered" not in result.stderr
    assert "oc-agent-exec --no-network -- env -i HOME=/home/agent" in box.calls()
    assert "kill" in box.calls()


@pytest.mark.parametrize("args", [
    ["git", "push"], ["git", "config", "core.pager", "x"], ["git", "-c", "core.pager=x", "log"],
    ["git", "checkout", "."], ["git", "fetch"], ["git"], ["bash", "-c", "id"], ["sh"],
    ["python3", "-c", "1"], ["env"], ["xargs", "id"], ["sed", "-i", "s/a/b/", "x"],
    ["awk", "1"], ["node"], ["npx", "x"], [],
])
def test_agent_ro_refuses_a_command_it_does_not_offer(box, args):
    result = box.run(box.install("oc-agent-ro.sh"), *args)
    assert result.returncode == 2
    assert "not offered" in result.stderr
    assert "sudo" not in box.calls()


def test_agent_ro_passes_no_caller_environment(box):
    subprocess.run(["git", "init", "-q", str(box.repo)], check=True)
    result = box.run(box.install("oc-agent-ro.sh"), "cat", "/proc/self/environ")
    assert result.returncode == 0
    assert SECRET not in result.stdout
    assert "HOME=/home/agent" in result.stdout


# --- agent-git --------------------------------------------------------------

def git_repo(box):
    subprocess.run(["git", "init", "-q", "-b", "main", str(box.repo)], check=True)
    for key, value in (("user.name", "Agent"), ("user.email", "agent@example.invalid")):
        subprocess.run(["git", "-C", str(box.repo), "config", key, value], check=True)
    config = box.repo / ".git" / "config"
    digest = subprocess.run(["sha256sum", str(config)], capture_output=True, text=True,
                            check=True).stdout
    (box.etc / "git-config.sha256").write_text(digest)
    hook = box.repo / ".git" / "hooks" / "pre-commit"
    stub(hook, f'touch "{box.root}/hook-ran"\n')
    return box.install("oc-agent-git.sh")


def head_subject(box):
    return subprocess.run(["git", "-C", str(box.repo), "log", "-1", "--format=%s"],
                          capture_output=True, text=True).stdout.strip()


def test_agent_git_commits_without_running_hooks(box):
    wrapper = git_repo(box)
    (box.repo / "a.ts").write_text("x\n")
    assert box.run(wrapper, "add", "-A").returncode == 0
    result = box.run(wrapper, "commit", "-m", "fix: one")
    assert result.returncode == 0, result.stderr
    assert head_subject(box) == "fix: one"
    assert not (box.root / "hook-ran").exists()


def test_agent_git_ignores_git_variables_from_the_caller(box):
    wrapper = git_repo(box)
    elsewhere = box.root / "elsewhere"
    subprocess.run(["git", "init", "-q", str(elsewhere)], check=True)
    (box.repo / "a.ts").write_text("x\n")
    env = {"GIT_DIR": str(elsewhere / ".git"), "GIT_WORK_TREE": str(elsewhere)}
    assert box.run(wrapper, "add", "-A", env=env).returncode == 0
    assert box.run(wrapper, "commit", "-m", "fix: here", env=env).returncode == 0
    assert head_subject(box) == "fix: here"


def test_agent_git_never_starts_a_pager_on_a_terminal(box):
    wrapper = git_repo(box)
    (box.repo / "a.ts").write_text("x\n")
    assert box.run(wrapper, "add", "-A").returncode == 0
    assert box.run(wrapper, "commit", "-m", "fix: one").returncode == 0
    # A pager on git's PATH that leaves a mark, and a terminal from script(1).
    wrapper.write_text(wrapper.read_text().replace("PATH=/usr/bin:/bin", f"PATH={box.bin}:/usr/bin:/bin"))
    for pager in ("less", "more", "pager"):
        stub(box.bin / pager, f'touch "{box.root}/pager-ran"\ncat > /dev/null\n')
    result = box.run("/usr/bin/script", "-qec", f"{wrapper} branch --list", "/dev/null")
    assert result.returncode == 0, result.stderr
    assert "main" in result.stdout
    assert not (box.root / "pager-ran").exists()


def test_agent_git_called_by_claude_codes_user_runs_as_the_runner_user(box):
    wrapper = git_repo(box)
    (box.etc / "runner").write_text("runner\n")
    stub(box.bin / "id", 'echo oc-claude\n')
    stub(box.bin / "sudo", f'echo "sudo $*" >> "{box.log}"\n')
    result = box.run(wrapper, "commit", "-m", "fix: x")
    assert result.returncode == 0, result.stderr
    assert f"sudo -n -u runner -- {box.bin}/agent-git commit -m fix: x" in box.calls()
    assert head_subject(box) == ""


@pytest.mark.parametrize("args", [
    ["push"], ["config", "core.hooksPath", "x"], ["restore", "--source=HEAD", "."],
    ["checkout", "."], ["fetch"], ["remote", "add", "o", "x"], ["-c", "a=b", "commit"], [],
])
def test_agent_git_refuses_a_subcommand_it_does_not_offer(box, args):
    result = box.run(git_repo(box), *args)
    assert result.returncode == 2
    assert "usage: agent-git" in result.stderr


@pytest.mark.parametrize("args", [
    ["commit", "-F", "/etc/passwd"], ["commit", "--file=/etc/passwd"],
    ["commit", "--template=/etc/passwd"], ["commit", "-S"], ["commit", "--gpg-sign"],
    ["commit", "-c", "HEAD"], ["commit", "-m"], ["add", "--pathspec-from-file=/etc/passwd"],
    ["add", "-f", "x"], ["branch", "-D", "main"], ["switch", "--orphan", "x"],
    ["commit", "-m", "x", "--trailer=x"],
])
def test_agent_git_refuses_an_option_it_does_not_offer(box, args):
    result = box.run(git_repo(box), *args)
    assert result.returncode == 2
    assert "does not accept" in result.stderr


def test_agent_git_takes_a_message_that_starts_with_a_dash(box):
    wrapper = git_repo(box)
    (box.repo / "a.ts").write_text("x\n")
    box.run(wrapper, "add", "-A")
    assert box.run(wrapper, "commit", "-m", "--file=x").returncode == 0
    assert head_subject(box) == "--file=x"


def test_agent_git_refuses_to_run_after_the_config_changed(box):
    wrapper = git_repo(box)
    subprocess.run(["git", "-C", str(box.repo), "config", "core.fsmonitor", "touch x"], check=True)
    result = box.run(wrapper, "add", "-A")
    assert result.returncode == 1
    assert "changed since the agent started" in result.stderr


def test_agent_git_refuses_to_run_with_a_worktree_config(box):
    wrapper = git_repo(box)
    (box.repo / ".git" / "config.worktree").write_text("[core]\n\tfsmonitor = touch x\n")
    result = box.run(wrapper, "add", "-A")
    assert result.returncode == 1
    assert "config.worktree exists" in result.stderr


# --- agent-lint -------------------------------------------------------------

@pytest.mark.parametrize("path", [
    "../x.ts", "tests/../../x.ts", "/etc/passwd.ts", "tests/a.js", "node_modules/x/index.ts",
    "--plugin=x.ts", "-c", "eslint.config.ts", "tests/a b.ts", "tests/a.ts;id", ".prettierrc",
])
def test_agent_lint_refuses_a_path_outside_the_suite_sources(box, path):
    box.install("oc-agent-eslint.sh", "oc-agent-eslint")
    result = box.run(box.install("oc-agent-lint.sh"), "eslint", path)
    assert result.returncode == 2
    assert "refused" in result.stderr


@pytest.mark.parametrize("tool, flag", [("eslint", "--fix"), ("prettier", "--prettier")])
def test_agent_lint_hands_suite_sources_to_oc_agent_eslint(box, tool, flag):
    stub(box.bin / "oc-agent-eslint", f'echo "eslint $*" >> "{box.log}"\nenv >> "{box.root}/lint.env"\n')
    files = ["tests/a.spec.ts", "pages/P.ts", "resources/d.json", "fixtures.ts"]
    result = box.run(box.install("oc-agent-lint.sh"), tool, *files)
    assert result.returncode == 0, result.stderr
    assert f"eslint {flag} {' '.join(files)}" in box.calls()
    assert SECRET not in (box.root / "lint.env").read_text()


@pytest.mark.parametrize("args", [["tsc", "tests/a.ts"], ["prettier"], ["eslint"], ["npm", "x"], []])
def test_agent_lint_refuses_other_forms(box, args):
    assert box.run(box.install("oc-agent-lint.sh"), *args).returncode == 2


def test_agent_lint_runs_tsc_with_fixed_flags_and_no_secrets(box):
    result = box.run(box.install("oc-agent-lint.sh"), "tsc")
    assert result.returncode == 0, result.stderr
    assert "npx --no-install tsc --noEmit -p tsconfig.json" in box.calls()
    assert SECRET not in (box.root / "npx.env").read_text()


# --- oc-agent-eslint --------------------------------------------------------

def eslint_run(box, *files):
    return box.run(box.install("oc-agent-eslint.sh"), *files, cwd=box.suite)


def test_oc_agent_eslint_refuses_a_symlink(box):
    (box.root / "secret.ts").write_text("x\n")
    (box.suite / "a.ts").symlink_to(box.root / "secret.ts")
    result = eslint_run(box, "a.ts")
    assert result.returncode != 0
    assert "refused a.ts" in result.stderr
    assert "npx" not in box.calls()


def test_oc_agent_eslint_refuses_a_directory(box):
    (box.suite / "d.ts").mkdir()
    result = eslint_run(box, "d.ts")
    assert result.returncode != 0
    assert "not a regular file" in result.stderr


@pytest.mark.parametrize("text", [
    "/* eslint prettier/prettier: ['error', {plugins: ['./x.js']}] */\n",
    "/*\u00a0eslint no-console: off */\n",
    "/*\ufeffeslint no-console: off */\n",
])
def test_oc_agent_eslint_refuses_an_inline_config_comment(box, text):
    (box.suite / "a.ts").write_text(text, encoding="utf-8")
    result = eslint_run(box, "a.ts")
    assert result.returncode != 0
    assert "configures eslint rules inline" in result.stderr
    assert "npx" not in box.calls()


def test_oc_agent_eslint_lints_a_file_with_a_disable_comment(box):
    (box.suite / "a.ts").write_text("// eslint-disable-next-line no-console\nconsole.log(1);\n")
    result = eslint_run(box, "a.ts")
    assert result.returncode == 0, result.stderr
    assert "--config eslint.config.js --rule prettier/prettier: off --stdin" in box.calls()


# --- unskip-run-tests -------------------------------------------------------

def test_unskip_run_tests_takes_no_arguments(box):
    result = box.run(box.install("unskip-run-tests.sh"), "--grep", "x")
    assert result.returncode == 2
    assert "takes no arguments" in result.stderr


def test_unskip_run_tests_runs_the_prepared_command(box):
    (box.unskip / "tasklist_v2").write_text("true")
    (box.unskip / "args").write_text("tests/a.spec.ts --project=chromium\n")
    stub(box.bin / "oc-agent-playwright", f'echo "pw $*" >> "{box.log}"\n')
    result = box.run(box.install("unskip-run-tests.sh"))
    assert result.returncode == 0, result.stderr
    assert ("pw --env CAMUNDA_TASKLIST_V2_MODE_ENABLED=true -- tests/a.spec.ts --project=chromium"
            in box.calls())


# --- oc-agent-playwright ----------------------------------------------------

@pytest.mark.parametrize("args", [
    ["--env", "NODE_OPTIONS=--require=/tmp/x.js", "--"], ["--env", "PATH=/tmp", "--"],
    ["--env", "LD_PRELOAD=/tmp/x.so", "--"], ["--env", "PLAYWRIGHT_BROWSERS_PATH=/tmp", "--"],
    ["--env", "ANTHROPIC_API_KEY=x", "--"],
])
def test_oc_agent_playwright_refuses_a_variable_it_does_not_accept(box, args):
    result = box.run(box.install("oc-agent-playwright.sh"), *args)
    assert result.returncode == 2
    assert "is not accepted" in result.stderr
    assert "sudo" not in box.calls()


@pytest.mark.parametrize("args", [
    ["--env", "VERSION", "--"], ["--env"], ["--report"], ["--config", "x.js", "--"], ["tests/a.ts"],
    ["--timeout", "3601", "--"], ["--timeout", "0", "--"], ["--timeout", "1e3", "--"], ["--timeout"],
    ["--results"],
])
def test_oc_agent_playwright_refuses_a_malformed_call(box, args):
    result = box.run(box.install("oc-agent-playwright.sh"), *args)
    assert result.returncode == 2
    assert "usage" in result.stderr


def playwright_box(box, results_json):
    box.install("oc-agent-copy-regular.py", "oc-agent-copy-regular")
    box.install("oc-agent-untar-regular.py", "oc-agent-untar-regular")
    (box.suite / "playwright.config.ts").write_text("export default {};\n")
    (box.suite / "node_modules").mkdir()
    stub(box.bin / "npx",
         f'printf "npx %s\\n" "$*" >> "{box.log}"\nenv > "{box.root}/npx.env"\n'
         f'mkdir -p json-report\n{results_json}\n')
    return box.install("oc-agent-playwright.sh")


def test_oc_agent_playwright_runs_a_copy_with_only_the_accepted_variables(box):
    wrapper = playwright_box(box, "echo '{\"ok\":1}' > json-report/results.json")
    report = box.root / "report.json"
    result = box.run(wrapper, "--env", "VERSION=8.9", "--report", str(report), "--",
                     "tests/a.spec.ts", "--project=chromium")
    assert result.returncode == 0, result.stderr
    assert "npx --no-install playwright test tests/a.spec.ts --project=chromium" in box.calls()
    env = (box.root / "npx.env").read_text()
    assert "VERSION=8.9" in env and "CI=true" in env
    assert SECRET not in env
    assert (box.agent_run / "playwright.config.ts").exists()
    assert json.loads(report.read_text()) == {"ok": 1}


def test_oc_agent_playwright_starts_from_a_fresh_home_and_no_agent_temp_files(box):
    box.agent_home.mkdir()
    (box.agent_home / ".npmrc").write_text("node-options=--require /tmp/x.js\n")
    wrapper = playwright_box(box, "echo '{}' > json-report/results.json")
    result = box.run(wrapper, "--", "tests/a.spec.ts")
    assert result.returncode == 0, result.stderr
    assert not (box.agent_home / ".npmrc").exists()
    env = (box.root / "npx.env").read_text().splitlines()
    assert f"HOME={box.agent_home}" in env
    assert "npm_config_userconfig=/dev/null" in env
    assert "sudo -n find /tmp /var/tmp /dev/shm -xdev -mindepth 1 -user agent -delete" in box.calls()
    assert "oc-agent-exec --private-tmp -- env -i" in box.calls()


def test_oc_agent_playwright_does_not_copy_a_report_symlink(box):
    secret = box.root / "runner-secret.json"
    secret.write_text('{"token": "x"}')
    wrapper = playwright_box(box, f'ln -s "{secret}" json-report/results.json')
    report = box.root / "report.json"
    result = box.run(wrapper, "--report", str(report), "--", "tests/a.spec.ts")
    assert result.returncode == 0, result.stderr
    assert not report.exists()


def test_oc_agent_playwright_stops_the_run_after_the_timeout_it_was_given(box):
    wrapper = playwright_box(box, "")
    result = box.run(wrapper, "--timeout", "3300", "--", "tests/a.spec.ts")
    assert result.returncode == 0, result.stderr
    assert "timeout --kill-after=30 3300 npx --no-install playwright test" in box.calls()


def test_oc_agent_playwright_copies_test_results_without_links(box):
    secret = box.root / "runner-secret.txt"
    secret.write_text("keep")
    wrapper = playwright_box(box, (
        "mkdir -p test-results/a\necho zip > test-results/a/trace.zip\n"
        f'ln -s "{secret}" test-results/a/secret.txt'))
    results = box.root / "shard" / "test-results"
    results.parent.mkdir()
    result = box.run(wrapper, "--results", str(results), "--", "tests/a.spec.ts")
    assert result.returncode == 0, result.stderr
    assert (results / "a" / "trace.zip").read_text() == "zip\n"
    assert not (results / "a" / "secret.txt").exists()
    assert "oc-agent-exec --no-network -- tar -C" in box.calls()


def test_oc_agent_playwright_refuses_a_results_path_that_exists(box):
    wrapper = playwright_box(box, "")
    results = box.root / "results"
    results.mkdir()
    (results / "keep").write_text("keep")
    result = box.run(wrapper, "--results", str(results), "--", "tests/a.spec.ts")
    assert result.returncode == 2
    assert (results / "keep").read_text() == "keep"
    assert "sudo" not in box.calls()


# --- oc-agent-tool-hook -----------------------------------------------------

def hook(event):
    return subprocess.run([sys.executable, "-I", str(SCRIPTS / "oc-agent-tool-hook.py")],
                          input=event if isinstance(event, str) else json.dumps(event),
                          capture_output=True, text=True, timeout=30)


def bash(command):
    return hook({"tool_name": "Bash", "tool_input": {"command": command}})


@pytest.mark.parametrize("command", [
    "agent-ro git log -1 --format=%H",
    "agent-ro grep -rn 'test.skip(' tests",
    'agent-git commit -m "fix: wait for the toast"',
    "agent-lint eslint tests/a.spec.ts",
    "unskip-run-tests",
    "date -u +%s",
])
def test_the_hook_lets_a_wrapper_with_plain_words_through(command):
    assert bash(command).returncode == 0


@pytest.mark.parametrize("command", [
    "agent-ro cat x; id", "agent-ro cat x && id", "agent-ro cat x | sh", "agent-ro cat x > y",
    "agent-ro cat < /etc/passwd", "agent-ro cat $(id)", "agent-ro cat `id`", "agent-ro cat *",
    "agent-ro cat ~/.ssh/id_rsa", 'agent-git commit -m "$GITHUB_TOKEN"', 'agent-git commit -m "a\\"b"',
    "agent-ro cat x\nid", "agent-ro cat x &", "agent-ro cat {a,b}", "agent-ro cat x#", "agent-ro cat ?",
    "bash -c id", "id", "git push", "npx playwright test", "AGENT=1 agent-ro cat x",
    "unskip-run-tests --grep x", "date; id", "agent-ro cat 'unterminated", "",
])
def test_the_hook_refuses_anything_the_shell_would_read(command):
    result = bash(command)
    assert result.returncode == 2
    assert "refused" in result.stderr


@pytest.mark.parametrize("path", [
    ".git/config", ".git/hooks/pre-commit", "sub/.GIT/config", ".claude/settings.json",
    "CLAUDE.md", "qa/claude.local.md", "tests/../.git/config",
])
def test_the_hook_refuses_edits_that_change_what_claude_or_git_loads(tmp_path, path):
    result = hook({"tool_name": "Edit", "cwd": str(tmp_path), "tool_input": {"file_path": path}})
    assert result.returncode == 2


def test_the_hook_refuses_an_edit_through_a_symlink_into_git(tmp_path):
    (tmp_path / ".git").mkdir()
    (tmp_path / "link").symlink_to(tmp_path / ".git")
    result = hook({"tool_name": "Write", "cwd": str(tmp_path), "tool_input": {"file_path": "link/config"}})
    assert result.returncode == 2


def test_the_hook_lets_an_ordinary_edit_through(tmp_path):
    result = hook({"tool_name": "Edit", "cwd": str(tmp_path),
                   "tool_input": {"file_path": "tests/a.spec.ts"}})
    assert result.returncode == 0


@pytest.mark.parametrize("event", [
    "not json", "[]", {"tool_name": "Bash", "tool_input": {"command": 1}},
    {"tool_name": "Edit", "tool_input": {}},
])
def test_the_hook_fails_closed(event):
    assert hook(event).returncode == 2


def test_oc_agent_playwright_replaces_a_stdout_symlink_without_writing_through_it(box):
    secret = box.root / "runner-secret.txt"
    secret.write_text("keep")
    out = box.root / "list.json"
    # The tests plant the symlink while they run, after the wrapper removed the path.
    wrapper = playwright_box(box, f'ln -s "{secret}" "{out}"\necho \'{{"suites":[]}}\'')
    result = box.run(wrapper, "--stdout", str(out), "--", "--list", "--reporter=json")
    assert result.returncode == 0, result.stderr
    assert secret.read_text() == "keep"
    assert not out.is_symlink()
    assert json.loads(out.read_text()) == {"suites": []}


# --- Claude Code's sudo rules ---------------------------------------------------

SUDOERS = (SCRIPTS / "oc-agent-claude.sudoers").read_text(encoding="utf-8")


def test_claude_codes_user_may_run_only_what_the_wrappers_need():
    rules = [line for line in SUDOERS.splitlines() if line and not line.startswith("#")]
    assert rules == [
        "oc-claude ALL=(root) NOPASSWD: /usr/libexec/oc-agent/oc-agent-exec",
        "oc-claude ALL=(root) NOPASSWD: /usr/bin/find /tmp /var/tmp /dev/shm -xdev -mindepth 1 -user agent -delete",
        "oc-claude ALL=(agent) NOPASSWD: /usr/bin/kill -KILL -1",
        "oc-claude ALL=(@RUNNER@) NOPASSWD: /usr/libexec/oc-agent/agent-git",
    ]


def test_the_wrappers_call_sudo_only_as_the_rules_allow():
    calls = {
        "oc-agent-ro.sh": "sudo -n /usr/libexec/oc-agent/oc-agent-exec ",
        "oc-agent-playwright.sh": "sudo -n find /tmp /var/tmp /dev/shm -xdev -mindepth 1 -user agent -delete",
        "oc-agent-kill.sh": 'sudo -n -u "$user" -- kill -KILL -1',
        "oc-agent-git.sh": 'sudo -n -u "$(cat /etc/oc-agent/runner)" -- /usr/libexec/oc-agent/agent-git "$@"',
    }
    for script, call in calls.items():
        assert call in (SCRIPTS / script).read_text(encoding="utf-8"), script


@pytest.mark.skipif(not Path("/usr/sbin/visudo").exists(), reason="visudo is not installed")
def test_the_sudo_rules_parse(tmp_path):
    rules = tmp_path / "oc-agent-claude"
    rules.write_text(SUDOERS.replace("@RUNNER@", "runner"))
    result = subprocess.run(["/usr/sbin/visudo", "-cqf", str(rules)], capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr


def test_the_kill_helper_takes_only_the_two_sandbox_users():
    script = Path(__file__).with_name("oc-agent-kill.sh")
    for user in ("root", "runner", "-1"):
        result = subprocess.run(["bash", str(script), user], capture_output=True, text=True)
        assert result.returncode == 2, user


def test_agent_git_holds_the_git_lock_while_git_runs(box):
    import fcntl
    wrapper = git_repo(box)
    with open(box.lock / "git.lock", "a") as held:
        fcntl.flock(held, fcntl.LOCK_EX)
        with pytest.raises(subprocess.TimeoutExpired):
            subprocess.run([str(wrapper), "branch", "--show-current"], capture_output=True,
                           env={"PATH": f"{box.bin}:/usr/bin:/bin", "HOME": str(box.root)}, timeout=2)
    assert box.run(wrapper, "branch", "--show-current").returncode == 0


def test_agent_git_refuses_an_index_that_holds_a_nested_repository(box):
    wrapper = git_repo(box)
    nested = box.repo / "nested"
    subprocess.run(["git", "init", "-q", str(nested)], check=True)
    for key, value in (("user.name", "N"), ("user.email", "n@example.invalid")):
        subprocess.run(["git", "-C", str(nested), "config", key, value], check=True)
    (nested / "f").write_text("x\n")
    subprocess.run(["git", "-C", str(nested), "add", "f"], check=True)
    subprocess.run(["git", "-C", str(nested), "commit", "-qm", "n"], check=True)
    assert box.run(wrapper, "add", "-A").returncode == 0
    result = box.run(wrapper, "commit", "-a", "-m", "fix: x")
    assert result.returncode == 1
    assert "nested repository" in result.stderr
    assert head_subject(box) == ""


def test_agent_git_refuses_once_the_job_has_closed_the_workspace(box):
    wrapper = git_repo(box)
    (box.lock / "git.closed").touch()
    result = box.run(wrapper, "branch", "--show-current")
    assert result.returncode == 1
    assert "refusing to run git" in result.stderr


def git(box, *args):
    subprocess.run(["git", "-C", str(box.repo), *args], check=True, capture_output=True)


def git_out(box, *args):
    return subprocess.run(["git", "-C", str(box.repo), *args], check=True, capture_output=True,
                          text=True).stdout.strip()


def test_agent_git_add_leaves_node_modules_out_of_the_index(box):
    wrapper = git_repo(box)
    (box.suite / "node_modules" / "pkg").mkdir(parents=True)
    (box.suite / "node_modules" / "pkg" / "index.js").write_text("x\n")
    (box.suite / "a.ts").write_text("x\n")
    assert box.run(wrapper, "add", "-A").returncode == 0
    assert box.run(wrapper, "add", "-A", "--", "suite").returncode == 0
    staged = subprocess.run(["git", "-C", str(box.repo), "ls-files"], capture_output=True,
                            text=True).stdout
    assert "suite/a.ts" in staged
    assert "node_modules" not in staged


def test_agent_git_refuses_an_index_that_holds_node_modules(box):
    wrapper = git_repo(box)
    (box.suite / "node_modules").mkdir()
    (box.suite / "node_modules" / "x.js").write_text("x\n")
    git(box, "add", "-f", "suite/node_modules/x.js")
    result = box.run(wrapper, "commit", "-m", "fix: x")
    assert result.returncode == 1
    assert "node_modules" in result.stderr


@pytest.mark.parametrize("path", ["dev-dist/lib/x.jar", "dist/target/x.jar"])
def test_agent_git_refuses_an_index_that_holds_the_runner_build(box, path):
    wrapper = git_repo(box)
    (box.repo / path).parent.mkdir(parents=True)
    (box.repo / path).write_text("x\n")
    git(box, "add", "-f", path)
    result = box.run(wrapper, "commit", "-m", "fix: x")
    assert result.returncode == 1
    assert "dev-dist or dist/target" in result.stderr


def test_agent_git_refuses_to_switch_to_a_tree_with_the_runner_build(box):
    wrapper = git_repo(box)
    (box.repo / "a.ts").write_text("x\n")
    git(box, "add", "a.ts")
    git(box, "commit", "-qm", "base")
    git(box, "switch", "-qc", "evil")
    (box.repo / "dev-dist" / "lib").mkdir(parents=True)
    (box.repo / "dev-dist" / "lib" / "x.jar").write_text("evil\n")
    git(box, "add", "dev-dist/lib/x.jar")
    git(box, "commit", "-qm", "evil")
    git(box, "switch", "-q", "main")
    (box.repo / "dev-dist" / "lib").mkdir(parents=True, exist_ok=True)
    (box.repo / "dev-dist" / "lib" / "x.jar").write_text("good\n")
    result = box.run(wrapper, "switch", "--discard-changes", "evil")
    assert result.returncode == 1, result.stderr
    assert "dev-dist or dist/target" in result.stderr
    assert (box.repo / "dev-dist" / "lib" / "x.jar").read_text() == "good\n"


@pytest.mark.parametrize("args", [
    ["switch", "--discard-changes", "evil"], ["switch", "--detach", "evil"],
    ["switch", "-c", "new", "evil"], ["switch", "-c", "new", "--", "evil"],
])
def test_agent_git_refuses_to_switch_to_a_tree_with_node_modules(box, args):
    wrapper = git_repo(box)
    (box.repo / "a.ts").write_text("x\n")
    # As in the suite: git overwrites an ignored file on checkout.
    (box.suite / ".gitignore").write_text("node_modules/\n")
    git(box, "add", "a.ts", "suite/.gitignore")
    git(box, "commit", "-qm", "base")
    git(box, "switch", "-qc", "evil")
    (box.suite / "node_modules").mkdir()
    (box.suite / "node_modules" / "x.js").write_text("evil\n")
    git(box, "add", "-f", "suite/node_modules/x.js")
    git(box, "commit", "-qm", "evil")
    git(box, "switch", "-q", "main")
    (box.suite / "node_modules").mkdir(parents=True, exist_ok=True)
    (box.suite / "node_modules" / "x.js").write_text("good\n")
    result = box.run(wrapper, *args)
    assert result.returncode == 1, result.stderr
    assert "node_modules" in result.stderr
    assert (box.suite / "node_modules" / "x.js").read_text() == "good\n"


@pytest.mark.parametrize("refs, name", [
    # rev-parse takes the tag, switch the branch.
    ({"refs/tags/x": "clean", "refs/heads/x": "evil"}, "x"),
    # rev-parse reads heads/x as refs/heads/x, switch as refs/heads/heads/x.
    ({"refs/heads/x": "clean", "refs/heads/heads/x": "evil"}, "heads/x"),
    # With no local branch, switch makes one tracking the remote branch.
    ({"refs/tags/y": "clean", "refs/remotes/origin/y": "evil"}, "y"),
    # rev-parse reads the fetched commit, switch the branch.
    ({"FETCH_HEAD": "clean", "refs/heads/FETCH_HEAD": "evil"}, "FETCH_HEAD"),
])
def test_agent_git_checks_every_target_an_ambiguous_switch_name_can_mean(box, refs, name):
    wrapper = git_repo(box)
    (box.repo / "a.ts").write_text("x\n")
    (box.suite / ".gitignore").write_text("node_modules/\n")
    git(box, "add", "a.ts", "suite/.gitignore")
    git(box, "commit", "-qm", "base")
    clean = git_out(box, "rev-parse", "HEAD")
    git(box, "switch", "-qc", "build-evil")
    (box.suite / "node_modules").mkdir()
    (box.suite / "node_modules" / "x.js").write_text("evil\n")
    git(box, "add", "-f", "suite/node_modules/x.js")
    git(box, "commit", "-qm", "evil")
    evil = git_out(box, "rev-parse", "HEAD")
    git(box, "switch", "-q", "main")
    git(box, "branch", "-qD", "build-evil")
    for ref, which in refs.items():
        sha = clean if which == "clean" else evil
        if ref == "FETCH_HEAD":
            # Newer git refuses update-ref on FETCH_HEAD; fetch writes the file.
            (box.repo / ".git" / "FETCH_HEAD").write_text(f"{sha}\t\tbranch 'x' of origin\n")
        else:
            git(box, "update-ref", ref, sha)
    (box.suite / "node_modules").mkdir(parents=True, exist_ok=True)
    (box.suite / "node_modules" / "x.js").write_text("good\n")
    result = box.run(wrapper, "switch", name)
    assert result.returncode == 1, result.stderr
    assert "node_modules" in result.stderr
    assert (box.suite / "node_modules" / "x.js").read_text() == "good\n"


def test_agent_git_refuses_to_switch_to_a_commit_with_a_gitlink(box):
    wrapper = git_repo(box)
    (box.repo / "a.ts").write_text("x\n")
    git(box, "add", "a.ts")
    git(box, "commit", "-qm", "base")
    base = git_out(box, "rev-parse", "HEAD")
    git(box, "switch", "-qc", "evil")
    git(box, "update-index", "--add", "--cacheinfo", f"160000,{base},sub")
    git(box, "commit", "-qm", "gitlink")
    git(box, "switch", "-q", "main")
    result = box.run(wrapper, "switch", "evil")
    assert result.returncode == 1, result.stderr
    assert "nested repository" in result.stderr
    assert git_out(box, "rev-parse", "--abbrev-ref", "HEAD") == "main"


def test_claude_codes_namespace_makes_the_system_directories_read_only():
    netns = (SCRIPTS / "oc-agent-netns.sh").read_text()
    exec_script = (SCRIPTS / "oc-agent-exec.sh").read_text()
    loop = 'for dir in /usr /opt /etc; do'
    remount = 'mount --bind "$dir" "$dir" && mount -o remount,bind,ro "$dir" || exit 1'
    for text in (netns, exec_script):
        assert loop in text and remount in text
    assert netns.index(remount) < netns.index("setpriv --reuid=oc-claude")


@pytest.mark.parametrize("args", [
    ["switch", "-c", "fix"], ["switch", "-c", "fix", "main"], ["switch", "--detach", "main"],
])
def test_agent_git_switches_to_a_tree_without_node_modules(box, args):
    wrapper = git_repo(box)
    (box.repo / "a.ts").write_text("x\n")
    git(box, "add", "a.ts")
    git(box, "commit", "-qm", "base")
    result = box.run(wrapper, *args)
    assert result.returncode == 0, result.stderr


@pytest.mark.parametrize("args", [["add"], ["add", "-N"], ["add", "--intent-to-add"]])
def test_agent_git_add_without_a_path_stages_nothing(box, args):
    wrapper = git_repo(box)
    (box.suite / "a.ts").write_text("x\n")
    box.run(wrapper, *args)
    staged = subprocess.run(["git", "-C", str(box.repo), "ls-files"], capture_output=True,
                            text=True).stdout
    assert staged == ""


def test_agent_git_add_with_a_path_stages_only_that_path(box):
    wrapper = git_repo(box)
    (box.suite / "a.ts").write_text("x\n")
    (box.suite / "b.ts").write_text("x\n")
    assert box.run(wrapper, "add", "suite/a.ts").returncode == 0
    staged = subprocess.run(["git", "-C", str(box.repo), "ls-files"], capture_output=True,
                            text=True).stdout
    assert staged == "suite/a.ts\n"


def test_claude_codes_launches_hold_the_exec_lock_until_the_agent_command_starts():
    script = (SCRIPTS / "oc-agent-exec.sh").read_text()
    gate = script.index('if [ "${SUDO_USER:-}" = oc-claude ]; then')
    lock = script.index("flock -s 8", gate)
    closed = script.index("/run/oc-agent/exec.closed", lock)
    assert gate < lock < closed < script.index("exec \"${enter[@]}\" unshare")
    # Closed by a shell already running as the agent user, not before setpriv.
    assert 'exec setpriv --reuid=agent --regid=agent --init-groups -- /bin/sh -c "exec 8>&- \\"\\$@\\"" oc-agent-exec "$@"' in script
    assert not re.search(r'exec setpriv [^\n]*"\$@" 8>&-', script)
    setup = (SCRIPTS / "oc-agent-sandbox-setup.sh").read_text()
    assert "install -m 600 /dev/null /run/oc-agent/exec.lock" in setup


@pytest.mark.parametrize("name", [
    "review-agent", "e2e-nightly-fix-agent", "flakiness-agent", "unskip-verify-agent",
])
def test_export_closes_launches_and_kills_their_processes_before_reading(name):
    text = (SCRIPTS.parent / "workflows" / f"c8-orchestration-cluster-{name}.yml").read_text()
    steps = [
        'for user in oc-claude agent; do',
        "touch /run/oc-agent/exec.closed",
        "exec 8>>/run/oc-agent/exec.lock",
        "flock -w 300 8 ||",
        "/usr/libexec/oc-agent/oc-agent-kill agent ||",
        "exec 9>>/run/oc-agent/git.lock",
    ]
    positions = [text.index(step) for step in steps]
    assert positions == sorted(positions)


def test_unskip_export_refuses_a_changed_env_file():
    text = (SCRIPTS.parent / "workflows" / "c8-orchestration-cluster-unskip-verify-agent.yml").read_text()
    record = text.index('> "$RUNNER_TEMP/env-before"')
    agent = text.index("- name: Run Claude Code unskip-verify agent")
    check = text.index('cmp -s "$RUNNER_TEMP/env-before" "$RUNNER_TEMP/env-after"')
    after = text.index("- name: Run the specs on the change")
    assert record < agent < check < after
    assert '"$SUITE_DIR/.env"' in text[record - 200:record]
    # A FIFO or a link to /dev/zero at .env must not hang the export.
    assert "sha256sum <" not in text
    assert text.count('timeout 10 sha256sum -- "$SUITE_DIR/.env"') == 2


def test_unskip_h2_distribution_cannot_be_moved_aside_by_the_agent():
    text = (SCRIPTS.parent / "workflows" / "c8-orchestration-cluster-unskip-verify-agent.yml").read_text()
    assert 'echo "/dev-dist/"' in text
    steps = [
        "./scripts/start-verify-env.sh",
        'sudo setfacl -R -b "$dir"',
        'sudo mount --bind "$dir" "$dir"',
        'sudo -n -u oc-claude mv -T -- "$dir" "$dir.moved"',
        "- name: Run Claude Code unskip-verify agent",
    ]
    positions = [text.index(step) for step in steps]
    assert positions == sorted(positions)
