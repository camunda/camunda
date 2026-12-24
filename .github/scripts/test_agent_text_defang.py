"""Tests for agent-text-defang.py, the one place agent-written text is defanged
before it reaches a commit message, a PR body or a review reply."""

import importlib.util
import json
import subprocess
import sys
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parent / "agent-text-defang.py"
spec = importlib.util.spec_from_file_location("agent_text_defang", SCRIPT)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
Z = mod.ZWSP
URL = "https://github.com/camunda/camunda/issues/1"


def run(text, *args):
    out = subprocess.run([sys.executable, "-I", str(SCRIPT), *args], input=text.encode("utf-8"),
                         capture_output=True, check=True)
    return out.stdout.decode("utf-8")


@pytest.mark.parametrize("text, expected", [
    (f"Fixes {URL}", f"Fix{Z}es {URL}"),
    (f"Fixes\n{URL}", f"Fix{Z}es\n{URL}"),
    (f"closes\n{URL}", f"close{Z}s\n{URL}"),
    (f"Resolved: {URL}", f"Resolve{Z}d: {URL}"),
    (f"fix\t\n {URL}", f"fix{Z}\t\n {URL}"),
    (f"Fixes <{URL}>", f"Fix{Z}es <{URL}>"),
    (f"Fixes\n> {URL}", f"Fix{Z}es\n> {URL}"),
    (f"Fixes:\n>{URL}", f"Fix{Z}es:\n>{URL}"),
    (f"Closes [{URL}]({URL})", f"Close{Z}s [{URL}]({URL})"),
    ("Fixes GH-1", f"Fixes GH-{Z}1"),
    ("see gh-12", f"see gh-{Z}12"),
    ("Fixes #12", f"Fixes #{Z}12"),
    ("Fixes camunda/camunda#12", f"Fixes camunda/camunda#{Z}12"),
    ("ping @someone", f"ping @{Z}someone"),
    ("a\0b @x", f"ab @{Z}x"),
])
def test_references_mentions_and_closing_keywords_are_broken(text, expected):
    assert mod.defang(text) == expected


@pytest.mark.parametrize("text", [
    "the prefixes https://example.com stay",
    "an email-like a @ b and # heading",
    "issue-free text",
    "GHz-1 and sigh-2",
    "the prefixes <https://example.com> stay",
])
def test_ordinary_text_is_left_alone(text):
    assert mod.defang(text) == text


def test_nothing_is_left_that_github_would_link():
    text = mod.defang(f"Fixes\n{URL}\ncloses #3, @team and GH-4")
    for needle in ("Fixes\n", "closes #3", "@team", "GH-4", "#3"):
        assert needle not in text


def test_wrapping_breaks_only_at_spaces():
    long_word = "https://example.com/" + "a" * 80 + "#12"
    out = run(f"see {long_word} now and then some more words to wrap", "--wrap", "72")
    lines = out.split("\n")
    assert f"https://example.com/{'a' * 80}#{Z}12" in lines
    out.encode("utf-8").decode("utf-8")
    assert all(len(line) <= 72 for line in lines if " " in line)


def test_wrapping_keeps_paragraphs():
    out = run("one two three\n\nfour five", "--wrap", "8")
    assert out == "one two\nthree\n\nfour\nfive"


def test_the_cut_keeps_whole_characters():
    # "@" then the 3-byte zero-width space: 3 bytes end inside it.
    assert run("@a" * 5, "--max-bytes", "3") == "@"
    out = run("é" * 10, "--max-bytes", "5")
    assert out == "éé"


def test_json_mode_defangs_every_string_value():
    doc = '{"tests": [{"note": "Fixes\\nhttps://x", "test_name": "@a #1"}], "n": 2, "@k": null}'
    out = json.loads(run(doc, "--json"))
    assert out == {"tests": [{"note": f"Fix{Z}es\nhttps://x", "test_name": f"@{Z}a #{Z}1"}], "n": 2, "@k": None}


def test_the_cut_applies_after_the_breaks_are_added():
    assert len(run("#1" * 100, "--max-bytes", "50").encode("utf-8")) <= 50


@pytest.mark.parametrize("text", [
    f"Fixes {URL}", f"closes  {URL}", f"Resolved: {URL}", "Fixes GH-1", "see gh-12",
    f"Fixes <{URL}>", f"Fixes > {URL}", f"Closes [{URL}]({URL})",
    "Fixes camunda/camunda#12", "ping @someone", "the prefixes https://example.com stay",
    "an email-like a @ b and # heading", "GHz-1 and sigh-2", "plain text",
])
def test_the_jq_module_matches_the_script_on_one_line(text):
    out = subprocess.run(["jq", "-L", str(SCRIPT.parent), "-r", 'include "agent-text-defang"; defang'],
                         input=json.dumps(text).encode("utf-8"), capture_output=True, check=True)
    assert out.stdout.decode("utf-8").rstrip("\n") == mod.defang(text)


def test_the_jq_module_flattens_line_breaks_before_defanging():
    out = subprocess.run(["jq", "-L", str(SCRIPT.parent), "-r", 'include "agent-text-defang"; defang'],
                         input=json.dumps(f"Fixes\n{URL}").encode("utf-8"), capture_output=True, check=True)
    assert out.stdout.decode("utf-8").rstrip("\n") == f"Fix{Z}es {URL}"
