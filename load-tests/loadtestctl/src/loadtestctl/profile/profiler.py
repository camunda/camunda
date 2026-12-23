"""Run async-profiler against the Java process of a pod and copy the report out."""

import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from collections.abc import Callable
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path

ASYNC_PROFILER_VERSION = "4.0"
ASYNC_PROFILER_DIR = f"async-profiler-{ASYNC_PROFILER_VERSION}-linux-x64"
ASYNC_PROFILER_URL = (
    f"https://github.com/async-profiler/async-profiler/releases/download/v{ASYNC_PROFILER_VERSION}/"
    f"{ASYNC_PROFILER_DIR}.tar.gz"
)
DOWNLOAD_TIMEOUT_SECONDS = 120

# The data directory of the current image first, then the one of images before the Camunda rename.
CONTAINER_PATHS = ("/usr/local/camunda/data", "/usr/local/zeebe/data")
EVENTS = ("cpu", "wall", "alloc")


class ProfileError(Exception):
    """Profiling the pod failed."""


type Kubectl = Callable[[Sequence[str]], subprocess.CompletedProcess[str]]
type Downloader = Callable[[str, Path], None]


def log(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def run_kubectl(args: Sequence[str]) -> subprocess.CompletedProcess[str]:
    log(f"+ kubectl {shlex.join(args)}")
    try:
        return subprocess.run(["kubectl", *args], capture_output=True, text=True, check=False)
    except FileNotFoundError as error:
        raise ProfileError("kubectl was not found on the PATH") from error


def download(url: str, target: Path) -> None:
    log(f"Downloading {url}")
    try:
        with urllib.request.urlopen(url, timeout=DOWNLOAD_TIMEOUT_SECONDS) as response, target.open("wb") as file:
            shutil.copyfileobj(response, file)
    except OSError as error:
        raise ProfileError(f"Could not download async-profiler from {url}: {error}") from error


@dataclass(frozen=True)
class ProfileRequest:
    pod: str
    event: str
    duration: int
    prefix: str
    output_dir: Path
    profiler_options: tuple[str, ...] = ()

    @property
    def filename(self) -> str:
        return f"{self.prefix}{self.event}.html"

    def asprof_options(self) -> list[str]:
        # Wall clock profiles are only readable split by thread.
        if self.event == "wall":
            return ["-t", *self.profiler_options]
        return list(self.profiler_options)


def check(result: subprocess.CompletedProcess[str], action: str) -> str:
    if result.returncode != 0:
        details = (result.stderr or "").strip() or (result.stdout or "").strip()
        raise ProfileError(f"{action} failed with exit code {result.returncode}: {details}")
    return result.stdout or ""


def find_container_path(kubectl: Kubectl, pod: str) -> str:
    current, legacy = CONTAINER_PATHS
    if kubectl(["exec", pod, "--", "ls", "-la", current]).returncode == 0:
        return current
    log(f"{current} not found on {pod}, using {legacy}")
    return legacy


def find_java_pid(ps_output: str) -> str:
    """Return the PID of the only process whose command (the fifth `ps -ax` column) contains `java`."""
    pids = []
    for line in ps_output.splitlines():
        fields = line.split()
        if len(fields) >= 5 and fields[0].isdigit() and "java" in fields[4]:
            pids.append(fields[0])
    if not pids:
        raise ProfileError(f"No Java process found in the process list:\n{ps_output}")
    if len(pids) > 1:
        raise ProfileError(f"Found more than one Java process ({', '.join(pids)}), cannot tell which to profile")
    return pids[0]


def extract_profiler(archive: Path, directory: Path) -> tuple[Path, Path]:
    try:
        with tarfile.open(archive) as tar:
            tar.extractall(directory, filter="data")
    except (OSError, tarfile.TarError) as error:
        raise ProfileError(f"Could not extract async-profiler from {archive}: {error}") from error
    asprof = directory / ASYNC_PROFILER_DIR / "bin" / "asprof"
    library = directory / ASYNC_PROFILER_DIR / "lib" / "libasyncProfiler.so"
    for path in (asprof, library):
        if not path.is_file():
            raise ProfileError(f"The async-profiler archive has no {path.relative_to(directory)}")
    return asprof, library


def install_profiler(kubectl: Kubectl, downloader: Downloader, pod: str, container_path: str) -> None:
    library = f"{container_path}/libasyncProfiler.so"
    if kubectl(["exec", pod, "--", "test", "-f", library]).returncode == 0:
        log(f"async-profiler is already on {pod}")
        return

    with tempfile.TemporaryDirectory(prefix="loadtestctl-profile-") as tmp:
        directory = Path(tmp)
        archive = directory / f"{ASYNC_PROFILER_DIR}.tar.gz"
        downloader(ASYNC_PROFILER_URL, archive)
        local_asprof, local_library = extract_profiler(archive, directory)
        check(kubectl(["cp", str(local_asprof), f"{pod}:{container_path}/asprof"]), "Copying asprof to the pod")
        check(kubectl(["cp", str(local_library), f"{pod}:{library}"]), "Copying libasyncProfiler.so to the pod")
    check(kubectl(["exec", pod, "--", "chmod", "+x", f"{container_path}/asprof"]), "Making asprof executable")


def clean_up(kubectl: Kubectl, pod: str, container_path: str, remote_report: str) -> None:
    """Remove the profiler and the report from the pod. Best effort: a failure here must not fail the run."""
    files = [f"{container_path}/asprof", f"{container_path}/libasyncProfiler.so", remote_report]
    try:
        result = kubectl(["exec", pod, "--", "rm", "-f", *files])
    except ProfileError as error:
        log(f"Warning: could not clean up {pod}: {error}")
        return
    if result.returncode != 0:
        log(f"Warning: could not clean up {pod} (exit code {result.returncode}): {(result.stderr or '').strip()}")


def profile(request: ProfileRequest, kubectl: Kubectl = run_kubectl, downloader: Downloader = download) -> Path:
    """Profile the Java process of the pod and return the path of the report copied to the output directory."""
    pod = request.pod
    container_path = find_container_path(kubectl, pod)
    remote_report = f"{container_path}/{request.filename}"
    try:
        install_profiler(kubectl, downloader, pod, container_path)
        pid = find_java_pid(check(kubectl(["exec", pod, "--", "ps", "-ax"]), "Listing the processes of the pod"))

        log(f"Profiling {request.event} of process {pid} on {pod} for {request.duration} seconds")
        result = kubectl(
            [
                "exec",
                pod,
                "--",
                f"{container_path}/asprof",
                "-e",
                request.event,
                "-d",
                str(request.duration),
                "-f",
                remote_report,
                "--libpath",
                f"{container_path}/libasyncProfiler.so",
                *request.asprof_options(),
                pid,
            ]
        )
        if result.stdout:
            log(result.stdout.rstrip())
        check(result, "Profiling")

        request.output_dir.mkdir(parents=True, exist_ok=True)
        report = request.output_dir / request.filename
        check(kubectl(["cp", f"{pod}:{remote_report}", str(report)]), "Copying the report from the pod")
        log(f"Profiling report saved to {report}")
        return report
    finally:
        clean_up(kubectl, pod, container_path, remote_report)
