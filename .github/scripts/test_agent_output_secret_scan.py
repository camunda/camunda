"""Regression tests for agent-output-secret-scan.sh.

Run: python3 -m pytest .github/scripts/test_agent_output_secret_scan.py
"""

import base64
import os
import subprocess

import pytest

SCAN = os.path.join(os.path.dirname(os.path.abspath(__file__)), "agent-output-secret-scan.sh")
# Shaped like a model key but random: the length matters, not the value.
VALUE = "sk-ant-api03-" + "Zx7Qp2Lm9Rt4Wv8Ky3Nb6Hc1Jd5Fg0Ss" * 3 + "AbCdEfGh"


def run(tmp_path, text):
    out = tmp_path / "output.patch"
    out.write_text(text, encoding="utf-8")
    env = dict(os.environ, SECRET_VALUE_VARS="SCAN_VALUE", SCAN_VALUE=VALUE)
    return subprocess.run(["bash", SCAN, str(out)], env=env, capture_output=True).returncode


def wrapped(data, prefix=""):
    b64 = base64.b64encode(data).decode()
    return "".join(f"{prefix}{b64[i:i + 76]}\n" for i in range(0, len(b64), 76))


@pytest.mark.parametrize("text", [
    VALUE + "\n",
    wrapped(VALUE.encode()),
    wrapped(VALUE.encode(), prefix="+"),
    wrapped(b"xx" + VALUE.encode(), prefix="+  "),
])
def test_the_value_raw_or_wrapped_in_base64_is_refused(tmp_path, text):
    assert run(tmp_path, text) == 1


def test_unrelated_text_passes(tmp_path):
    assert run(tmp_path, "+const timeout = 5;\n") == 0
