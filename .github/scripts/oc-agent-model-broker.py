#!/usr/bin/env python3
"""The only way out of the network namespace Claude Code runs in (oc-agent-netns).

Listens on a unix socket that only root can reach and takes one plain HTTP
request per connection: Claude Code's model calls, sent to ANTHROPIC_BASE_URL
with a placeholder key. A request on the allowlist is sent on to
api.anthropic.com over TLS with the job's key, read from a root-only file that
oc-agent-netns writes; the response is relayed unchanged. With no key file it
goes out with no key, and the endpoint answers 401: the boundary check uses
that to prove the path works before a key is loaded.

Refused, with 403 and nothing sent on:
  - any method and path but POST /v1/messages and /v1/messages/count_tokens
  - an Authorization header, or an x-api-key other than the placeholder, so a
    process in the sandbox cannot use an account of its own
  - a body that makes the endpoint reach another host for the caller:
    mcp_servers, a container, a server-side tool, or a url or file source

Installed root-owned as /usr/libexec/oc-agent/oc-agent-model-broker and started
by oc-agent-sandbox-setup.sh.

Usage: oc-agent-model-broker <socket path> <key file>
"""

import json
import os
import re
import select
import selectors
import socket
import ssl
import sys
import threading

HOST = "api.anthropic.com"
PLACEHOLDER = "oc-agent-broker-placeholder"
PATHS = frozenset({"/v1/messages", "/v1/messages/count_tokens"})
QUERIES = frozenset({"", "beta=true"})
TOKEN = re.compile(r"[!#$%&'*+.^_`|~0-9A-Za-z-]+")
# Printable ASCII and tab only: a lone CR or LF in a value would start a new
# header upstream, past the checks here.
VALUE = re.compile(r"[\t\x20-\x7e]*")
MAX_HEAD = 65536
# The Messages API's own request cap.
MAX_BODY = 32 * 1024 * 1024
# Bounds the broker's memory: each handler holds at most one body, and decoding
# JSON costs several times its size, so only two decode at once.
MAX_HANDLERS = 16
DECODING = threading.BoundedSemaphore(2)
# Not passed on: hop-by-hop headers, and the ones set here.
DROPPED = frozenset({
    "connection", "keep-alive", "proxy-connection", "proxy-authorization", "proxy-authenticate",
    "te", "trailer", "upgrade", "host", "content-length", "x-api-key",
})


class Refused(Exception):
    pass


def log(message):
    # Paths and reasons stay in this root-only log: a path can carry data, and
    # the job log is public.
    print(f"oc-agent-model-broker: {message}"[:300], file=sys.stderr, flush=True)


def parse_head(head):
    """(method, path, query, [(name, value)]) of a request head, or Refused."""
    try:
        text = head.decode("ascii")
    except UnicodeDecodeError:
        raise Refused("a request head that is not ASCII")
    lines = text.split("\r\n")
    parts = lines[0].split(" ")
    if len(parts) != 3 or parts[2] != "HTTP/1.1":
        raise Refused("a malformed request line")
    method, target = parts[0], parts[1]
    path, _, query = target.partition("?")
    headers = []
    if not TOKEN.fullmatch(method) or not VALUE.fullmatch(target) or " " in target:
        raise Refused("a malformed request line")
    for line in lines[1:]:
        name, sep, value = line.partition(":")
        if not sep or not TOKEN.fullmatch(name) or not VALUE.fullmatch(value):
            raise Refused("a malformed header")
        headers.append((name.lower(), value.strip()))
    return method, path, query, headers


def check_headers(headers):
    names = [n for n, _ in headers]
    if "transfer-encoding" in names or "expect" in names:
        raise Refused("a body that is not sent whole")
    if names.count("content-length") != 1:
        raise Refused("no single Content-Length")
    if "authorization" in names:
        raise Refused("an Authorization header")
    keys = [v for n, v in headers if n == "x-api-key"]
    if any(k != PLACEHOLDER for k in keys):
        raise Refused("a key of its own")
    length = dict(headers)["content-length"]
    if not length.isdigit() or int(length) > MAX_BODY:
        raise Refused("a body over the size cap")
    return int(length)


def walk(value):
    yield value
    if isinstance(value, dict):
        for v in value.values():
            yield from walk(v)
    elif isinstance(value, list):
        for v in value:
            yield from walk(v)


def no_duplicates(pairs):
    # The endpoint might read the other copy of a key than the one checked here.
    keys = [k for k, _ in pairs]
    if len(keys) != len(set(keys)):
        raise ValueError("duplicate key")
    return dict(pairs)


def check_body(body):
    try:
        request = json.loads(body, object_pairs_hook=no_duplicates)
    except (ValueError, UnicodeDecodeError, RecursionError):
        raise Refused("a body that is not JSON, or repeats a key")
    if not isinstance(request, dict):
        raise Refused("a body that is not a JSON object")
    for key in ("mcp_servers", "container"):
        if key in request:
            raise Refused(f"a request with {key}")
    tools = request.get("tools", [])
    if not isinstance(tools, list) or any(
            not isinstance(t, dict) or t.get("type", "custom") != "custom" for t in tools):
        raise Refused("a server-side tool")
    # Everywhere a source could sit, now or in a later API version; custom tools
    # cannot fetch, and their input schemas may name a property "source".
    for node in walk({k: v for k, v in request.items() if k != "tools"}):
        if isinstance(node, dict) and isinstance(node.get("source"), dict) \
                and node["source"].get("type") in ("url", "file"):
            raise Refused("a url or file source")


def read_request(conn):
    """(method, path, query, headers, body) of the one request on conn."""
    buf = bytearray()
    while b"\r\n\r\n" not in buf:
        data = conn.recv(65536)
        if not data:
            raise Refused("a connection closed before its request")
        buf += data
        if b"\r\n\r\n" not in buf and len(buf) > MAX_HEAD:
            raise Refused("a request head over the size cap")
    head, _, body = buf.partition(b"\r\n\r\n")
    head = bytes(head)
    if len(head) > MAX_HEAD:
        raise Refused("a request head over the size cap")
    method, path, query, headers = parse_head(head)
    if method != "POST" or path not in PATHS or query not in QUERIES:
        raise Refused(f"{method} {path}?{query}")
    length = check_headers(headers)
    while len(body) < length:
        data = conn.recv(min(65536, length - len(body)))
        if not data:
            raise Refused("a connection closed before its body")
        body += data
    if len(body) != length:
        raise Refused("bytes after the body")
    with DECODING:
        check_body(body)
    return method, path, query, headers, body


def upstream_request(method, path, query, headers, body, key):
    target = path + ("?" + query if query else "")
    lines = [f"{method} {target} HTTP/1.1", f"Host: {HOST}", "Connection: close",
             f"Content-Length: {len(body)}"]
    if key:
        lines.append(f"x-api-key: {key}")
    lines += [f"{n}: {v}" for n, v in headers if n not in DROPPED]
    return ("\r\n".join(lines) + "\r\n\r\n").encode("ascii") + body


def connect_tls():
    raw = socket.create_connection((HOST, 443), timeout=30)
    return ssl.create_default_context().wrap_socket(raw, server_hostname=HOST)


def read_key(path):
    try:
        with open(path, encoding="ascii") as f:
            return f.read().strip()
    except OSError:
        return ""


def refuse(conn, reason):
    log(f"refused {reason}")
    body = json.dumps({"type": "error", "error": {
        "type": "permission_error", "message": f"oc-agent-model-broker refused {reason}"}}).encode()
    conn.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nConnection: close\r\n"
                 b"Content-Length: %d\r\n\r\n%s" % (len(body), body))


def handle(conn, key_file, connect=connect_tls):
    upstream = None
    try:
        conn.settimeout(120)
        try:
            request = read_request(conn)
        except Refused as err:
            refuse(conn, str(err))
            return
        try:
            upstream = connect()
        except OSError:
            conn.sendall(b"HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
            return
        payload = upstream_request(*request, read_key(key_file))
        del request
        exchange(upstream, conn, payload)
    except OSError:
        pass
    finally:
        conn.close()
        if upstream is not None:
            upstream.close()


def client_left(conn):
    """True once the client closed its side, or sent more than its one request."""
    # A poll, not a peek: a socket with a timeout waits before it reads.
    poll = select.poll()
    poll.register(conn, select.POLLIN | select.POLLHUP | select.POLLERR)
    return bool(poll.poll(0))


def exchange(upstream, conn, payload):
    """Sends the request and relays the answer until it ends or the client goes away."""
    # Non-blocking both ways, so a client that leaves is seen at once: a readable
    # TLS socket can hold only part of a record, and the endpoint can stop reading.
    upstream.setblocking(False)
    view, sent = memoryview(payload), 0
    with selectors.DefaultSelector() as sel:
        sel.register(upstream, selectors.EVENT_READ)
        sel.register(conn, selectors.EVENT_READ)
        while True:
            # Checked before every write too: a request must not go out once its client
            # is gone, since a later launch's key may be in the file by then.
            if client_left(conn):
                return
            need, moved = 0, False
            if sent < len(view):
                try:
                    sent += upstream.send(view[sent:sent + 65536])
                    moved = True
                except ssl.SSLWantReadError:
                    need |= selectors.EVENT_READ
                except (ssl.SSLWantWriteError, BlockingIOError):
                    need |= selectors.EVENT_WRITE
            # Read during the upload too: the endpoint can answer early (413, 429) and
            # stop reading the rest.
            try:
                data = upstream.recv(65536)
            except ssl.SSLWantReadError:
                need |= selectors.EVENT_READ
            except ssl.SSLWantWriteError:
                # TLS can need to write even during a read, e.g. to answer a renegotiation.
                need |= selectors.EVENT_WRITE
            except BlockingIOError:
                need |= selectors.EVENT_READ
            else:
                if not data:
                    return
                sent = len(view)
                conn.sendall(data)
                moved = True
            if moved:
                continue
            sel.modify(upstream, need)
            # A streamed answer can pause for minutes between events.
            ready = sel.select(timeout=900)
            if not ready or any(key.fileobj is conn for key, _ in ready):
                return


def handle_bounded(slots, conn, key_file, connect):
    try:
        handle(conn, key_file, connect)
    finally:
        slots.release()


def serve(path, key_file, connect=connect_tls):
    if os.path.lexists(path):
        os.unlink(path)
    server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    old = os.umask(0o077)
    try:
        server.bind(path)
    finally:
        os.umask(old)
    server.listen(64)
    slots = threading.BoundedSemaphore(MAX_HANDLERS)
    while True:
        # Further connections wait in the listen backlog until a handler is free.
        slots.acquire()
        conn, _ = server.accept()
        threading.Thread(target=handle_bounded, args=(slots, conn, key_file, connect), daemon=True).start()


def main(argv):
    if len(argv) != 3:
        print("usage: oc-agent-model-broker <socket path> <key file>", file=sys.stderr)
        return 2
    serve(argv[1], argv[2])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
