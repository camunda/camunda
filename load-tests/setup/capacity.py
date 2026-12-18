#!/usr/bin/env python3
"""Print the stress regression rate (PI/s) for a storage type and protocol.

The rates live in capacity.json next to this file. A storage type without an entry
(MySQL, MariaDB, MSSQL, Oracle, not measured yet) gets "default-rate".
"""
import json
import sys
from pathlib import Path


def rate(storage: str, protocol: str) -> int:
    data = json.loads((Path(__file__).parent / "capacity.json").read_text())
    for variant in data["variants"]:
        if variant["storage"] == storage and variant["protocol"] == protocol:
            return variant["rate"]
    return data["default-rate"]


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[2] not in ("grpc", "rest"):
        sys.exit("usage: capacity.py <storage> <grpc|rest>")
    print(rate(sys.argv[1], sys.argv[2]))
