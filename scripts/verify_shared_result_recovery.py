"""소유 EXR와 작은 PNG로 새 PostgreSQL·직접 JVM의 장애 경계를 검증한다."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import time

from measure_result_storage import generated_bytes, rss_bytes

REPOSITORY = Path(__file__).resolve().parents[1]
EXPECTED_SHA = "478dacf717ab199f08d882b50e298baae5f7f86686b60a2feba2951a3a126f85"
EXPECTED_BYTES = 16794033
ISSUE = "143"


def identity_labels(run):
    return {"io.rendergrid.issue": ISSUE, "io.rendergrid.run": run, "io.rendergrid.disposable": "true"}


def prepare(run, source):
    if not re.fullmatch(r"[a-f0-9]{32}", run):
        raise ValueError("새 run ID는 32자리 소문자16진수여야 합니다.")
    root = REPOSITORY / "data/issue143" / run
    if root.exists() or any(path.is_symlink() or path.is_junction() for path in (root, root.parent, root.parent.parent)):
        raise ValueError("기존 경로나 링크를 검증 대상으로 쓰지 않습니다.")
    if shutil.disk_usage(REPOSITORY).free < 8 * 1024**3:
        raise ValueError("전용 검증에 필요한 여유 공간8GiB가 없습니다.")
    if source.name != "medium.exr" or source.is_symlink() or source.parent.is_symlink() or source.parent.is_junction():
        raise ValueError("기존 소유 입력 경로가 유효하지 않습니다.")
    owner = source.parent.parent
    if owner.is_symlink() or owner.is_junction() or (owner / ".issue134-owned").read_text() != "0608926cd2f249caba9976841f7bc29b":
        raise ValueError("승인된 기존 자기 입력 표식이 아닙니다.")
    if source.stat().st_size != EXPECTED_BYTES:
        raise ValueError("입력 크기가 기존 증거와 다릅니다.")
    with source.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != EXPECTED_SHA:
            raise ValueError("입력 SHA가 기존 증거와 다릅니다.")
    root.mkdir(parents=True)
    (root / ".issue143-owned").write_text(run)
    shutil.copyfile(source, root / "fixture.exr")
    return root


def owned(info, run, identifier):
    labels = info.get("Config", {}).get("Labels", {})
    mounts = info.get("Mounts", [])
    return (info.get("Id") == identifier and labels.get("io.rendergrid.issue") == ISSUE
            and labels.get("io.rendergrid.run") == run and labels.get("io.rendergrid.disposable") == "true"
            and len(mounts) == 1 and mounts[0].get("Type") == "tmpfs"
            and mounts[0].get("Destination") == "/var/lib/postgresql/data")


def main(arguments=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--source-input", type=Path, required=True)
    parser.add_argument("--classpath-file", type=Path, required=True)
    parser.add_argument("--prior-run", help="이미 중단된 자기 run의 실제 시간·생성량을 합산합니다.")
    args = parser.parse_args(arguments)
    start = time.monotonic()
    prior_seconds = 0
    prior_bytes = 0
    if args.prior_run:
        if not re.fullmatch(r"[a-f0-9]{32}", args.prior_run):
            raise ValueError("이전 run ID가 유효하지 않습니다.")
        prior_root = REPOSITORY / "data/issue143" / args.prior_run
        if prior_root.is_symlink() or prior_root.is_junction() or (prior_root / ".issue143-owned").read_text() != args.prior_run:
            raise ValueError("이전 자기 run 표식이 다릅니다.")
        prior = json.loads((prior_root / "run-evidence.json").read_text())
        prior_seconds = prior["elapsedSeconds"]
        prior_bytes = prior["generatedBytesAtEnd"] + prior["dbTmpfsMiB"] * 1024**2
        if not 0 <= prior_seconds < 870 or not 0 <= prior_bytes < 4 * 1024**3:
            raise ValueError("이전 실행이 이미 예산을 초과했습니다.")
    deadline = start + 870 - prior_seconds
    root = prepare(args.run_id, args.source_input)
    database = "rendergrid_issue143_" + args.run_id
    container = "rendergrid-issue143-" + args.run_id
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0)); port = reservation.getsockname()[1]
    env = {**os.environ, "POSTGRES_PASSWORD": secrets.token_urlsafe(24), "INTERNAL_API_TOKEN": secrets.token_urlsafe(24),
           "TEST_DB_URL": f"jdbc:postgresql://127.0.0.1:{port}/{database}"}
    env["TEST_DB_PASSWORD"] = env["POSTGRES_PASSWORD"]
    evidence = {"runId": args.run_id, "startedAt": datetime.now(timezone.utc).isoformat(), "budgetSeconds": 900,
                "budgetGeneratedBytes": 4 * 1024**3, "dbMemoryMiB": 512, "dbCpu": 0.5, "dbTmpfsMiB": 128,
                "inputBytes": EXPECTED_BYTES, "inputSha256": EXPECTED_SHA, "containerRemoved": False,
                "conservativeLogicalGeneratedBoundBytes": 128 * 1024**2 + EXPECTED_BYTES * 8, "toolHashes": {}}
    evidence["priorAttemptSeconds"] = prior_seconds
    evidence["priorAttemptConservativeGeneratedBoundBytes"] = prior_bytes
    for path in ("scripts/verify_shared_result_recovery.py",
                 "server/src/test/java/io/rendergrid/server/diagnostics/SharedResultAdapter.java",
                 "server/src/test/java/io/rendergrid/server/diagnostics/SharedResultRecoveryProbe.java"):
        evidence["toolHashes"][path] = hashlib.sha256((REPOSITORY / path).read_bytes()).hexdigest()
    identifier = None
    process = None
    primary = None

    def command(values, timeout=30):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("전용 검증 전체 시간 초과입니다.")
        result = subprocess.run(values, env=env, capture_output=True, text=True, encoding="utf-8", timeout=min(remaining, timeout))
        if result.returncode:
            raise RuntimeError("전용 명령이 실패했습니다: " + values[0])
        return result.stdout.strip()

    try:
        if command(["docker", "container", "ls", "-a", "--filter", "name=^/" + container + "$", "--format", "{{.ID}}"]):
            raise RuntimeError("같은 이름의 기존 컨테이너가 있어 중단합니다.")
        label_arguments = [argument for key, label_value in identity_labels(args.run_id).items() for argument in ("--label", key + "=" + label_value)]
        identifier = command(["docker", "run", "--pull", "never", "--rm", "-d", "--name", container,
                *label_arguments, "--memory", "512m", "--cpus", "0.5", "--pids-limit", "128",
                "--mount", "type=tmpfs,destination=/var/lib/postgresql/data,tmpfs-size=134217728",
                "-p", f"127.0.0.1:{port}:5432", "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=" + database, "postgres:17-alpine"])
        if not owned(json.loads(command(["docker", "inspect", identifier]))[0], args.run_id, identifier):
            raise RuntimeError("전용 컨테이너의 ID·라벨·mount가 다릅니다.")
        for _ in range(50):
            try:
                command(["docker", "exec", identifier, "pg_isready", "-U", "postgres", "-d", database]); break
            except RuntimeError:
                time.sleep(0.2)
        else:
            raise RuntimeError("전용 DB 준비 실패입니다.")
        values = ["-Xmx512m", "-XX:ActiveProcessorCount=2", "-cp", args.classpath_file.read_text(encoding="utf-8").strip(),
                  "io.rendergrid.server.diagnostics.SharedResultRecoveryProbe", str(root), args.run_id]
        argfile = root / "java.args"
        argfile.write_text("\n".join('"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"' for value in values), encoding="utf-8")
        with (root / "private-process.log").open("wb") as log:
            process = subprocess.Popen([shutil.which("java") or "java", "@" + str(argfile)], stdout=log, stderr=subprocess.STDOUT, env=env)
            peak = 0
            while process.poll() is None:
                peak = max(peak, rss_bytes(process))
                if time.monotonic() > deadline or peak > 1536 * 1024**2 or generated_bytes(root) + prior_bytes > 4 * 1024**3 - 128 * 1024**2:
                    raise RuntimeError("전용 검증의 시간·관측 RSS·파일 상한을 초과했습니다.")
                time.sleep(0.05)
            evidence["processExitCode"] = process.returncode
            evidence["sampledCombinedRssPeakBytes"] = peak
            if process.returncode:
                raise RuntimeError("공유 전달 smoke가 실패했습니다.")
        evidence["status"] = "PASS_TRUSTED_LOCAL_SHARED_POC"
    except Exception as failure:
        primary = failure
        evidence["status"] = "FAIL_OR_BLOCKED"
        evidence["errorType"] = type(failure).__name__
        raise
    finally:
        cleanup = []
        if process is not None:
            try:
                if process.poll() is None:
                    process.kill()
                process.wait(timeout=10)
            except Exception as failure:
                cleanup.append(failure)
        if identifier is not None:
            try:
                info = json.loads(subprocess.run(["docker", "inspect", identifier], capture_output=True, text=True, timeout=10).stdout)[0]
                if not owned(info, args.run_id, identifier):
                    raise RuntimeError("정리 시 소유권이 달라 자원을 건드리지 않습니다.")
                subprocess.run(["docker", "rm", "-f", identifier], check=True, capture_output=True, timeout=15)
                evidence["containerRemoved"] = True
            except Exception as failure:
                cleanup.append(failure)
        evidence["elapsedSeconds"] = time.monotonic() - start
        evidence["generatedBytesAtEnd"] = generated_bytes(root)
        evidence["cleanupErrorTypes"] = [type(failure).__name__ for failure in cleanup]
        (root / "run-evidence.json").write_text(json.dumps(evidence, indent=2))
        if cleanup:
            raise ExceptionGroup("전용 검증 정리 실패입니다.", ([primary] if primary else []) + cleanup)


if __name__ == "__main__":
    main()
