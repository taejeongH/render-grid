"""새 전용 루트에서만 Blender 입력과 제품 저장 연산을 유한 측정한다. DB와 Docker는 기동하지 않는다."""

import argparse
import ctypes
from ctypes import wintypes
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import time


REPOSITORY = Path(__file__).resolve().parents[1]
FILE_LIMIT = 4 * 1024**3
TIME_LIMIT = 900


def new_root(repository, run_id):
    if not re.fullmatch(r"[a-f0-9]{32}", run_id):
        raise ValueError("run ID는 32자리 소문자 16진수여야 합니다.")
    root = repository / "data/issue134" / run_id
    if root.exists() or any(path.is_symlink() or path.is_junction() for path in (root.parent, root.parent.parent)):
        raise ValueError("이미 존재하거나 링크인 측정 경로는 사용하지 않습니다.")
    if shutil.disk_usage(repository).free < 8 * 1024**3:
        raise ValueError("여유 공간 8GiB를 확보해야 합니다.")
    root.mkdir(parents=True)
    (root / ".issue134-owned").write_text(run_id, encoding="ascii")
    return root


def generated_bytes(root):
    total = 0
    for path in root.rglob("*"):
        if path.is_symlink() or path.is_junction():
            raise ValueError("전용 측정 루트에 링크가 생성됐습니다.")
        if path.is_file():
            total += path.stat().st_size
    return total


def rss_bytes(process):
    """자신이 만든 Windows 자식의 RSS만 읽는다. 권한 실패를 0으로 숨기지 않는다."""
    class Counters(ctypes.Structure):
        _fields_ = [("cb", wintypes.DWORD), ("faults", wintypes.DWORD),
                    ("peak", ctypes.c_size_t), ("rss", ctypes.c_size_t)] + [
                        ("reserved" + str(index), ctypes.c_size_t) for index in range(6)]
    counters = Counters()
    counters.cb = ctypes.sizeof(counters)
    psapi = ctypes.WinDLL("psapi", use_last_error=True)
    method = psapi.GetProcessMemoryInfo
    method.argtypes = [wintypes.HANDLE, ctypes.c_void_p, wintypes.DWORD]
    method.restype = wintypes.BOOL
    if not method(wintypes.HANDLE(int(process._handle)), ctypes.byref(counters), counters.cb):
        raise ctypes.WinError(ctypes.get_last_error())
    return counters.rss


def run_owned(command, root, label, deadline, seconds, memory_limit):
    peak = 0
    start = time.monotonic()
    with (root / (label + ".private.log")).open("wb") as log:
        process = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
        try:
            while process.poll() is None:
                if time.monotonic() > min(deadline, start + seconds):
                    raise TimeoutError("전용 프로세스 시간 예산을 초과했습니다.")
                peak = max(peak, rss_bytes(process))
                if peak > memory_limit or generated_bytes(root) > FILE_LIMIT:
                    raise RuntimeError("메모리 관측 또는 생성 파일 예산을 초과했습니다.")
                time.sleep(0.05)
            if process.returncode:
                raise RuntimeError("전용 측정 프로세스 실패: " + label)
        finally:
            if process.poll() is None:
                process.kill()
            process.wait(timeout=10)
    return {"label": label, "elapsedSeconds": time.monotonic() - start, "sampledRssPeakBytes": peak,
            "rssSampleMillis": 50, "exitCode": process.returncode}


def main(arguments=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--blender", type=Path, required=True)
    parser.add_argument("--classpath-file", type=Path, required=True)
    args = parser.parse_args(arguments)
    root = new_root(REPOSITORY, args.run_id)
    started = time.monotonic()
    deadline = time.monotonic() + TIME_LIMIT - 20
    evidence = {"runId": args.run_id, "budgetSeconds": TIME_LIMIT, "budgetGeneratedBytes": FILE_LIMIT,
                "startedAt": datetime.now(timezone.utc).isoformat(),
                "database": "BLOCKED_DOCKER_ENGINE_UNAVAILABLE", "processes": [], "toolHashes": {}}
    for relative in ("scripts/measure_result_storage.py", "scripts/create_transfer_inputs.py",
                     "server/src/test/java/io/rendergrid/server/diagnostics/ResultTransferCostProbe.java"):
        evidence["toolHashes"][relative] = hashlib.sha256((REPOSITORY / relative).read_bytes()).hexdigest()
    try:
        evidence["processes"].append(run_owned([str(args.blender), "--background", "--factory-startup",
                "--disable-autoexec", "-t", "2", "--python", str(REPOSITORY / "scripts/create_transfer_inputs.py"),
                "--", str(root)], root, "inputs", deadline, 90, 1024**3))
        classpath = args.classpath_file.read_text(encoding="utf-8").strip()
        values = ["-Xmx512m", "-XX:ActiveProcessorCount=2", "-cp", classpath,
                  "io.rendergrid.server.diagnostics.ResultTransferCostProbe", str(root), args.run_id]
        argfile = root / "java.args"
        argfile.write_text("\n".join('"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"' for value in values), encoding="utf-8")
        evidence["processes"].append(run_owned([shutil.which("java") or "java", "@" + str(argfile)], root,
                "storage", deadline, 240, 1024**3))
        evidence["status"] = "PASS_STORAGE_ONLY"
    except Exception as failure:
        evidence["status"] = "BLOCKED"
        evidence["errorType"] = type(failure).__name__
        raise
    finally:
        evidence["generatedBytesAtEnd"] = generated_bytes(root)
        evidence["elapsedSeconds"] = time.monotonic() - started
        (root / "run-evidence.json").write_text(json.dumps(evidence, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
