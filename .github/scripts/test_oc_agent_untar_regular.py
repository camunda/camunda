"""Tests for oc-agent-untar-regular.py, which unpacks the sandbox's test-results."""

import io
import subprocess
import sys
import tarfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name("oc-agent-untar-regular.py")


def tar_of(*members):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as tar:
        for name, kind, data in members:
            info = tarfile.TarInfo(name)
            if kind == "file":
                info.size = len(data)
                tar.addfile(info, io.BytesIO(data))
            elif kind == "dir":
                info.type = tarfile.DIRTYPE
                tar.addfile(info)
            elif kind == "symlink":
                info.type = tarfile.SYMTYPE
                info.linkname = data
                tar.addfile(info)
            elif kind == "hardlink":
                info.type = tarfile.LNKTYPE
                info.linkname = data
                tar.addfile(info)
            elif kind == "fifo":
                info.type = tarfile.FIFOTYPE
                tar.addfile(info)
    return buf.getvalue()


def untar(stream, dest, *args):
    return subprocess.run([sys.executable, "-I", str(SCRIPT), *args, str(dest)], input=stream,
                          capture_output=True, timeout=60)


def test_it_unpacks_directories_and_regular_files(tmp_path):
    dest = tmp_path / "out"
    result = untar(tar_of(("./", "dir", None), ("./a", "dir", None),
                          ("./a/trace.zip", "file", b"zip"), ("./b/shot.png", "file", b"png")), dest)
    assert result.returncode == 0, result.stderr
    assert (dest / "a" / "trace.zip").read_bytes() == b"zip"
    assert (dest / "b" / "shot.png").read_bytes() == b"png"


def test_it_skips_links_fifos_and_names_that_climb_out(tmp_path):
    outside = tmp_path / "secret"
    outside.write_text("keep")
    dest = tmp_path / "out"
    result = untar(tar_of(("link", "symlink", str(outside)), ("hard", "hardlink", "x"),
                          ("pipe", "fifo", None), ("../escape", "file", b"x"),
                          ("/abs", "file", b"x"), ("ok", "file", b"ok")), dest)
    assert result.returncode == 0, result.stderr
    assert sorted(p.name for p in dest.iterdir()) == ["abs", "ok"]
    assert not (tmp_path / "escape").exists()
    assert not Path("/abs").exists()
    assert outside.read_text() == "keep"


def test_it_does_not_write_through_a_symlinked_directory_from_an_earlier_member(tmp_path):
    target = tmp_path / "target"
    target.mkdir()
    dest = tmp_path / "out"
    result = untar(tar_of(("d", "symlink", str(target)), ("d/x", "file", b"x")), dest)
    assert result.returncode == 0, result.stderr
    assert not any(target.iterdir())
    assert (dest / "d" / "x").read_bytes() == b"x"


def test_it_refuses_a_destination_that_already_exists(tmp_path):
    dest = tmp_path / "out"
    dest.mkdir()
    (dest / "keep").write_text("keep")
    result = untar(tar_of(("a", "file", b"a")), dest)
    assert result.returncode == 1
    assert (dest / "keep").read_text() == "keep"
    assert not (dest / "a").exists()


def test_past_the_byte_cap_nothing_is_left(tmp_path):
    dest = tmp_path / "out"
    result = untar(tar_of(("a", "file", b"x" * 10), ("b", "file", b"x" * 10)), dest,
                   "--max-bytes", "15")
    assert result.returncode == 1
    assert b"nothing unpacked" in result.stderr
    assert not dest.exists()


def test_past_the_file_cap_nothing_is_left(tmp_path):
    dest = tmp_path / "out"
    result = untar(tar_of(("a", "file", b""), ("b", "file", b""), ("c", "file", b"")), dest,
                   "--max-files", "2")
    assert result.returncode == 1
    assert not dest.exists()


def test_a_stream_that_is_not_a_tar_leaves_nothing(tmp_path):
    dest = tmp_path / "out"
    result = untar(b"not a tar archive" * 100, dest)
    assert result.returncode == 1
    assert not dest.exists()


def test_directories_count_against_the_file_cap(tmp_path):
    dest = tmp_path / "out"
    result = untar(tar_of(("a", "dir", b""), ("b", "dir", b""), ("c", "dir", b"")), dest,
                   "--max-files", "2", "--max-bytes", "0")
    assert result.returncode == 1
    assert not dest.exists()
    # Parents made for a file's path count too.
    result = untar(tar_of(("a/b/c", "file", b"")), dest, "--max-files", "2")
    assert result.returncode == 1
    assert not dest.exists()
    assert untar(tar_of(("a/b/c", "file", b"")), dest, "--max-files", "3").returncode == 0
