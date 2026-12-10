#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0
"""Run planner-selected Android API 29 instrumentation on an owned emulator.

The runner deliberately uses the Gradle Wrapper directly for instrumentation:
ANDROID_SERIAL must be replaced with this run's verified serial and each device
invocation is serialized.  The local resource batch files are used only for the
optional compile/build phase, where they own the requested local resource mode.
"""

from __future__ import annotations

import argparse
import json
import os
import platform
import re
import secrets
import signal
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as element_tree
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, Iterable, Sequence

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from android_ci_plan import AndroidCiPlan, git_paths, plan_for_paths


TASK_PATTERN = re.compile(r"^:[A-Za-z0-9_.:-]+$")
TEST_CLASS_PATTERN = re.compile(r"^[A-Za-z_][A-Za-z0-9_$.]*(?:#[A-Za-z_][A-Za-z0-9_$]*)?$")
ANDROID_TEST_FAILURE_PATTERN = re.compile(
    r"[A-Za-z_$][A-Za-z0-9_$]*(?:\.[A-Za-z_$][A-Za-z0-9_$]*)+ > "
    r"[^\r\n]+\[[^\r\n\]]+\] FAILED[ \t]*(?:\r?\n)?"
)
_ANSI_SGR_PATTERN = re.compile(r"\x1b\[[0-9;:]*m")


class RunnerError(RuntimeError):
    """A failure that should be recorded as a usable runner result."""


@dataclass(frozen=True)
class Profile:
    system_image: str
    avd_device: str
    renderer: str
    boot_timeout_seconds: int
    shutdown_timeout_seconds: int
    width: int
    height: int
    density: int
    font_scale: str
    rotation: int
    animations: str


@dataclass(frozen=True)
class SdkTools:
    root: Path
    adb: Path
    emulator: Path
    avdmanager: Path
    sdkmanager: Path


@dataclass(frozen=True)
class CommandResult:
    command: tuple[str, ...]
    returncode: int
    output: str


def utc_now() -> str:
    return datetime.now(UTC).isoformat().replace("+00:00", "Z")


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Run the owned API 29 emulator against planner-selected Android instrumentation.",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=SCRIPT_DIR.parent,
        help="monorepo root; defaults to the parent of this tools directory",
    )
    parser.add_argument(
        "--sdk",
        type=Path,
        help="Android SDK root; defaults to ANDROID_SDK_ROOT then ANDROID_HOME",
    )
    parser.add_argument("--base", default="", help="Git base SHA; missing or unavailable bases use the full plan")
    parser.add_argument("--head", default="HEAD", help="Git head revision passed to the planner")
    parser.add_argument(
        "--mode",
        choices=("high", "low", "ci"),
        default="low",
        help="high is required for local runs; ci is restricted to GitHub Actions",
    )
    parser.add_argument(
        "--linux-ci",
        action="store_true",
        help="use the Linux CI Gradle flags with the planner-selected device lane",
    )
    parser.add_argument(
        "--test-class",
        help="focused diagnostic instrumentation class, optionally with #method",
    )
    parser.add_argument(
        "--task",
        action="append",
        default=[],
        metavar="TASK",
        help="focused diagnostic :module:connectedDebugAndroidTest task; repeatable",
    )
    parser.add_argument(
        "--build",
        action="store_true",
        help="run planner-selected build checks and Android-test assembly before instrumentation",
    )
    parser.add_argument(
        "--prepare-only",
        action="store_true",
        help="create, boot, configure, record, and remove the owned emulator without Gradle",
    )
    args = parser.parse_args(argv)

    if args.mode == "low":
        parser.error("--mode low is not available locally; choose explicit --mode high for local work")
    if args.mode == "ci" and os.environ.get("GITHUB_ACTIONS") != "true":
        parser.error("--mode ci is reserved for GitHub Actions (GITHUB_ACTIONS=true)")
    if args.linux_ci and (
        not sys.platform.startswith("linux") or args.build or args.prepare_only or args.task or args.test_class
    ):
        parser.error("--linux-ci requires Linux and the planner-selected device lane without diagnostic overrides")
    if args.test_class and not TEST_CLASS_PATTERN.fullmatch(args.test_class):
        parser.error("--test-class must be a Java/Kotlin qualified class, optionally followed by #method")
    for task in args.task:
        if not TASK_PATTERN.fullmatch(task) or not task.endswith(":connectedDebugAndroidTest"):
            parser.error("--task must be a :module:connectedDebugAndroidTest Gradle task")
    if args.prepare_only and (args.build or args.task or args.test_class):
        parser.error("--prepare-only cannot be combined with --build, --task, or --test-class")
    return args


def load_profile(path: Path) -> Profile:
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except OSError as error:
        raise RunnerError(f"Cannot read API 29 profile {path}: {error}") from error
    except json.JSONDecodeError as error:
        raise RunnerError(f"Invalid API 29 profile {path}: {error}") from error

    try:
        display = raw["display"]
        profile = Profile(
            system_image=str(raw["system_image"]),
            avd_device=str(raw["avd_device"]),
            renderer=str(raw["renderer"]),
            boot_timeout_seconds=int(raw["boot_timeout_seconds"]),
            shutdown_timeout_seconds=int(raw["shutdown_timeout_seconds"]),
            width=int(display["width"]),
            height=int(display["height"]),
            density=int(display["density"]),
            font_scale=str(display["font_scale"]),
            rotation=int(display["rotation"]),
            animations=str(display["animations"]),
        )
    except (KeyError, TypeError, ValueError) as error:
        raise RunnerError(f"Profile {path} has a missing or invalid required setting: {error}") from error

    if not profile.system_image.startswith("system-images;"):
        raise RunnerError("Profile system_image must be an SDK system-images package ID")
    if profile.width <= 0 or profile.height <= 0 or profile.density <= 0:
        raise RunnerError("Profile display width, height, and density must be positive")
    if profile.boot_timeout_seconds <= 0 or profile.shutdown_timeout_seconds <= 0:
        raise RunnerError("Profile boot and shutdown timeouts must be positive")
    return profile


def resolve_sdk(requested: Path | None) -> Path:
    if requested is not None:
        candidate = requested
    else:
        configured = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
        if not configured:
            raise RunnerError("Android SDK is not set. Pass --sdk PATH or set ANDROID_SDK_ROOT (or ANDROID_HOME).")
        candidate = Path(configured)
    sdk = candidate.expanduser().resolve()
    if not sdk.is_dir():
        raise RunnerError(f"Android SDK root does not exist: {sdk}")
    return sdk


def executable(path: Path, batch: bool = False) -> Path | None:
    candidates = (path, path.with_suffix(".bat")) if batch and os.name == "nt" else (path, path.with_suffix(".exe"))
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    return None


def newest_command_line_tool(sdk: Path, name: str) -> Path | None:
    root = sdk / "cmdline-tools"
    if not root.is_dir():
        return None
    preferred = executable(root / "latest" / "bin" / name, batch=True)
    if preferred:
        return preferred
    for directory in sorted((entry for entry in root.iterdir() if entry.is_dir()), reverse=True):
        candidate = executable(directory / "bin" / name, batch=True)
        if candidate:
            return candidate
    return None


def require_sdk_tools(sdk: Path, system_image: str) -> SdkTools:
    adb = executable(sdk / "platform-tools" / "adb")
    emulator = executable(sdk / "emulator" / "emulator")
    avdmanager = newest_command_line_tool(sdk, "avdmanager")
    sdkmanager = newest_command_line_tool(sdk, "sdkmanager")
    missing = [
        name
        for name, value in (
            ("platform-tools/adb", adb),
            ("emulator/emulator", emulator),
            ("cmdline-tools/*/bin/avdmanager", avdmanager),
            ("cmdline-tools/*/bin/sdkmanager", sdkmanager),
        )
        if value is None
    ]
    if missing:
        raise RunnerError(
            "Android SDK is missing required tools: "
            + ", ".join(missing)
            + ". Install Android command-line tools, platform-tools, and emulator; this runner never installs SDK packages."
        )

    image_directory = sdk.joinpath(*system_image.split(";"))
    if not (image_directory / "package.xml").is_file():
        raise RunnerError(
            f"Required API 29 system image is not installed: {system_image}. "
            f"Install it manually with {sdkmanager} --install {system_image!r}, then accept licenses outside this runner."
        )
    return SdkTools(sdk, adb, emulator, avdmanager, sdkmanager)


def package_revision(directory: Path) -> str | None:
    package_xml = directory / "package.xml"
    if not package_xml.is_file():
        return None
    try:
        root = element_tree.parse(package_xml).getroot()
    except (OSError, element_tree.ParseError):
        return None
    revision = next((element for element in root.iter() if element.tag.rsplit("}", 1)[-1] == "revision"), None)
    if revision is None:
        return None
    values = [
        (child.tag.rsplit("}", 1)[-1], (child.text or "").strip())
        for child in revision
        if (child.text or "").strip()
    ]
    if not values:
        return (revision.text or "").strip() or None
    parts = [value for name, value in values if name in {"major", "minor", "micro"}]
    preview = next((value for name, value in values if name == "preview"), "")
    rendered = ".".join(parts) if parts else ".".join(value for _, value in values)
    return f"{rendered}-preview{preview}" if preview and preview != "0" else rendered


def sdk_package_evidence(sdk: Path, profile: Profile) -> dict[str, dict[str, str | None]]:
    packages = {
        "system_image": (profile.system_image, sdk.joinpath(*profile.system_image.split(";"))),
        "emulator": ("emulator", sdk / "emulator"),
        "platform_tools": ("platform-tools", sdk / "platform-tools"),
    }
    return {
        name: {"id": package_id, "revision": package_revision(directory)}
        for name, (package_id, directory) in packages.items()
    }


def append_log(path: Path, text: str) -> None:
    with path.open("a", encoding="utf-8", newline="") as handle:
        handle.write(text)
        if not text.endswith("\n"):
            handle.write("\n")


def display_command(command: Iterable[str]) -> str:
    values = list(command)
    return subprocess.list2cmdline(values) if os.name == "nt" else " ".join(repr(value) if any(char.isspace() for char in value) else value for value in values)


def capture_command(
    command: Sequence[str],
    *,
    log: Path,
    cwd: Path | None,
    env: dict[str, str] | None,
    timeout: float,
    input_text: str | None = None,
) -> CommandResult:
    append_log(log, f"$ {display_command(command)}")
    try:
        completed = subprocess.run(
            list(command),
            cwd=cwd,
            env=env,
            input=input_text,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            check=False,
        )
    except subprocess.TimeoutExpired as error:
        output = error.stdout or ""
        if isinstance(output, bytes):
            output = output.decode(errors="replace")
        append_log(log, output)
        append_log(log, f"Command timed out after {timeout}s")
        raise RunnerError(f"Timed out after {timeout}s: {display_command(command)}") from error
    except OSError as error:
        raise RunnerError(f"Could not start {command[0]}: {error}") from error

    append_log(log, completed.stdout)
    append_log(log, f"[exit {completed.returncode}]")
    return CommandResult(tuple(command), completed.returncode, completed.stdout)


class _WindowsInvocationJob:
    """Fence one suspended invocation before it can create descendants."""

    def __init__(self) -> None:
        import ctypes
        from ctypes import wintypes

        # Native JOBOBJECT_EXTENDED_LIMIT_INFORMATION layout, including ABI alignment.
        class Basic(ctypes.Structure):
            _fields_ = [
                ("PerProcessUserTimeLimit", ctypes.c_longlong), ("PerJobUserTimeLimit", ctypes.c_longlong),
                ("LimitFlags", wintypes.DWORD), ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t), ("ActiveProcessLimit", wintypes.DWORD),
                ("Affinity", ctypes.c_size_t), ("PriorityClass", wintypes.DWORD), ("SchedulingClass", wintypes.DWORD),
            ]

        class IO(ctypes.Structure):
            _fields_ = [(name, ctypes.c_ulonglong) for name in (
                "ReadOperationCount", "WriteOperationCount", "OtherOperationCount",
                "ReadTransferCount", "WriteTransferCount", "OtherTransferCount",
            )]

        class Extended(ctypes.Structure):
            _fields_ = [
                ("BasicLimitInformation", Basic), ("IoInfo", IO), ("ProcessMemoryLimit", ctypes.c_size_t),
                ("JobMemoryLimit", ctypes.c_size_t), ("PeakProcessMemoryUsed", ctypes.c_size_t),
                ("PeakJobMemoryUsed", ctypes.c_size_t),
            ]

        class Accounting(ctypes.Structure):
            _fields_ = [
                ("TotalUserTime", ctypes.c_longlong), ("TotalKernelTime", ctypes.c_longlong),
                ("ThisPeriodTotalUserTime", ctypes.c_longlong), ("ThisPeriodTotalKernelTime", ctypes.c_longlong),
                ("TotalPageFaultCount", wintypes.DWORD), ("TotalProcesses", wintypes.DWORD),
                ("ActiveProcesses", wintypes.DWORD), ("TotalTerminatedProcesses", wintypes.DWORD),
            ]

        class ThreadEntry(ctypes.Structure):
            _fields_ = [
                ("dwSize", wintypes.DWORD), ("cntUsage", wintypes.DWORD), ("threadID", wintypes.DWORD),
                ("ownerProcessID", wintypes.DWORD), ("basePriority", wintypes.LONG),
                ("deltaPriority", wintypes.LONG), ("flags", wintypes.DWORD),
            ]

        self.ctypes = ctypes
        self.thread_entry = ThreadEntry
        self.accounting = Accounting
        self.api = ctypes.WinDLL("kernel32", use_last_error=True)
        self.api.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
        self.api.CreateJobObjectW.restype = wintypes.HANDLE
        self.api.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
        self.api.SetInformationJobObject.restype = wintypes.BOOL
        self.api.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
        self.api.AssignProcessToJobObject.restype = wintypes.BOOL
        self.api.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        self.api.OpenProcess.restype = wintypes.HANDLE
        self.api.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
        self.api.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
        self.api.Thread32First.argtypes = [wintypes.HANDLE, ctypes.POINTER(ThreadEntry)]
        self.api.Thread32First.restype = wintypes.BOOL
        self.api.Thread32Next.argtypes = self.api.Thread32First.argtypes
        self.api.Thread32Next.restype = wintypes.BOOL
        self.api.OpenThread.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        self.api.OpenThread.restype = wintypes.HANDLE
        self.api.GetProcessIdOfThread.argtypes = [wintypes.HANDLE]
        self.api.GetProcessIdOfThread.restype = wintypes.DWORD
        self.api.ResumeThread.argtypes = [wintypes.HANDLE]
        self.api.ResumeThread.restype = wintypes.DWORD
        self.api.TerminateJobObject.argtypes = [wintypes.HANDLE, wintypes.UINT]
        self.api.TerminateJobObject.restype = wintypes.BOOL
        self.api.QueryInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD)]
        self.api.QueryInformationJobObject.restype = wintypes.BOOL
        self.api.CloseHandle.argtypes = [wintypes.HANDLE]
        self.api.CloseHandle.restype = wintypes.BOOL
        # Unnamed, non-inheritable handle: only this owner can close the job.
        self.handle = None
        try:
            self.handle = self.api.CreateJobObjectW(None, None)
            if not self.handle:
                raise ctypes.WinError(ctypes.get_last_error())
            limits = Extended()
            limits.BasicLimitInformation.LimitFlags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE; no breakaway.
            if not self.api.SetInformationJobObject(self.handle, 9, ctypes.byref(limits), ctypes.sizeof(limits)):
                raise ctypes.WinError(ctypes.get_last_error())
        except BaseException as error:
            if self.handle:
                try:
                    self.close()
                except BaseException as cleanup_error:
                    error.add_note(f"Owned Windows job setup cleanup failed: {type(cleanup_error).__name__}")
            raise

    def _close_handle(self, handle: Any) -> None:
        primary_error = sys.exc_info()[1]
        try:
            if not self.api.CloseHandle(handle):
                raise self.ctypes.WinError(self.ctypes.get_last_error())
        except BaseException as error:
            if primary_error is None:
                raise
            primary_error.add_note(f"Owned Windows auxiliary handle close failed: {type(error).__name__}")

    def assign_and_resume(self, process: subprocess.Popen[str]) -> None:
        ctypes = self.ctypes
        handle = None
        try:
            handle = self.api.OpenProcess(0x0101, False, process.pid)  # PROCESS_SET_QUOTA | PROCESS_TERMINATE
            if not handle:
                raise ctypes.WinError(ctypes.get_last_error())
            if not self.api.AssignProcessToJobObject(self.handle, handle):
                raise ctypes.WinError(ctypes.get_last_error())
        finally:
            if handle:
                self._close_handle(handle)

        # Popen closes CreateProcess's primary-thread handle. Enumerate only this
        # fenced, suspended PID and fail closed if its primary thread is ambiguous.
        invalid_snapshot = ctypes.c_void_p(-1).value
        snapshot = None
        try:
            snapshot = self.api.CreateToolhelp32Snapshot(0x00000004, 0)  # TH32CS_SNAPTHREAD
            if snapshot == invalid_snapshot:
                raise ctypes.WinError(ctypes.get_last_error())
            thread_id = None
            entry = self.thread_entry()
            entry.dwSize = ctypes.sizeof(entry)
            if not self.api.Thread32First(snapshot, ctypes.byref(entry)):
                raise ctypes.WinError(ctypes.get_last_error())
            while True:
                if entry.dwSize < self.thread_entry.ownerProcessID.offset + 4:
                    raise RunnerError("Windows thread snapshot omitted process ownership")
                if entry.ownerProcessID == process.pid:
                    if thread_id is not None:
                        raise RunnerError("Owned suspended process has more than one initial thread")
                    thread_id = entry.threadID
                entry.dwSize = ctypes.sizeof(entry)
                if not self.api.Thread32Next(snapshot, ctypes.byref(entry)):
                    error = ctypes.get_last_error()
                    if error != 18:  # ERROR_NO_MORE_FILES
                        raise ctypes.WinError(error)
                    break
        finally:
            if snapshot is not None and snapshot != invalid_snapshot:
                self._close_handle(snapshot)
        if thread_id is None:
            raise RunnerError("Owned suspended process has no initial thread")
        thread = None
        try:
            thread = self.api.OpenThread(0x0802, False, thread_id)  # QUERY_LIMITED_INFORMATION | SUSPEND_RESUME
            if not thread:
                raise ctypes.WinError(ctypes.get_last_error())
            if self.api.GetProcessIdOfThread(thread) != process.pid:
                raise RunnerError("Windows initial-thread ownership changed before resume")
            previous_count = self.api.ResumeThread(thread)
            if previous_count == 0xFFFFFFFF:
                raise ctypes.WinError(ctypes.get_last_error())
            if previous_count != 1:
                raise RunnerError("Owned Windows initial thread did not resume from its creation fence")
        finally:
            if thread:
                self._close_handle(thread)

    def terminate(self) -> None:
        if self.handle is None:
            return
        if not self.api.TerminateJobObject(self.handle, 1):
            raise self.ctypes.WinError(self.ctypes.get_last_error())
        accounting = self.accounting()
        deadline = time.monotonic() + 10
        while True:
            if not self.api.QueryInformationJobObject(
                self.handle, 1, self.ctypes.byref(accounting), self.ctypes.sizeof(accounting), None,
            ):
                raise self.ctypes.WinError(self.ctypes.get_last_error())
            if accounting.ActiveProcesses == 0:
                return
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RunnerError("Owned Windows job members did not exit after bounded termination")
            time.sleep(min(0.05, remaining))

    def close(self) -> None:
        if self.handle is None:
            return
        termination_error = None
        try:
            self.terminate()
        except BaseException as error:
            termination_error = error
        finally:
            try:
                # KILL_ON_JOB_CLOSE is the final backstop even when accounting fails.
                if not self.api.CloseHandle(self.handle):
                    raise self.ctypes.WinError(self.ctypes.get_last_error())
                self.handle = None
            except BaseException as error:
                if termination_error is None:
                    termination_error = error
                else:
                    termination_error.add_note(f"Owned Windows job handle close also failed: {type(error).__name__}")
        if termination_error is not None:
            raise termination_error


def run_gradle(
    command: Sequence[str], *, cwd: Path, env: dict[str, str], log: Path,
    stop_on_test_failure: bool = False,
) -> int:
    append_log(log, f"$ {display_command(command)}")
    windows_job = None
    process = None
    cleanup_attempted = False

    def stop_owned_invocation() -> int:
        assert process is not None
        if windows_job:
            # Closing this retained handle kills descendants even after the leader exits.
            windows_job.close()
            # Assignment can fail while the owned child is still suspended outside the job.
            if process.poll() is None:
                process.kill()
        else:
            # This group was created by this Popen, not discovered by process name.
            shutdown_error = None
            try:
                try:
                    os.killpg(process.pid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    pass
            except BaseException as error:
                shutdown_error = error
                raise
            finally:
                # Finish the owned group even if its leader exited or grace was interrupted.
                try:
                    try:
                        os.killpg(process.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                except BaseException as error:
                    if shutdown_error is None:
                        shutdown_error = error
                        raise
                    shutdown_error.add_note(f"Owned POSIX group kill also failed: {type(error).__name__}")
                finally:
                    try:
                        returncode = process.wait(timeout=10)
                    except BaseException as error:
                        if shutdown_error is None:
                            if isinstance(error, subprocess.TimeoutExpired):
                                raise RunnerError(f"Owned Gradle invocation did not exit after bounded shutdown; see {log}") from error
                            raise
                        shutdown_error.add_note(f"Owned POSIX group reap also failed: {type(error).__name__}")
            return returncode
        try:
            return process.wait(timeout=10)
        except subprocess.TimeoutExpired as error:
            raise RunnerError(f"Owned Gradle invocation did not exit after bounded shutdown; see {log}") from error

    try:
        try:
            if stop_on_test_failure and os.name == "nt":
                windows_job = _WindowsInvocationJob()
            process = subprocess.Popen(
                list(command), cwd=cwd, env=env,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                text=True, encoding="utf-8", errors="replace", bufsize=1,
                # CREATE_SUSPENDED prevents spawn/exit until job assignment and ResumeThread.
                creationflags=(subprocess.CREATE_NEW_PROCESS_GROUP | 0x00000004) if windows_job else 0,
                start_new_session=stop_on_test_failure and os.name != "nt",
            )
            if windows_job:
                windows_job.assign_and_resume(process)
        except OSError as error:
            raise RunnerError(f"Could not start Gradle: {error}") from error
        assert process is not None
        assert process.stdout is not None
        first_test_failure = False
        with log.open("a", encoding="utf-8", newline="") as handle:
            for line in process.stdout:
                sys.stdout.write(line)
                sys.stdout.flush()
                handle.write(line)
                if stop_on_test_failure and ANDROID_TEST_FAILURE_PATTERN.fullmatch(_ANSI_SGR_PATTERN.sub("", line)):
                    first_test_failure = True
                    handle.flush()
                    break
        if first_test_failure:
            append_log(log, "First Android per-test FAILED record observed; stopping only the owned Gradle invocation.")
            cleanup_attempted = True
            returncode = stop_owned_invocation()
            append_log(log, f"[exit {returncode}; first Android test failure]")
            return 1
        returncode = process.wait()
        append_log(log, f"[exit {returncode}]")
        return returncode
    finally:
        primary_error = sys.exc_info()[1]
        cleanup_error = None
        try:
            # Ownership starts before launch and lasts through setup/success/error.
            if stop_on_test_failure and process is not None and not cleanup_attempted:
                stop_owned_invocation()
        except BaseException as error:
            cleanup_error = error
        try:
            if windows_job:
                windows_job.close()
        except BaseException as error:
            if cleanup_error is None:
                cleanup_error = error
            else:
                cleanup_error.add_note(f"Owned Windows job close also failed: {type(error).__name__}")
        try:
            # Also reclaim a suspended child if job assignment or termination failed.
            if windows_job and process is not None and process.poll() is None:
                process.kill()
                process.wait(timeout=10)
        except BaseException as error:
            if cleanup_error is None:
                cleanup_error = error
            else:
                cleanup_error.add_note(f"Owned Windows child cleanup also failed: {type(error).__name__}")
        try:
            if process is not None and process.stdout is not None:
                process.stdout.close()
        except BaseException as error:
            if cleanup_error is None:
                cleanup_error = error
            else:
                cleanup_error.add_note(f"Owned Gradle pipe close also failed: {type(error).__name__}")
        if cleanup_error is not None:
            if primary_error is None:
                raise cleanup_error
            primary_error.add_note(f"Owned invocation cleanup failed: {type(cleanup_error).__name__}")
            try:
                append_log(log, f"Owned invocation cleanup failed while preserving {type(primary_error).__name__}: {type(cleanup_error).__name__}")
            except BaseException as log_error:
                primary_error.add_note(f"Cleanup warning could not be recorded: {type(log_error).__name__}")


def clean_gradle_environment(sdk: Path, serial: str | None = None) -> dict[str, str]:
    env = os.environ.copy()
    env.pop("ANDROID_SERIAL", None)
    for key in tuple(env):
        if key.startswith("TSUYOMI_"):
            env.pop(key, None)
    env["ANDROID_SDK_ROOT"] = str(sdk)
    env["ANDROID_HOME"] = str(sdk)
    if serial is not None:
        env["ANDROID_SERIAL"] = serial
    return env


def batch_command(batch_file: Path, arguments: Sequence[str]) -> list[str]:
    command_processor = os.environ.get("COMSPEC", "cmd.exe")
    # arguments are planner-owned Gradle tasks/options, never unconstrained user text.
    return [command_processor, "/d", "/s", "/c", subprocess.list2cmdline([str(batch_file), *arguments])]


def gradle_wrapper(android_root: Path) -> Path:
    wrapper = android_root / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if not wrapper.is_file():
        raise RunnerError(f"Gradle Wrapper is missing: {wrapper}")
    return wrapper


def build_command(android_root: Path, mode: str, tasks: Sequence[str]) -> list[str]:
    options = ["--console=plain", "--stacktrace", "--dependency-verification=strict"]
    if mode == "ci":
        return [str(gradle_wrapper(android_root)), "--no-daemon", *options, *tasks]
    if os.name == "nt":
        runner = android_root / "tools" / ("Run-Gradle-High.bat" if mode == "high" else "Run-Gradle-Low.bat")
        if not runner.is_file():
            raise RunnerError(f"Gradle resource runner is missing: {runner}")
        return batch_command(runner, [*options, *tasks])
    if mode == "high":
        return [str(gradle_wrapper(android_root)), f"--max-workers={os.cpu_count() or 1}", "--parallel", *options, *tasks]
    return [str(gradle_wrapper(android_root)), "--max-workers=2", "--no-parallel", "--no-daemon", *options, *tasks]


def instrumentation_command(android_root: Path, tasks: Sequence[str], test_class: str | None, mode: str) -> list[str]:
    command = [str(gradle_wrapper(android_root))]
    if mode != "high":
        command.append("--no-daemon")
    command.extend(
        (
            "--console=plain",
            "--stacktrace",
            "--dependency-verification=strict",
            "--max-workers=1",
            "--no-parallel",
        )
    )
    if test_class:
        command.append(f"-Pandroid.testInstrumentationRunnerArguments.class={test_class}")
    command.extend(tasks)
    if os.name == "nt":
        return batch_command(Path(command[0]), command[1:])
    return command


def unique_port() -> int:
    candidates = list(range(5554, 5682, 2))
    start = secrets.randbelow(len(candidates))
    for index in range(len(candidates)):
        port = candidates[(start + index) % len(candidates)]
        sockets: list[socket.socket] = []
        try:
            for candidate in (port, port + 1):
                listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                listener.bind(("127.0.0.1", candidate))
                sockets.append(listener)
        except OSError:
            continue
        finally:
            for listener in sockets:
                listener.close()
        return port
    raise RunnerError("No paired even emulator port is available in 5554-5682")


def temp_emulator_environment(sdk: Path, home: Path) -> dict[str, str]:
    env = os.environ.copy()
    env.pop("ANDROID_SERIAL", None)
    for key in tuple(env):
        if key.startswith("TSUYOMI_"):
            env.pop(key, None)
    env["ANDROID_SDK_ROOT"] = str(sdk)
    env["ANDROID_HOME"] = str(sdk)
    env["ANDROID_AVD_HOME"] = str(home / "avd")
    env["ANDROID_EMULATOR_HOME"] = str(home / "emulator")
    return env


def create_avd(tools: SdkTools, profile: Profile, name: str, env: dict[str, str], log: Path) -> None:
    Path(env["ANDROID_AVD_HOME"]).mkdir(parents=True, exist_ok=True)
    Path(env["ANDROID_EMULATOR_HOME"]).mkdir(parents=True, exist_ok=True)
    result = capture_command(
        [
            str(tools.avdmanager),
            "create",
            "avd",
            "--force",
            "--name",
            name,
            "--package",
            profile.system_image,
            "--device",
            profile.avd_device,
        ],
        log=log,
        cwd=None,
        env=env,
        timeout=90,
        input_text="no\n",
    )
    if result.returncode != 0:
        raise RunnerError(f"avdmanager could not create owned AVD {name}; see {log}")


def require_renderer(tools: SdkTools, profile: Profile, env: dict[str, str], log: Path) -> None:
    result = capture_command(
        [str(tools.emulator), "-help-gpu"],
        log=log,
        cwd=None,
        env=env,
        timeout=30,
    )
    if result.returncode != 0 or profile.renderer not in result.output:
        raise RunnerError(
            f"Installed emulator does not advertise required renderer {profile.renderer!r}. "
            "Install a compatible emulator package or change the shared profile deliberately; no renderer fallback is allowed."
        )


def require_kvm(tools: SdkTools, env: dict[str, str], log: Path) -> None:
    if not os.access("/dev/kvm", os.R_OK | os.W_OK):
        raise RunnerError("Linux API 29 instrumentation requires read/write access to /dev/kvm.")
    result = capture_command(
        [str(tools.emulator), "-accel-check"], log=log, cwd=None, env=env, timeout=30,
    )
    if result.returncode != 0:
        raise RunnerError(f"Emulator KVM acceleration is unavailable; see {log}")


def start_emulator(
    tools: SdkTools,
    profile: Profile,
    name: str,
    port: int,
    env: dict[str, str],
    log: Path,
) -> subprocess.Popen[str]:
    command = [
        str(tools.emulator),
        "-avd",
        name,
        "-port",
        str(port),
        "-no-window",
        "-no-audio",
        "-no-boot-anim",
        "-no-snapshot",
        "-no-snapshot-save",
        "-wipe-data",
        "-gpu",
        profile.renderer,
        "-skin",
        f"{profile.width}x{profile.height}",
        "-dpi-device",
        str(profile.density),
    ]
    if sys.platform.startswith("linux"):
        command.extend(("-accel", "on"))
    append_log(log, f"$ {display_command(command)}")
    try:
        with log.open("a", encoding="utf-8", newline="") as handle:
            return subprocess.Popen(command, env=env, stdout=handle, stderr=subprocess.STDOUT, text=True)
    except OSError as error:
        raise RunnerError(f"Could not start owned emulator: {error}") from error


def adb(
    tools: SdkTools,
    serial: str,
    arguments: Sequence[str],
    *,
    env: dict[str, str],
    log: Path,
    timeout: float = 10,
) -> CommandResult:
    return capture_command(
        [str(tools.adb), "-s", serial, *arguments],
        log=log,
        cwd=None,
        env=env,
        timeout=timeout,
    )


def owned_avd_name(
    tools: SdkTools, serial: str, env: dict[str, str], log: Path, *, timeout: float = 10,
) -> str | None:
    result = adb(tools, serial, ("emu", "avd", "name"), env=env, log=log, timeout=timeout)
    if result.returncode != 0:
        return None
    lines = [line.strip() for line in result.output.splitlines() if line.strip()]
    if lines[-1:] == ["OK"]:
        lines.pop()
    return lines[0] if len(lines) == 1 else None


def require_owned_avd(
    tools: SdkTools, serial: str, expected_name: str, env: dict[str, str], log: Path,
    *, timeout: float = 10,
) -> None:
    actual_name = owned_avd_name(tools, serial, env, log, timeout=timeout)
    if actual_name != expected_name:
        raise RunnerError(
            f"Refusing device operation: serial {serial} reported AVD {actual_name!r}, expected owned AVD {expected_name!r}."
        )


def wait_for_boot(
    tools: SdkTools,
    process: subprocess.Popen[str],
    serial: str,
    expected_name: str,
    profile: Profile,
    env: dict[str, str],
    log: Path,
    *,
    deadline: float | None = None,
) -> None:
    """Wait without mutating the device; boot_completed alone is not user readiness."""
    deadline = deadline if deadline is not None else time.monotonic() + profile.boot_timeout_seconds
    transport_errors = {
        f"{prefix} {message}"
        for prefix in ("error:", "adb:", f"{tools.adb.name}:")
        for message in ("closed", "device offline", f"device '{serial}' not found")
    }

    def query(arguments: Sequence[str]) -> str | None:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise RunnerError(f"Owned emulator boot deadline expired; see {log}")
        result = adb(tools, serial, arguments, env=env, log=log, timeout=min(5, remaining))
        output = result.output.strip()
        if result.returncode != 0:
            if output in transport_errors:
                return None
            raise RunnerError(f"Unexpected boot query failure: {output!r}; see {log}")
        return output

    while time.monotonic() < deadline:
        exited = process.poll()
        if exited is not None:
            raise RunnerError(f"Owned emulator process exited before boot with status {exited}; see {log}")
        state = query(("get-state",))
        if state == "device":
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RunnerError(f"Owned emulator boot identity deadline expired; see {log}")
            require_owned_avd(tools, serial, expected_name, env, log, timeout=min(5, remaining))
            boot = query(("shell", "getprop", "sys.boot_completed"))
            if boot == "1":
                user_state = query(("shell", "am", "get-started-user-state", "0"))
                if user_state == "RUNNING_UNLOCKED":
                    return
                if user_state not in (None, "BOOTING", "RUNNING_LOCKED", "RUNNING_UNLOCKING"):
                    raise RunnerError(f"Unexpected user 0 boot state: {user_state!r}; see {log}")
            elif boot not in (None, "", "0"):
                raise RunnerError(f"Unexpected sys.boot_completed: {boot!r}; see {log}")
        elif state not in (None, "offline"):
            raise RunnerError(f"Unexpected adb boot state: {state!r}; see {log}")
        time.sleep(min(2, max(0, deadline - time.monotonic())))
    raise RunnerError(f"Owned emulator did not boot with user 0 unlocked within {profile.boot_timeout_seconds}s; see {log}")


def prepare_runtime(
    tools: SdkTools,
    process: subprocess.Popen[str],
    serial: str,
    expected_name: str,
    profile: Profile,
    env: dict[str, str],
    log: Path,
    *,
    deadline: float | None = None,
    receipt: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Initialize the pinned userdebug runtime once, before app/test dispatch."""
    started = time.monotonic()
    boot_deadline = deadline if deadline is not None else started + profile.boot_timeout_seconds
    phase_deadline = boot_deadline
    receipt = receipt if receipt is not None else {}
    receipt.update({"phase": "prerequisites", "root_requests": 0, "stop_requests": [], "start_requests": []})

    def command(arguments: Sequence[str]) -> CommandResult:
        if process.poll() is not None:
            raise RunnerError(f"Owned emulator exited during runtime preparation; see {log}")
        remaining = phase_deadline - time.monotonic()
        if remaining <= 0:
            raise RunnerError(f"Runtime preparation deadline expired in {receipt['phase']}; see {log}")
        return adb(tools, serial, arguments, env=env, log=log, timeout=min(10, remaining))

    def query(arguments: Sequence[str]) -> str:
        result = command(arguments)
        if result.returncode != 0:
            raise RunnerError(f"Runtime preparation command failed: {result.output.strip()!r}; see {log}")
        return result.output.strip()

    def bind_identity() -> None:
        remaining = phase_deadline - time.monotonic()
        if remaining <= 0:
            raise RunnerError(f"Runtime preparation identity deadline expired; see {log}")
        require_owned_avd(tools, serial, expected_name, env, log, timeout=min(10, remaining))

    def heap_properties() -> dict[str, str]:
        return {
            name: query(("shell", "getprop", name))
            for name in ("dalvik.vm.heapsize", "dalvik.vm.heapgrowthlimit", "dalvik.vm.heapstartsize", "dalvik.vm.extra-opts")
        }

    def runtime_processes() -> tuple[dict[str, dict[str, int]], set[int]]:
        output = query(("shell", "ps", "-A", "-o", "PID,PPID,NAME"))
        lines = output.splitlines()
        if not lines or lines[0].split() != ["PID", "PPID", "NAME"]:
            raise RunnerError(f"Unexpected runtime process table: {output!r}; see {log}")
        runtime: dict[str, dict[str, int]] = {}
        pids: set[int] = set()
        for line in lines[1:]:
            fields = line.split(maxsplit=2)
            if len(fields) != 3 or not fields[0].isdigit() or not fields[1].isdigit():
                raise RunnerError(f"Unexpected runtime process row: {line!r}; see {log}")
            pid, parent = int(fields[0]), int(fields[1])
            pids.add(pid)
            name = fields[2]
            if (name in ("zygote64", "zygote") and parent == 1) or name == "system_server":
                role = {"zygote64": "zygote", "zygote": "zygote_secondary", "system_server": "system_server"}[name]
                if role in runtime:
                    raise RunnerError(f"Multiple runtime processes for {role}; see {log}")
                runtime[role] = {"pid": pid, "ppid": parent}
        return runtime, pids

    bind_identity()
    capability = {name: query(("shell", "getprop", name)) for name in ("ro.build.type", "ro.debuggable", "ro.zygote")}
    receipt["capability"] = capability
    if capability != {"ro.build.type": "userdebug", "ro.debuggable": "1", "ro.zygote": "zygote64_32"}:
        raise RunnerError(f"Runtime preparation requires the pinned debuggable userdebug zygote64_32 image: {capability!r}")
    if query(("shell", "getprop", "sys.boot_completed")) != "1" or query(("shell", "am", "get-started-user-state", "0")) != "RUNNING_UNLOCKED":
        raise RunnerError("Runtime preparation requires completed boot and user 0 RUNNING_UNLOCKED")
    before = heap_properties()
    receipt["properties_before"] = before
    if not before["dalvik.vm.heapsize"]:
        raise RunnerError("Pinned image has not published dalvik.vm.heapsize; refusing runtime initialization")

    receipt["phase"] = "root"
    root_started = time.monotonic()
    phase_deadline = min(boot_deadline, root_started + 20)
    receipt["root_requests"] = 1
    root = command(("root",))
    receipt["root_output"] = root.output
    receipt["root_returncode"] = root.returncode
    root_transport_closed = root.returncode == 1 and root.output == "adb: unable to connect for root: closed\n"
    receipt["root_transport_closed"] = root_transport_closed
    # This exact closure leaves acknowledgement unknown; only the UID probe proves root.
    # Normal and empty exit-0 replies use the same bounded probe, never another request.
    if not root_transport_closed and (
        root.returncode != 0 or root.output.strip() not in ("", "restarting adbd as root", "adbd is already running as root")
    ):
        raise RunnerError(f"Pinned image adb root denied or unexpected: {root.output.strip()!r}; see {log}")
    transport_errors = {
        f"{prefix} {message}"
        for prefix in ("error:", "adb:", f"{tools.adb.name}:")
        for message in ("closed", "device offline", f"device '{serial}' not found")
    }
    while True:
        uid = command(("shell", "id", "-u"))
        output = uid.output.strip()
        if uid.returncode == 0 and output == "0":
            break
        if not ((uid.returncode == 0 and output == "2000") or (uid.returncode != 0 and output in transport_errors)):
            raise RunnerError(f"Unexpected root transition result: {output!r}; see {log}")
        time.sleep(min(0.25, max(0, phase_deadline - time.monotonic())))
    receipt["shell_uid"] = 0
    receipt["root_seconds"] = round(time.monotonic() - root_started, 3)
    phase_deadline = boot_deadline
    bind_identity()
    receipt["properties_after_root"] = heap_properties()
    if receipt["properties_after_root"] != before:
        raise RunnerError("Image heap properties changed during root transition; refusing runtime initialization")

    old, _ = runtime_processes()
    services = ("zygote", "zygote_secondary")
    if set(old) != {*services, "system_server"} or old["system_server"]["ppid"] != old["zygote"]["pid"]:
        raise RunnerError(f"Expected init-owned primary/secondary and primary-owned system_server: {old!r}")
    receipt["runtime_before"] = old
    for service in services:
        if query(("shell", "getprop", f"init.svc.{service}")) != "running":
            raise RunnerError(f"Expected running pinned init service {service}; see {log}")

    runtime_started = time.monotonic()
    phase_deadline = min(boot_deadline, runtime_started + 60)
    receipt["phase"] = "stopping_runtime"
    # Installed /init.zygote64_32.rc: primary onrestart does not cycle secondary;
    # secondary onrestart restarts primary. Use stop/start, not restart hooks, and
    # stop secondary before primary; neither may start until BOTH are fully gone.
    for service in reversed(services):
        receipt["stop_requests"].append(service)
        if query(("shell", "stop", service)):
            raise RunnerError(f"Unexpected stop acknowledgement for {service}; see {log}")
    old_pids = {entry["pid"] for entry in old.values()}
    while True:
        states = {service: query(("shell", "getprop", f"init.svc.{service}")) for service in services}
        runtime, pids = runtime_processes()
        receipt["stopped_service_states"] = states
        if all(state == "stopped" for state in states.values()) and not old_pids.intersection(pids) and not runtime:
            break
        if any(state not in ("running", "stopping", "stopped") for state in states.values()):
            raise RunnerError(f"Unexpected init stop states: {states!r}; see {log}")
        time.sleep(min(0.25, max(0, phase_deadline - time.monotonic())))
    receipt["old_runtime_stopped"] = True
    receipt["stop_seconds"] = round(time.monotonic() - runtime_started, 3)
    receipt["phase"] = "retiring_framework_publications"
    retirement_started = time.monotonic()
    retirement: dict[str, Any] = {}
    receipt["publication_retirement"] = retirement
    # Early system-context creation accepts no display service, but a dead old
    # display Binder throws before new services start. PID exit alone is not
    # servicemanager publication retirement; activity must retire as well.
    while True:
        publications = {name: query(("shell", "service", "check", name)) for name in ("display", "activity")}
        observation = {
            "states": publications,
            "elapsed_seconds": round(time.monotonic() - retirement_started, 3),
        }
        retirement.setdefault("first", observation)
        retirement["last"] = observation
        for name, output in publications.items():
            if output not in (f"Service {name}: found", f"Service {name}: not found"):
                raise RunnerError(f"Unexpected stopped framework publication {name}: {output!r}; see {log}")
        if all(output == f"Service {name}: not found" for name, output in publications.items()):
            break
        retirement["last_found"] = observation
        time.sleep(min(0.25, max(0, phase_deadline - time.monotonic())))
    receipt["publication_retirement_seconds"] = round(time.monotonic() - retirement_started, 3)
    bind_identity()
    receipt["phase"] = "starting_runtime"
    for service in services:
        receipt["start_requests"].append(service)
        if query(("shell", "start", service)):
            raise RunnerError(f"Unexpected start acknowledgement for {service}; see {log}")

    observed: dict[str, dict[str, int]] = {}
    receipt["runtime_after"] = observed
    while True:
        runtime, pids = runtime_processes()
        if old_pids.intersection(pids):
            raise RunnerError("Old runtime PID reappeared after orderly stop; refusing readiness")
        for role, entry in observed.items():
            if runtime.get(role) != entry:
                raise RunnerError(f"New runtime {role} exited or was replaced during readiness; see {log}")
        observed.update(runtime)
        states = {service: query(("shell", "getprop", f"init.svc.{service}")) for service in services}
        if any(state not in ("running", "stopped") for state in states.values()):
            raise RunnerError(f"Unexpected init start states: {states!r}; see {log}")
        if set(runtime) == {*services, "system_server"} and all(state == "running" for state in states.values()):
            if runtime["system_server"]["ppid"] != runtime["zygote"]["pid"]:
                raise RunnerError(f"New system_server is not a child of the new primary: {runtime!r}")
            activity = query(("shell", "service", "check", "activity"))
            if activity == "Service activity: found":
                user_query = command(("shell", "am", "get-started-user-state", "0"))
                user_state = user_query.output.strip()
                receipt["activity_query"] = {"returncode": user_query.returncode, "output": user_query.output}
                if user_query.returncode == 224 and user_state == "cmd: Failure calling service activity: Broken pipe (32)":
                    # Android 10 cmd returns Binder DEAD_OBJECT (-EPIPE -> exit 224).
                    # Publication can expose an unavailable Binder, not a callable service.
                    # Keep this query pending ONLY while the new runtime remains identical.
                    current_runtime, _ = runtime_processes()
                    receipt["activity_dead_object"] = {
                        **receipt["activity_query"], "runtime_after_query": current_runtime,
                    }
                    if current_runtime != observed:
                        raise RunnerError(f"New runtime exited or changed after activity DEAD_OBJECT: {current_runtime!r}; see {log}")
                    user_state = None
                elif user_query.returncode != 0:
                    raise RunnerError(f"Runtime activity readiness command failed: {user_state!r}; see {log}")
                receipt["user_state"] = user_state
                if user_state == "RUNNING_UNLOCKED":
                    package = query(("shell", "cmd", "package", "path", "--user", "0", "android"))
                    receipt["package_query"] = package
                    if not package.startswith("package:/") or not package.endswith("/framework-res.apk") or "\n" in package:
                        raise RunnerError(f"Unexpected user 0 framework package query: {package!r}; see {log}")
                    break
                if user_state not in (None, "BOOTING", "RUNNING_LOCKED", "RUNNING_UNLOCKING"):
                    raise RunnerError(f"Unexpected restarted user 0 state: {user_state!r}; see {log}")
            elif activity != "Service activity: not found":
                raise RunnerError(f"Unexpected activity service query: {activity!r}; see {log}")
        time.sleep(min(0.25, max(0, phase_deadline - time.monotonic())))
    receipt["properties_after"] = heap_properties()
    if receipt["properties_after"] != before:
        raise RunnerError("Image heap properties changed during runtime initialization")
    bind_identity()
    final_runtime, _ = runtime_processes()
    if final_runtime != observed:
        raise RunnerError(f"Prepared runtime changed before handoff: {final_runtime!r}; see {log}")
    receipt["runtime_seconds"] = round(time.monotonic() - runtime_started, 3)
    receipt["total_seconds"] = round(time.monotonic() - started, 3)
    receipt["phase"] = "ready"
    return receipt


def configure_emulator(
    tools: SdkTools,
    serial: str,
    expected_name: str,
    profile: Profile,
    env: dict[str, str],
    log: Path,
) -> None:
    require_owned_avd(tools, serial, expected_name, env, log)
    display_commands = (
        (("shell", "wm", "size", f"{profile.width}x{profile.height}"), "display size"),
        (("shell", "wm", "density", str(profile.density)), "display density"),
    )
    for command, label in display_commands:
        result = adb(tools, serial, command, env=env, log=log)
        if result.returncode != 0:
            raise RunnerError(f"Could not configure owned emulator {label}; see {log}")
    settings = (
        ("system", "font_scale", profile.font_scale),
        ("system", "accelerometer_rotation", "0"),
        ("system", "user_rotation", str(profile.rotation)),
        ("global", "window_animation_scale", profile.animations),
        ("global", "transition_animation_scale", profile.animations),
        ("global", "animator_duration_scale", profile.animations),
    )
    for namespace, key, value in settings:
        result = adb(
            tools,
            serial,
            ("shell", "settings", "put", namespace, key, value),
            env=env,
            log=log,
        )
        if result.returncode != 0:
            raise RunnerError(f"Could not configure owned emulator setting {namespace}/{key}; see {log}")
    # Restarting zygote leaves prior netIds in netd; when both cellular (100) and Wi-Fi (101)
    # collide with EEXIST, ConnectivityService stays at "Active default network: none" until
    # Wi-Fi reconnects on the next netId.
    net_started = time.monotonic()
    net_deadline = net_started + 30.0
    wifi_cycled = False
    last_default = "unknown"
    while True:
        conn = adb(tools, serial, ("shell", "dumpsys", "connectivity"), env=env, log=log)
        if conn.returncode != 0:
            raise RunnerError(f"Could not inspect owned emulator connectivity; see {log}")
        match = re.search(r"Active default network:\s*(\S+)", conn.output)
        last_default = match.group(1) if match else "missing"
        if last_default.isdigit():
            break
        now = time.monotonic()
        if now >= net_deadline:
            raise RunnerError(
                f"Owned emulator had no active default network after zygote restart (last={last_default!r}); see {log}"
            )
        if not wifi_cycled and now - net_started >= 6.0:
            wifi_cycled = True
            disable = adb(tools, serial, ("shell", "svc", "wifi", "disable"), env=env, log=log)
            if disable.returncode != 0:
                raise RunnerError(f"Could not disable owned emulator Wi-Fi; see {log}")
            rules = adb(tools, serial, ("shell", "ip", "rule", "list"), env=env, log=log)
            if rules.returncode != 0:
                raise RunnerError(f"Could not inspect owned emulator ip rules; see {log}")
            stale_ids = sorted({
                int(mark, 16) & 0xFFFF
                for mark in re.findall(r"\bfwmark\s+0x([0-9a-fA-F]+)/0x[0-9a-fA-F]*ffff\b", rules.output)
                if int(mark, 16) & 0xFFFF >= 100
            })
            for net_id in stale_ids:
                destroyed = adb(tools, serial, ("shell", "ndc", "network", "destroy", str(net_id)), env=env, log=log)
                out = destroyed.output.strip()
                if destroyed.returncode != 0 and "No such file or directory" not in out:
                    raise RunnerError(f"Could not destroy orphaned netd network {net_id}: {out!r}; see {log}")
            enable = adb(tools, serial, ("shell", "svc", "wifi", "enable"), env=env, log=log)
            if enable.returncode != 0:
                raise RunnerError(f"Could not enable owned emulator Wi-Fi; see {log}")
        time.sleep(1.0)


def device_evidence(
    tools: SdkTools,
    serial: str,
    expected_name: str,
    env: dict[str, str],
    adb_log: Path,
    settings_log: Path,
    webview_log: Path,
    fingerprint_log: Path,
) -> dict[str, Any]:
    require_owned_avd(tools, serial, expected_name, env, adb_log)
    probes = {
        "avd_name": ("emu", "avd", "name"),
        "wm_size": ("shell", "wm", "size"),
        "wm_density": ("shell", "wm", "density"),
        "font_scale": ("shell", "settings", "get", "system", "font_scale"),
        "user_rotation": ("shell", "settings", "get", "system", "user_rotation"),
        "window_animation_scale": ("shell", "settings", "get", "global", "window_animation_scale"),
        "transition_animation_scale": ("shell", "settings", "get", "global", "transition_animation_scale"),
        "animator_duration_scale": ("shell", "settings", "get", "global", "animator_duration_scale"),
    }
    resolved: dict[str, str] = {}
    rendered: list[str] = []
    for label, command in probes.items():
        result = adb(tools, serial, command, env=env, log=adb_log)
        if result.returncode != 0:
            raise RunnerError(f"Could not inspect owned emulator setting {label}; see {adb_log}")
        value = result.output.strip()
        resolved[label] = value
        rendered.extend((f"[{label}]", value, ""))
    settings_log.write_text("\n".join(rendered), encoding="utf-8")

    webview = adb(tools, serial, ("shell", "dumpsys", "webviewupdate"), env=env, log=adb_log, timeout=20)
    system_fingerprint = adb(
        tools,
        serial,
        ("shell", "getprop", "ro.build.fingerprint"),
        env=env,
        log=adb_log,
        timeout=20,
    )
    properties = adb(tools, serial, ("shell", "getprop"), env=env, log=adb_log, timeout=20)
    webview_log.write_text(webview.output, encoding="utf-8")
    fingerprint_log.write_text(properties.output, encoding="utf-8")
    if webview.returncode != 0 or system_fingerprint.returncode != 0 or properties.returncode != 0:
        raise RunnerError(f"Could not capture WebView or system fingerprint evidence; see {adb_log}")
    return {
        "settings": resolved,
        "webview_dumpsys": webview.output,
        "system_fingerprint": system_fingerprint.output.strip(),
    }


def stop_emulator(
    tools: SdkTools,
    process: subprocess.Popen[str] | None,
    serial: str | None,
    expected_name: str | None,
    env: dict[str, str] | None,
    adb_log: Path | None,
    timeout_seconds: int,
) -> str | None:
    if process is None or process.poll() is not None:
        return None

    verified = False
    if serial and expected_name and env and adb_log:
        try:
            actual_name = owned_avd_name(tools, serial, env, adb_log)
        except RunnerError as error:
            append_log(adb_log, f"Could not verify owned AVD during cleanup: {error}")
        else:
            verified = actual_name == expected_name
            if verified:
                try:
                    adb(tools, serial, ("emu", "kill"), env=env, log=adb_log, timeout=10)
                except RunnerError as error:
                    append_log(adb_log, f"Owned AVD shutdown command failed: {error}")
                else:
                    try:
                        process.wait(timeout=timeout_seconds)
                        return None
                    except subprocess.TimeoutExpired:
                        append_log(adb_log, "Owned AVD did not stop after adb emu kill; terminating its owned process handle.")
            else:
                append_log(adb_log, "AVD identity guard failed; refusing adb shutdown and terminating only this runner's Popen handle.")

    # This object is the process handle created by start_emulator, never a discovered process.
    process.terminate()
    try:
        process.wait(timeout=10)
    except subprocess.TimeoutExpired:
        process.kill()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            return "Owned emulator process did not exit after terminate/kill"
    return None if verified else "Owned emulator required direct process termination after identity verification was unavailable"


def unique_tasks(tasks: Iterable[str]) -> tuple[str, ...]:
    return tuple(dict.fromkeys(tasks))

def instrumentation_precompile_tasks(tasks: Iterable[str]) -> tuple[str, ...]:
    precompile: list[str] = []
    for task in tasks:
        module = task.removesuffix(":connectedDebugAndroidTest")
        precompile.extend((f"{module}:assembleDebug", f"{module}:assembleDebugAndroidTest"))
    return unique_tasks(precompile)


def git_capture(repo_root: Path, arguments: Sequence[str]) -> bytes:
    command = ["git", "-C", str(repo_root), *arguments]
    try:
        result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30, check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise RunnerError(f"Could not run Git for local worktree planning: {error}") from error
    if result.returncode != 0:
        detail = result.stderr.decode(errors="replace").strip()
        raise RunnerError(f"Git worktree planning failed ({display_command(command)}): {detail}")
    return result.stdout


def nul_paths(output: bytes) -> list[str]:
    return [path.replace("\\", "/") for path in output.decode(errors="replace").split("\0") if path]


def planner_evidence(repo_root: Path, base: str, head: str, mode: str) -> tuple[AndroidCiPlan, dict[str, Any]]:
    if mode != "ci" and head != "HEAD":
        raise RunnerError("Local worktree overlay requires --head HEAD; use --mode ci for an immutable non-HEAD revision.")

    try:
        resolved_head = git_capture(repo_root, ("rev-parse", "--verify", f"{head}^{{commit}}")).decode(errors="replace").strip()
    except RunnerError:
        if mode != "ci":
            raise
        resolved_head = None
    paths, fallback_full = git_paths(repo_root, base, head)
    tracked_dirty_paths: list[str] = []
    untracked_paths: list[str] = []
    if mode != "ci":
        tracked_dirty_paths = nul_paths(git_capture(repo_root, ("diff", "--name-only", "-z", "HEAD", "--")))
        untracked_paths = nul_paths(git_capture(repo_root, ("ls-files", "--others", "--exclude-standard", "-z")))
        paths = sorted(set(paths).union(tracked_dirty_paths, untracked_paths))

    plan = plan_for_paths(repo_root, paths, force_full=fallback_full)
    return plan, {
        "base": base or None,
        "head": head,
        "resolved_head": resolved_head,
        "fallback_full": fallback_full,
        "paths": paths,
        "worktree_overlay": {
            "enabled": mode != "ci",
            "tracked_dirty_paths": tracked_dirty_paths,
            "untracked_paths": untracked_paths,
            "local_dirty_paths": sorted(set(tracked_dirty_paths).union(untracked_paths)),
        },
        "production_changed": plan.production_changed,
        "dependency_changed": plan.dependency_changed,
        "reasons": list(plan.reasons),
    }


def write_evidence(path: Path, evidence: dict[str, Any]) -> None:
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(evidence, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    temporary.replace(path)


def host_evidence() -> dict[str, str]:
    return {
        "system": platform.system(),
        "release": platform.release(),
        "version": platform.version(),
        "machine": platform.machine(),
        "python": sys.version.split()[0],
    }


def version_evidence(tools: SdkTools, env: dict[str, str], log: Path) -> dict[str, str]:
    versions: dict[str, str] = {}
    for label, command in (
        ("java", ("java", "-version")),
        ("emulator", (str(tools.emulator), "-no-window", "-version")),
    ):
        try:
            result = capture_command(command, log=log, cwd=None, env=env, timeout=30)
        except RunnerError as error:
            versions[label] = f"unavailable: {error}"
        else:
            versions[label] = result.output.strip()
    return versions


def main(argv: Sequence[str] | None = None) -> int:
    args = parse_args(argv)
    repo_root = args.repo_root.expanduser().resolve()
    android_root = repo_root / "tsuyomi-android"
    if not repo_root.is_dir() or not android_root.is_dir():
        print(f"API 29 runner failed: --repo-root must contain tsuyomi-android: {repo_root}", file=sys.stderr)
        return 1
    profile_path = SCRIPT_DIR / "android_api29_profile.json"
    run_id = f"tsuyomi-ci-{datetime.now(UTC):%Y%m%dT%H%M%SZ}-{secrets.token_hex(4)}"
    run_directory = android_root / "build" / "api29-ci" / run_id
    gradle_mode = "ci" if args.linux_ci else args.mode
    run_directory.mkdir(parents=True, exist_ok=True)
    run_started = time.monotonic()

    focused_diagnostic = bool(args.task or args.test_class)
    full_preflight = bool(args.build and not args.prepare_only and not focused_diagnostic)
    scope = (
        "prepare_only"
        if args.prepare_only
        else "focused_diagnostic"
        if focused_diagnostic
        else "planner_selected_preflight"
        if full_preflight
        else "planner_selected_instrumentation"
    )
    evidence_path = run_directory / "environment.json"
    evidence: dict[str, Any] = {
        "schema_version": 1,
        "run_id": run_id,
        "started_at": utc_now(),
        "repo_root": str(repo_root),
        "android_root": str(android_root),
        "mode": args.mode,
        "gradle_mode": gradle_mode,
        "scope": scope,
        "full_gate": full_preflight,
        "invocation": {
            "base": args.base or None,
            "head": args.head,
            "build": args.build,
            "prepare_only": args.prepare_only,
            "test_class": args.test_class,
            "task_override": list(args.task),
        },
        "host": host_evidence(),
        "logs": {
            "runner": "runner.log",
            "versions": "versions.log",
            "build": "build.log",
            "instrumentation": "instrumentation.log",
            "emulator": "emulator.log",
            "adb": "adb.log",
            "device_settings": "device-settings.txt",
            "webview": "webview.txt",
            "system_fingerprint": "system-fingerprint.txt",
        },
        "timings_seconds": {},
        "exit_status": None,
        "failure": None,
    }

    runner_log = run_directory / "runner.log"
    versions_log = run_directory / "versions.log"
    adb_log = run_directory / "adb.log"
    emulator_log = run_directory / "emulator.log"
    build_log = run_directory / "build.log"
    instrumentation_log = run_directory / "instrumentation.log"
    temp_home: Path | None = None
    emulator_process: subprocess.Popen[str] | None = None
    tools: SdkTools | None = None
    emulator_env: dict[str, str] | None = None
    serial: str | None = None
    avd_name: str | None = None
    profile: Profile | None = None
    exit_status = 1

    try:
        if not repo_root.is_dir() or not android_root.is_dir():
            raise RunnerError(f"--repo-root must contain tsuyomi-android: {repo_root}")
        profile = load_profile(profile_path)
        sdk = resolve_sdk(args.sdk)
        tools = require_sdk_tools(sdk, profile.system_image)
        plan, selected_plan = planner_evidence(repo_root, args.base, args.head, args.mode)
        selected_tasks = unique_tasks(args.task or plan.instrumentation_tasks)
        precompile_tasks = instrumentation_precompile_tasks(selected_tasks)
        if args.build:
            precompile_tasks = unique_tasks((*precompile_tasks, *plan.build_tasks))
        evidence["planner"] = selected_plan
        evidence["tasks"] = {
            "planner_build": list(plan.build_tasks),
            "precompile": list(precompile_tasks),
            "instrumentation": list(selected_tasks),
        }
        evidence["profile"] = {
            "system_image": profile.system_image,
            "avd_device": profile.avd_device,
            "renderer": profile.renderer,
            "display": {
                "width": profile.width,
                "height": profile.height,
                "density": profile.density,
                "font_scale": profile.font_scale,
                "rotation": profile.rotation,
                "animations": profile.animations,
            },
            "boot_timeout_seconds": profile.boot_timeout_seconds,
            "shutdown_timeout_seconds": profile.shutdown_timeout_seconds,
        }
        evidence["sdk"] = {
            "root": str(sdk),
            "packages": sdk_package_evidence(sdk, profile),
            "tools": {
                "adb": str(tools.adb),
                "emulator": str(tools.emulator),
                "avdmanager": str(tools.avdmanager),
                "sdkmanager": str(tools.sdkmanager),
            },
        }
        version_env = clean_gradle_environment(sdk)
        evidence["versions"] = version_evidence(tools, version_env, versions_log)
        write_evidence(evidence_path, evidence)
        if sys.platform.startswith("linux") and (selected_tasks or args.prepare_only):
            require_kvm(tools, version_env, emulator_log)

        if not args.prepare_only and precompile_tasks:
            command = build_command(android_root, gradle_mode, precompile_tasks)
            evidence.setdefault("commands", []).append({"phase": "precompile", "command": list(command)})
            write_evidence(evidence_path, evidence)
            phase_started = time.monotonic()
            result = run_gradle(command, cwd=android_root, env=clean_gradle_environment(sdk), log=build_log)
            evidence["timings_seconds"]["precompile"] = round(time.monotonic() - phase_started, 3)
            write_evidence(evidence_path, evidence)
            if result != 0:
                raise RunnerError(f"Pre-instrumentation compilation failed; see {build_log}")

        if not args.prepare_only and not selected_tasks:
            append_log(runner_log, "Planner selected no instrumentation tasks; no emulator was started.")
            exit_status = 0
            return exit_status

        phase_started = time.monotonic()
        temp_home = Path(tempfile.mkdtemp(prefix="tsuyomi-ci-avd-"))
        emulator_env = temp_emulator_environment(sdk, temp_home)
        avd_name = run_id
        port = unique_port()
        serial = f"emulator-{port}"
        evidence["avd"] = {
            "name": avd_name,
            "serial": serial,
            "port": port,
            "temporary_home": str(temp_home),
            "headless": True,
            "snapshots": "disabled",
            "fresh_application_state": True,
        }
        write_evidence(evidence_path, evidence)

        require_renderer(tools, profile, emulator_env, emulator_log)
        create_avd(tools, profile, avd_name, emulator_env, emulator_log)
        # Initialize the host daemon before boot queries classify device transport errors.
        adb_server = capture_command(
            [str(tools.adb), "start-server"],
            log=adb_log, cwd=None, env=emulator_env, timeout=10,
        )
        if adb_server.returncode != 0:
            raise RunnerError(f"Could not start adb server; see {adb_log}")
        emulator_process = start_emulator(tools, profile, avd_name, port, emulator_env, emulator_log)
        boot_deadline = time.monotonic() + profile.boot_timeout_seconds
        wait_for_boot(tools, emulator_process, serial, avd_name, profile, emulator_env, adb_log, deadline=boot_deadline)
        evidence["runtime_preparation"] = {}
        evidence["runtime_preparation"] = prepare_runtime(
            tools, emulator_process, serial, avd_name, profile, emulator_env, adb_log,
            deadline=boot_deadline, receipt=evidence["runtime_preparation"],
        )
        write_evidence(evidence_path, evidence)
        configure_emulator(tools, serial, avd_name, profile, emulator_env, adb_log)
        device = device_evidence(
            tools,
            serial,
            avd_name,
            emulator_env,
            adb_log,
            run_directory / "device-settings.txt",
            run_directory / "webview.txt",
            run_directory / "system-fingerprint.txt",
        )
        evidence["resolved_device_settings"] = device["settings"]
        evidence["webview_dumpsys"] = device["webview_dumpsys"]
        evidence["system_fingerprint"] = device["system_fingerprint"]
        write_evidence(evidence_path, evidence)
        evidence["timings_seconds"]["emulator_prepare"] = round(time.monotonic() - phase_started, 3)

        if not args.prepare_only:
            command = instrumentation_command(android_root, selected_tasks, args.test_class, gradle_mode)
            evidence.setdefault("commands", []).append({"phase": "instrumentation", "command": list(command)})
            write_evidence(evidence_path, evidence)
            phase_started = time.monotonic()
            result = run_gradle(
                command,
                cwd=android_root,
                env=clean_gradle_environment(sdk, serial=serial),
                log=instrumentation_log,
                stop_on_test_failure=True,
            )
            evidence["timings_seconds"]["instrumentation"] = round(time.monotonic() - phase_started, 3)
            write_evidence(evidence_path, evidence)
            if result != 0:
                raise RunnerError(f"Instrumentation phase failed; see {instrumentation_log}")

        exit_status = 0
    except KeyboardInterrupt:
        evidence["failure"] = "Interrupted"
        exit_status = 130
        print("API 29 runner interrupted; preserving evidence.", file=sys.stderr)
    except RunnerError as error:
        evidence["failure"] = str(error)
        print(f"API 29 runner failed: {error}", file=sys.stderr)
    except Exception as error:  # Preserve unexpected failures in evidence too.
        evidence["failure"] = f"Unexpected {type(error).__name__}: {error}"
        print(f"API 29 runner failed unexpectedly: {type(error).__name__}: {error}", file=sys.stderr)
    finally:
        if tools and emulator_process and emulator_process.poll() is None and serial and avd_name and emulator_env:
            try:
                require_owned_avd(tools, serial, avd_name, emulator_env, adb_log)
                captured = adb(tools, serial, ("logcat", "-d", "-t", "3000"), env=emulator_env, log=adb_log, timeout=20)
                (run_directory / "logcat.txt").write_text(captured.output, encoding="utf-8")
                evidence["logs"]["logcat"] = "logcat.txt"
            except (RunnerError, OSError) as error:
                evidence["logcat_warning"] = str(error)
        if tools and profile:
            cleanup_error = stop_emulator(
                tools,
                emulator_process,
                serial,
                avd_name,
                emulator_env,
                adb_log,
                profile.shutdown_timeout_seconds,
            )
            if cleanup_error:
                append_log(runner_log, cleanup_error)
                evidence["cleanup_warning"] = cleanup_error
                if exit_status == 0:
                    evidence["failure"] = cleanup_error
                    exit_status = 1
        if temp_home is not None:
            try:
                shutil.rmtree(temp_home)
                evidence["temporary_avd_home_removed"] = True
            except OSError as error:
                message = f"Could not remove owned temporary AVD home {temp_home}: {error}"
                append_log(runner_log, message)
                evidence["temporary_avd_home_removed"] = False
                evidence["cleanup_warning"] = message
                if exit_status == 0:
                    evidence["failure"] = message
                    exit_status = 1
        evidence["timings_seconds"]["total"] = round(time.monotonic() - run_started, 3)
        evidence["finished_at"] = utc_now()
        evidence["exit_status"] = exit_status
        write_evidence(evidence_path, evidence)
        print(f"API 29 evidence: {evidence_path} (exit {exit_status})")

    return exit_status


if __name__ == "__main__":
    raise SystemExit(main())
