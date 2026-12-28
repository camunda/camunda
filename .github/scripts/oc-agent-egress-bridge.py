#!/usr/bin/env python3
"""Inside Claude Code's network namespace (oc-agent-netns): forwards each
connection to 127.0.0.1:<port>, where ANTHROPIC_BASE_URL points, to the model
broker's unix socket in the host namespace (oc-agent-model-broker). The
namespace has no other interface than loopback, so this is its only way out.

Usage: oc-agent-egress-bridge <broker socket> <port>
"""

import socket
import sys
import threading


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


def handle(conn, path):
    upstream = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        upstream.connect(path)
        back = threading.Thread(target=pipe, args=(upstream, conn), daemon=True)
        back.start()
        pipe(conn, upstream)
        back.join()
    except OSError:
        pass
    finally:
        conn.close()
        upstream.close()


def main(argv):
    if len(argv) != 3:
        print("usage: oc-agent-egress-bridge <broker socket> <port>", file=sys.stderr)
        return 2
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", int(argv[2])))
    server.listen(64)
    while True:
        conn, _ = server.accept()
        threading.Thread(target=handle, args=(conn, argv[1]), daemon=True).start()


if __name__ == "__main__":
    sys.exit(main(sys.argv))
