#!/usr/bin/env python3
"""The only way out of the network namespace Claude Code runs in (oc-agent-netns).

Listens on a unix socket that only root can reach and tunnels an HTTPS CONNECT
to a host on the allowlist, port 443. Anything else is refused: another host or
port, an IP literal, a request that is not CONNECT. Before passing anything on,
it reads the TLS ClientHello and drops the tunnel unless that names the same
host as the CONNECT, so a shared edge cannot be asked for another site. The TLS
session itself is not opened up and stays between Claude Code and the endpoint.
Installed root-owned as /usr/libexec/oc-agent/oc-agent-egress-proxy and started
by oc-agent-sandbox-setup.sh.

Usage: oc-agent-egress-proxy <socket path> <host>[,<host>...]
"""

import os
import socket
import sys
import threading

MAX_HEAD = 8192
# A ClientHello with post-quantum key shares is a few KB; anything far larger
# is not one Claude Code would send.
MAX_HELLO = 65536
TLS_RECORD_MAX = 16384
EXT_SERVER_NAME = 0x0000
EXT_ECH = 0xFE0D


def refused(target):
    # Host names stay in this root-only log: a name can carry data, and the
    # job log is public.
    print(f"oc-agent-egress-proxy: refused {target}", file=sys.stderr, flush=True)


def pipe(src, dst):
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def target_of(head, allow):
    """The (host, port) to tunnel to, or None when the request is refused."""
    line = head.split(b"\r\n", 1)[0].decode("latin-1")
    parts = line.split(" ")
    if len(parts) != 3 or parts[0] != "CONNECT" or not parts[2].startswith("HTTP/1."):
        return None
    host, sep, port = parts[1].rpartition(":")
    if not sep or port != "443" or host.lower() not in allow:
        return None
    return host.lower(), 443


class Reader:
    """Reads TLS's length-prefixed fields; ValueError on anything short or left over."""

    def __init__(self, data):
        self.data, self.pos = data, 0

    def take(self, n):
        if self.pos + n > len(self.data):
            raise ValueError("short")
        out = self.data[self.pos:self.pos + n]
        self.pos += n
        return out

    def num(self, n):
        return int.from_bytes(self.take(n), "big")

    def vec(self, n):
        return self.take(self.num(n))

    def done(self):
        return self.pos == len(self.data)

    def end(self):
        if not self.done():
            raise ValueError("trailing bytes")


def server_name_of(hello):
    """The one host name a ClientHello body names, or None.

    None also when it names several, carries a field twice, uses Encrypted
    ClientHello (whose outer name need not be the real one), or does not parse.
    """
    try:
        r = Reader(hello)
        r.take(2 + 32)  # version, random
        r.vec(1)  # session id
        r.vec(2)  # cipher suites
        r.vec(1)  # compression methods
        exts = Reader(r.vec(2))
        r.end()
        seen, name = set(), None
        while not exts.done():
            kind, data = exts.num(2), exts.vec(2)
            if kind in seen or kind == EXT_ECH:
                return None
            seen.add(kind)
            if kind == EXT_SERVER_NAME:
                outer = Reader(data)
                names = Reader(outer.vec(2))
                outer.end()
                if names.num(1) != 0:
                    return None
                name = names.vec(2).decode("ascii")
                names.end()
        return name
    except ValueError:
        return None


def read_client_hello(conn, buf):
    """Read TLS records until they hold one whole ClientHello.

    Returns (every byte read, the ClientHello body), or None when the bytes are
    not a ClientHello. A ClientHello may be split across records and packets.
    """
    def fill(n):
        nonlocal buf
        while len(buf) < n:
            data = conn.recv(65536)
            if not data or len(buf) + len(data) > MAX_HELLO + 4096:
                raise ValueError("closed or too long")
            buf += data

    try:
        handshake, pos, need = b"", 0, None
        while need is None or len(handshake) < need:
            fill(pos + 5)
            kind, major, length = buf[pos], buf[pos + 1], int.from_bytes(buf[pos + 3:pos + 5], "big")
            if kind != 22 or major != 3 or not 0 < length <= TLS_RECORD_MAX:
                return None
            fill(pos + 5 + length)
            handshake += buf[pos + 5:pos + 5 + length]
            pos += 5 + length
            if need is None and len(handshake) >= 4:
                if handshake[0] != 1:
                    return None
                need = 4 + int.from_bytes(handshake[1:4], "big")
                if need > MAX_HELLO:
                    return None
        # Nothing may follow the ClientHello before the server answers.
        if len(handshake) != need:
            return None
        return buf, handshake[4:]
    except ValueError:
        return None


def handle(conn, allow, connect=socket.create_connection):
    upstream = None
    try:
        head = b""
        while b"\r\n\r\n" not in head:
            data = conn.recv(4096)
            if not data or len(head) + len(data) > MAX_HEAD:
                return
            head += data
        target = target_of(head, allow)
        if target is None:
            refused(head.split(b"\r\n", 1)[0].decode("latin-1", "replace")[:200])
            conn.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
            return
        try:
            upstream = connect(target, timeout=30)
        except OSError:
            conn.sendall(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
            return
        upstream.settimeout(None)
        conn.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        # Bytes the client sent after the request head belong to the tunnel.
        conn.settimeout(30)
        hello = read_client_hello(conn, head.split(b"\r\n\r\n", 1)[1])
        name = server_name_of(hello[1]) if hello else None
        if name is None or name.lower() != target[0]:
            refused(f"TLS server name {name!r} in a tunnel to {target[0]}"[:200])
            return
        conn.settimeout(None)
        upstream.sendall(hello[0])
        back = threading.Thread(target=pipe, args=(upstream, conn), daemon=True)
        back.start()
        pipe(conn, upstream)
        back.join()
    except OSError:
        pass
    finally:
        conn.close()
        if upstream is not None:
            upstream.close()


def serve(path, allow):
    if os.path.lexists(path):
        os.unlink(path)
    server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    old = os.umask(0o077)
    try:
        server.bind(path)
    finally:
        os.umask(old)
    server.listen(64)
    while True:
        conn, _ = server.accept()
        threading.Thread(target=handle, args=(conn, allow), daemon=True).start()


def main(argv):
    if len(argv) != 3 or not argv[2]:
        print("usage: oc-agent-egress-proxy <socket path> <host>[,<host>...]", file=sys.stderr)
        return 2
    serve(argv[1], frozenset(h.strip().lower() for h in argv[2].split(",") if h.strip()))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
