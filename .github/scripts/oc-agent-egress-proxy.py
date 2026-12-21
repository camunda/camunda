#!/usr/bin/env python3
"""The only way out of the network namespace Claude Code runs in (oc-agent-netns).

Listens on a unix socket that only root can reach and tunnels an HTTPS CONNECT
to a host on the allowlist, port 443. Anything else is refused: another host or
port, an IP literal, a request that is not CONNECT. The tunnel is not opened
up, so the TLS session stays between Claude Code and the model endpoint.
Installed root-owned as /usr/libexec/oc-agent/oc-agent-egress-proxy and started
by oc-agent-sandbox-setup.sh.

Usage: oc-agent-egress-proxy <socket path> <host>[,<host>...]
"""

import os
import socket
import sys
import threading

MAX_HEAD = 8192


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
        rest = head.split(b"\r\n\r\n", 1)[1]
        if rest:
            upstream.sendall(rest)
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
