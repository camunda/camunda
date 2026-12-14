"""Unit tests for generate-db-versions.py.

Run with:
    python3 -m unittest .github/actions/read-db-versions/test_generate_db_versions.py
"""

import importlib.util
import io
import json
import os
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path

# The module file name contains hyphens, so load it explicitly.
_SPEC = importlib.util.spec_from_file_location(
    "generate_db_versions", Path(__file__).with_name("generate-db-versions.py")
)
gen = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(gen)

FIXTURE_DB_VERSIONS_YML = """
elasticsearch:
  es9:
    - "9.4.0"
    - "9.5.2"
  saas: "9.5.2"

opensearch:
  os2:
    - "2.19.6"
  os3:
    - "3.5.0"
    - "3.6.0"  # LTS - kept until upstream end of life
    - "3.7.0"
    - "3.8.0"

postgresql:
  - "17-alpine"

mysql:
  - "8.4"

mariadb:
  - "11.8"

mssql:
  - "2022-latest"

azure-sql:
  - "1.0.7"

oracle:
  - "23.26.1-slim-faststart"
"""


class TestMinMax(unittest.TestCase):
    def test_single_entry_list_returns_one_item(self):
        self.assertEqual(gen.min_max(["9.5.2"]), ["9.5.2"])

    def test_multi_entry_list_returns_first_and_last(self):
        self.assertEqual(gen.min_max(["3.5.0", "3.6.0", "3.7.0"]), ["3.5.0", "3.7.0"])

    def test_always_entries_are_kept_in_list_order(self):
        self.assertEqual(
            gen.min_max(["3.5.0", "3.6.0", "3.7.0", "3.8.0"], {"3.6.0"}),
            ["3.5.0", "3.6.0", "3.8.0"],
        )

    def test_always_entry_that_is_min_or_max_is_not_duplicated(self):
        self.assertEqual(gen.min_max(["3.5.0", "3.6.0"], {"3.5.0"}), ["3.5.0", "3.6.0"])


class TestLtsVersions(unittest.TestCase):
    def test_reads_trailing_lts_comment_with_quotes_and_anchor(self):
        text = """
os3:
  - '3.6.0'  # LTS - don't remove before EOL
  - "3.9.0" # LTS
  - &saas '9.6.0'  # LTS
  - '3.10.1'
"""
        self.assertEqual(gen.lts_versions(text), {"os3": {"3.6.0", "3.9.0", "9.6.0"}})

    def test_ignores_entries_without_the_flag_and_other_comments(self):
        text = """
# LTS releases are flagged on the entry itself
os3:
  - '3.6.0'  # a plain comment
  - '3.9.0'
"""
        self.assertEqual(gen.lts_versions(text), {})

    def test_flags_are_scoped_to_the_list_they_appear_in(self):
        text = """
opensearch:
  os2:
    - '2.19.8'  # LTS
  os3:
    - '3.6.0'  # LTS
    - '3.9.0'
"""
        self.assertEqual(
            gen.lts_versions(text), {"os2": {"2.19.8"}, "os3": {"3.6.0"}}
        )


class TestLtsGuardAndRealFile(unittest.TestCase):
    def test_malformed_lts_flag_fails_loudly(self):
        with self.assertRaises(ValueError):
            gen.lts_versions("os3:\n  - '3.6.0'  # lts\n")

    def test_real_db_versions_file_flags_the_opensearch_lts_lines(self):
        root = Path(__file__).resolve().parents[3]
        flagged = gen.lts_versions((root / ".ci" / "db-versions.yml").read_text())
        self.assertTrue(any(v.startswith("2.19.") for v in flagged.get("os2", ())), flagged)
        self.assertTrue(any(v.startswith("3.6.") for v in flagged.get("os3", ())), flagged)


class TestMainScopesLtsPerKey(unittest.TestCase):
    def _run(self, os3_entries, extra=""):
        yml = FIXTURE_DB_VERSIONS_YML.replace(
            '    - "3.5.0"\n    - "3.6.0"  # LTS - kept until upstream end of life\n'
            '    - "3.7.0"\n    - "3.8.0"\n',
            os3_entries,
        ).replace('\nmysql:\n  - "8.4"\n', extra or '\nmysql:\n  - "8.4"\n')
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / ".ci").mkdir()
            (Path(d) / ".ci" / "db-versions.yml").write_text(yml)
            cwd = os.getcwd()
            os.chdir(d)
            try:
                buf = io.StringIO()
                with redirect_stdout(buf):
                    gen.main()
            finally:
                os.chdir(cwd)
        line = next(l for l in buf.getvalue().splitlines() if l.startswith("es-os-matrix="))
        matrix = json.loads(line.split("=", 1)[1])["include"]
        return [e["database-image-version"] for e in matrix]

    def test_lts_flag_under_one_key_does_not_leak_into_another_list(self):
        versions = self._run('    - "3.5.0"\n    - "3.9.0"  # LTS\n    - "3.10.0"\n')
        self.assertEqual(versions, ["9.4.0", "9.5.2", "2.19.6", "3.5.0", "3.9.0", "3.10.0"])

    def test_flag_that_matches_no_entry_of_its_list_fails_loudly(self):
        with self.assertRaises(ValueError):
            gen.check_lts_flags({"os3": {"9.5.2"}}, {"os3": ["3.6.0"]})

    def test_main_rejects_a_flag_on_a_list_it_does_not_consume(self):
        with self.assertRaises(ValueError):
            self._run('    - "3.5.0"\n    - "3.9.0"\n', extra='\nmysql:\n  - "8.4"  # LTS\n')

    def test_flag_under_an_unconsumed_key_fails_loudly(self):
        with self.assertRaises(ValueError):
            gen.check_lts_flags({"os4": {"4.0.0"}}, {"os3": ["3.6.0"]})


class TestVersionSlug(unittest.TestCase):
    def test_replaces_dots_and_dashes(self):
        self.assertEqual(gen.version_slug("3.7.0"), "3_7_0")
        self.assertEqual(gen.version_slug("15-alpine"), "15_alpine")


class TestMainEndToEnd(unittest.TestCase):
    """Runs the real main() against a fixture db-versions.yml and checks the
    printed GITHUB_OUTPUT lines parse as the expected JSON matrix shapes."""

    def setUp(self):
        self._tmpdir = tempfile.TemporaryDirectory()
        ci_dir = Path(self._tmpdir.name) / ".ci"
        ci_dir.mkdir()
        (ci_dir / "db-versions.yml").write_text(FIXTURE_DB_VERSIONS_YML)
        self._original_cwd = os.getcwd()
        os.chdir(self._tmpdir.name)

    def tearDown(self):
        os.chdir(self._original_cwd)
        self._tmpdir.cleanup()

    def _run_main(self):
        buf = io.StringIO()
        with redirect_stdout(buf):
            gen.main()
        outputs = {}
        for line in buf.getvalue().splitlines():
            name, _, value = line.partition("=")
            outputs[name] = value
        return outputs

    def test_single_version_outputs(self):
        outputs = self._run_main()
        self.assertEqual(outputs["elasticsearch-9"], "9.5.2")
        self.assertEqual(outputs["opensearch-3"], "3.8.0")
        self.assertEqual(outputs["saas"], "9.5.2")

    def test_es_os_matrix_covers_min_and_max_of_elasticsearch(self):
        outputs = self._run_main()
        matrix = json.loads(outputs["es-os-matrix"])
        es_entries = [
            e for e in matrix["include"] if e["database-type"].startswith("elasticsearch9_")
        ]
        self.assertEqual(
            [e["database-image-version"] for e in es_entries], ["9.4.0", "9.5.2"]
        )

    def test_es_os_matrix_covers_min_max_and_lts_of_opensearch_3(self):
        outputs = self._run_main()
        matrix = json.loads(outputs["es-os-matrix"])
        os3_entries = [
            e for e in matrix["include"] if e["database-type"].startswith("opensearch3_")
        ]
        self.assertEqual(
            [e["database-image-version"] for e in os3_entries], ["3.5.0", "3.6.0", "3.8.0"]
        )

    def test_rdbms_matrix_includes_every_configured_engine(self):
        outputs = self._run_main()
        matrix = json.loads(outputs["rdbms-matrix"])
        database_types = {e["database-type"] for e in matrix["include"]}
        self.assertEqual(
            database_types, {"postgres", "mysql", "mariadb", "mssql", "azure-sql", "oracle"}
        )


if __name__ == "__main__":
    unittest.main()
