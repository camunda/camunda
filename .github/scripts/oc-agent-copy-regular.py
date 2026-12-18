#!/usr/bin/env python3
"""Copies a file the sandbox user wrote into a runner-private file.

/tmp is shared with the sandbox user, who could swap a symlink or a hard link
to a runner-only file in after a check: the source is opened once without
following links and the open descriptor is checked, so what is read is what
was checked. Anything but a regular, singly linked file under the size cap
leaves the fallback text in the destination instead.

Usage: oc-agent-copy-regular.py [--max-bytes N] <src> <dst|-> [fallback]
"""

import os
import stat
import sys

DEFAULT_MAX_BYTES = 4 * 1024 * 1024


def read_regular(src, max_bytes):
    try:
        fd = os.open(src, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_NOCTTY)
    except OSError:
        return None
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1 or st.st_size > max_bytes:
            return None
        chunks, total = [], 0
        while total <= max_bytes:
            chunk = os.read(fd, 1 << 20)
            if not chunk:
                break
            chunks.append(chunk)
            total += len(chunk)
        return b"".join(chunks) if total <= max_bytes else None
    finally:
        os.close(fd)


def main():
    args, max_bytes = sys.argv[1:], DEFAULT_MAX_BYTES
    if args[:1] == ["--max-bytes"] and len(args) > 1 and args[1].isdigit():
        max_bytes, args = int(args[1]), args[2:]
    if len(args) not in (2, 3):
        sys.exit(__doc__.strip().splitlines()[-1])
    src, dst = args[0], args[1]
    fallback = (args[2] if len(args) == 3 else "").encode()
    data = read_regular(src, max_bytes)
    if data is None:
        print(f"{src}: not a regular file under the size cap, using the fallback", file=sys.stderr)
        data = fallback
    if dst == "-":
        sys.stdout.buffer.write(data)
        return
    fd = os.open(dst, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)


if __name__ == "__main__":
    main()
