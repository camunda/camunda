#!/usr/bin/env python3
"""Copies a file the sandbox user wrote into a runner-private file.

/tmp is shared with the sandbox user, who could swap a symlink or a hard link
to a runner-only file in after a check: the source is opened once without
following links and the open descriptor is checked, so what is read is what
was checked. Anything but a regular, singly linked file under the size cap
leaves the fallback text in the destination instead.

Usage: oc-agent-copy-regular.py <src> <dst> [fallback]
"""

import os
import stat
import sys

MAX_BYTES = 4 * 1024 * 1024


def read_regular(src):
    try:
        fd = os.open(src, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_NOCTTY)
    except OSError:
        return None
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1 or st.st_size > MAX_BYTES:
            return None
        data = os.read(fd, MAX_BYTES + 1)
        return data if len(data) <= MAX_BYTES else None
    finally:
        os.close(fd)


def main():
    if len(sys.argv) not in (3, 4):
        sys.exit(__doc__.strip().splitlines()[-1])
    src, dst = sys.argv[1], sys.argv[2]
    fallback = (sys.argv[3] if len(sys.argv) == 4 else "").encode()
    data = read_regular(src)
    if data is None:
        print(f"{src}: not a regular file, using the fallback", file=sys.stderr)
        data = fallback
    fd = os.open(dst, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)


if __name__ == "__main__":
    main()
