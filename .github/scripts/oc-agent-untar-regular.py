#!/usr/bin/env python3
"""Unpacks a tar stream the sandbox user wrote into a new runner directory.

The stream comes from test code an agent may have written. Only directories
and regular files are unpacked, under names that stay inside <dest>; links,
devices and FIFOs are skipped. <dest> must not exist: everything below it is
created here, files with O_EXCL and nothing through a link, so no member can
land outside it. Directories count against the file cap. Past the byte or file cap, <dest> is removed and the exit
status is 1.

Usage: oc-agent-untar-regular.py [--max-bytes N] [--max-files N] <dest>  (tar on stdin)
"""

import os
import shutil
import sys
import tarfile

DEFAULT_MAX_BYTES = 1024 * 1024 * 1024
DEFAULT_MAX_FILES = 20000


class TooBig(Exception):
    pass


def safe_parts(name):
    parts = [p for p in name.split("/") if p not in ("", ".")]
    if not parts or any(p == ".." or "\0" in p for p in parts):
        return None
    return parts


def make_dirs(root_fd, parts, created):
    """Opens (creating as needed) each directory in parts below root_fd, never through a link.

    Calls created() for each directory it makes."""
    fd = os.dup(root_fd)
    try:
        for part in parts:
            try:
                os.mkdir(part, 0o755, dir_fd=fd)
                created()
            except FileExistsError:
                pass
            nxt = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
            os.close(fd)
            fd = nxt
        return fd
    except BaseException:
        os.close(fd)
        raise


def unpack(stream, dest, max_bytes, max_files):
    root_fd = os.open(dest, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    total = entries = 0

    def count():
        nonlocal entries
        entries += 1
        if entries > max_files:
            raise TooBig()

    try:
        with tarfile.open(fileobj=stream, mode="r|") as tar:
            for member in tar:
                parts = safe_parts(member.name)
                if parts is None:
                    continue
                if member.isdir():
                    os.close(make_dirs(root_fd, parts, count))
                    continue
                if not member.isreg():
                    continue
                count()
                total += member.size
                if total > max_bytes:
                    raise TooBig()
                dir_fd = make_dirs(root_fd, parts[:-1], count)
                try:
                    fd = os.open(parts[-1], os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                                 0o644, dir_fd=dir_fd)
                finally:
                    os.close(dir_fd)
                src = tar.extractfile(member)
                with os.fdopen(fd, "wb") as out:
                    shutil.copyfileobj(src, out)
    finally:
        os.close(root_fd)


def main():
    args, max_bytes, max_files = sys.argv[1:], DEFAULT_MAX_BYTES, DEFAULT_MAX_FILES
    while args[:1] in (["--max-bytes"], ["--max-files"]) and len(args) > 1 and args[1].isdigit():
        if args[0] == "--max-bytes":
            max_bytes = int(args[1])
        else:
            max_files = int(args[1])
        args = args[2:]
    if len(args) != 1:
        sys.exit(__doc__.strip().splitlines()[-1])
    dest = args[0]
    try:
        os.mkdir(dest, 0o755)
    except OSError as err:
        sys.exit(f"oc-agent-untar-regular: {err}")
    try:
        unpack(sys.stdin.buffer, dest, max_bytes, max_files)
    except (TooBig, tarfile.TarError, OSError) as err:
        shutil.rmtree(dest, ignore_errors=True)
        reason = "over the size or file cap" if isinstance(err, TooBig) else str(err)
        sys.exit(f"oc-agent-untar-regular: {reason}; nothing unpacked")


if __name__ == "__main__":
    main()
