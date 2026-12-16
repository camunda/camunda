# owner: @camunda/data-layer
"""
Reads .ci/db-versions.yml and writes every database version as a key=value
line to stdout, ready to be appended to $GITHUB_OUTPUT.

Run manually for testing:
    python3 .github/actions/read-db-versions/generate-db-versions.py
"""

import json
import re
import sys

import yaml


def set_output(name, value):
    print(f"{name}={value}")


def version_slug(v):
    return v.replace(".", "_").replace("-", "_")


# A list entry carrying a trailing `# LTS` comment, e.g.  - '3.6.0'  # LTS ...
_LTS_ENTRY = re.compile(r"""^\s*-\s*(?:&\w+\s+)?["']?([^"'\s#]+)["']?\s*#\s*LTS\b""")


# A key that opens a block, e.g.  os3:
_KEY = re.compile(r"^\s*([\w-]+):\s*(?:#.*)?$")


def lts_versions(text):
    """Return the versions flagged with a trailing `# LTS` comment, per list key.

    The result maps the key of the list an entry belongs to (e.g. `os3`) to its
    flagged versions, so a flag under one database never applies to another.
    YAML parsers drop comments, so the flag is read from the raw file text.
    """
    found = {}
    key = None
    for line in text.splitlines():
        if (k := _KEY.match(line)):
            key = k.group(1)
        elif (m := _LTS_ENTRY.match(line)):
            found.setdefault(key, set()).add(m.group(1))
        elif re.match(r"^\s*-\s.*#\s*lts\b", line, re.IGNORECASE):
            # A flag that silently stops matching would downgrade CI coverage.
            raise ValueError(f"Unrecognised LTS flag, expected `- 'x.y.z'  # LTS`: {line.strip()}")
    return found


def check_lts_flags(lts, lists):
    """Fail if a flag sits under an unknown key or names a version not in that list.

    Such a flag would otherwise be ignored and silently drop the version from CI.
    """
    for key, flagged in lts.items():
        if key not in lists or not flagged <= set(lists[key]):
            raise ValueError(
                f"`# LTS` flag under {key!r} matches no entry of es9, os2 or os3: {sorted(flagged)}"
            )


def min_max(versions, always=frozenset()):
    """Return the first and last entry plus every entry in `always`, in list order.

    Deduplicated: single-entry lists return one item.
    """
    keep = {versions[0], versions[-1]} | set(always)
    return [v for v in dict.fromkeys(versions) if v in keep]


def main():
    with open(".ci/db-versions.yml") as f:
        text = f.read()
    versions = yaml.safe_load(text)
    lts = lts_versions(text)

    # ── Search database versions ──────────────────────────────────────────────
    es9_versions = versions["elasticsearch"]["es9"]
    os2_versions = versions["opensearch"]["os2"]
    os3_versions = versions["opensearch"]["os3"]
    check_lts_flags(lts, {"es9": es9_versions, "os2": os2_versions, "os3": os3_versions})

    # Single-version outputs: last entry = newest supported minor version.
    set_output("elasticsearch-9", es9_versions[-1])
    set_output("opensearch-2",    os2_versions[-1])
    set_output("opensearch-3",    os3_versions[-1])
    set_output("saas",            versions["elasticsearch"]["saas"])

    # ── ES/OS matrix (zeebe-search-integration-tests.yml) ──────────────────────
    # Min and max version to test for each major series — oldest supported minor to
    # catch regressions, newest to validate against the latest release. Entries
    # flagged `# LTS` in db-versions.yml are always tested as well, because we
    # support them for as long as upstream does. Other intermediate versions are
    # skipped to keep CI costs proportional to supported minors.
    # database-type encodes both the DB family and the version for test filtering.
    es_os_matrix = {"include": []}

    for v in min_max(es9_versions, lts.get("es9", ())):
        es_os_matrix["include"].append({
            "database-name":          f"Elasticsearch {v}",
            "database-type":          f"elasticsearch9_{version_slug(v)}",
            "database-container":     "elasticsearch",
            "database-image-version": v,
            "it-database-type":       "es",
        })

    for v in min_max(os2_versions, lts.get("os2", ())):
        es_os_matrix["include"].append({
            "database-name":          f"OpenSearch {v}",
            "database-type":          f"opensearch2_{version_slug(v)}",
            "database-container":     "opensearch",
            "database-image-version": v,
            "it-database-type":       "os",
        })

    for v in min_max(os3_versions, lts.get("os3", ())):
        es_os_matrix["include"].append({
            "database-name":          f"OpenSearch {v}",
            "database-type":          f"opensearch3_{version_slug(v)}",
            "database-container":     "opensearch",
            "database-image-version": v,
            "it-database-type":       "os",
        })

    set_output("es-os-matrix", json.dumps(es_os_matrix))

    # ── CI database integration test matrix (ci.yml) ───────────────────────────
    # One entry per major series using the latest supported minor, plus a static
    # H2 entry. H2 is an embedded database with no Docker image version to track.
    ci_db_matrix = {"include": [
        {
            "name":                   "Elasticsearch 9",
            "database-type":          "elasticsearch9",
            "database-container":     "elasticsearch",
            "database-image-version": es9_versions[-1],
            "database-name":          "Elasticsearch 9",
            "it-database-type":       "es",
        },
        {
            "name":                   "Opensearch 2",
            "database-type":          "opensearch2",
            "database-container":     "opensearch",
            "database-image-version": os2_versions[-1],
            "database-name":          "OpenSearch 2",
            "it-database-type":       "os",
        },
        {
            "name":                   "Opensearch 3",
            "database-type":          "opensearch3",
            "database-container":     "opensearch",
            "database-image-version": os3_versions[-1],
            "database-name":          "OpenSearch 3",
            "it-database-type":       "os",
        },
        {
            "name":             "RDBMS H2",
            "database-type":    "h2",
            "database-name":    "H2",
            "it-database-type": "rdbms_h2",
        },
    ]}

    set_output("ci-database-matrix", json.dumps(ci_db_matrix))

    # ── RDBMS matrix (zeebe-rdbms-integration-tests.yml) ───────────────────────
    # Maps the first segment of an Oracle image tag to its display name and
    # database-type. Oracle versions use non-numeric suffixes (21c, 26ai) that
    # cannot be derived mechanically from the version number alone.
    oracle_meta = {
        # 23.x family is branded "Oracle 26ai" since RU 23.26 (Oct 2025).
        "23": {"name": "Oracle 26ai", "type": "oracle"},
        "21": {"name": "Oracle 21c",  "type": "oracle-21"},
    }

    rdbms_matrix = {"include": []}

    for v in versions["postgresql"]:
        major = v.split("-")[0]
        rdbms_matrix["include"].append({
            "database-name":          f"Postgres {major}",
            "database-type":          "postgres",
            "database-image-version": v,
            "it-database-type":       "rdbms_postgres",
        })

    for v in versions["mysql"]:
        rdbms_matrix["include"].append({
            "database-name":          f"MySQL {v}",
            "database-type":          "mysql",
            "database-image-version": v,
            "it-database-type":       "rdbms_mysql",
        })

    for v in versions["mariadb"]:
        rdbms_matrix["include"].append({
            "database-name":          f"MariaDB {v}",
            "database-type":          "mariadb",
            "database-image-version": v,
            "it-database-type":       "rdbms_mariadb",
        })

    for v in versions["mssql"]:
        year = v.split("-")[0]
        rdbms_matrix["include"].append({
            "database-name":          f"MSSQL {year}",
            "database-type":          "mssql",
            "database-image-version": v,
            "it-database-type":       "rdbms_mssql",
        })

    for v in versions["azure-sql"]:
        rdbms_matrix["include"].append({
            "database-name":          f"Azure SQL {v}",
            "database-type":          "azure-sql",
            "database-image-version": v,
            "it-database-type":       "rdbms_mssql",
        })

    for v in versions["oracle"]:
        major = v.split(".")[0].split("-")[0]  # "23.26.1-slim-faststart" -> "23"; "21-slim-faststart" -> "21"
        meta  = oracle_meta.get(major, {"name": f"Oracle {major}", "type": "oracle"})
        rdbms_matrix["include"].append({
            "database-name":          meta["name"],
            "database-type":          meta["type"],
            "database-image-version": v,
            "it-database-type":       "rdbms_oracle",
        })

    set_output("rdbms-matrix", json.dumps(rdbms_matrix))


if __name__ == "__main__":
    sys.exit(main())
