#!/usr/bin/env python3
"""Asks one DNS server for one name's A record and prints the addresses.

Usage: oc-agent-dns-probe.py <server> <name>

Exits 0 when the server answered with at least one address, 1 otherwise
(no answer, an error code, or a timeout). oc-agent-container-egress-check.sh
runs it inside a container's network namespace, where the host's resolver
tools would ask the host's resolver instead.
"""

import random
import socket
import struct
import sys

PORT = 53


def query(name):
    ident = random.getrandbits(16)
    header = struct.pack(">HHHHHH", ident, 0x0100, 1, 0, 0, 0)
    labels = b"".join(
        bytes([len(part)]) + part.encode("ascii") for part in name.rstrip(".").split(".")
    )
    return ident, header + labels + b"\x00" + struct.pack(">HH", 1, 1)


def skip_name(data, pos):
    while True:
        length = data[pos]
        if length == 0:
            return pos + 1
        if length & 0xC0 == 0xC0:
            return pos + 2
        pos += 1 + length


def addresses(data, ident):
    got, flags, qdcount, ancount = struct.unpack(">HHHH", data[:8])
    if got != ident or flags & 0x000F:
        return []
    pos = 12
    for _ in range(qdcount):
        pos = skip_name(data, pos) + 4
    found = []
    for _ in range(ancount):
        pos = skip_name(data, pos)
        rtype, _, _, rdlength = struct.unpack(">HHIH", data[pos : pos + 10])
        pos += 10
        if rtype == 1 and rdlength == 4:
            found.append(socket.inet_ntoa(data[pos : pos + 4]))
        pos += rdlength
    return found


def main():
    if len(sys.argv) != 3:
        print(__doc__.strip().splitlines()[2], file=sys.stderr)
        return 2
    server, name = sys.argv[1], sys.argv[2]
    ident, packet = query(name)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.settimeout(5)
        try:
            sock.sendto(packet, (server, PORT))
            data, _ = sock.recvfrom(4096)
            found = addresses(data, ident)
        except (OSError, struct.error, IndexError):
            return 1
    for address in found:
        print(address)
    return 0 if found else 1


if __name__ == "__main__":
    sys.exit(main())
