"""자신이 새로 만든 PostgreSQL과 JVM만 사용해 기존 제품 HTTP 전송 경로를 유한 측정한다."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import time

from measure_result_storage import FILE_LIMIT, REPOSITORY, generated_bytes, new_root, rss_bytes


def owned_container(info, run, identifier):
    """이 run에서 반환받은 컨테이너 ID·라벨·비영속 mount를 모두 확인한다."""
    labels = info.get("Config", {}).get("Labels", {})
    mounts = info.get("Mounts", [])
    return (info.get("Id") == identifier and labels.get("io.rendergrid.issue") == "134"
            and labels.get("io.rendergrid.run") == run and labels.get("io.rendergrid.disposable") == "true"
            and len(mounts) == 1 and mounts[0].get("Type") == "tmpfs"
            and mounts[0].get("Destination") == "/var/lib/postgresql/data")


def copy_owned_inputs(root, source_run):
    if len(source_run) != 32 or any(char not in "0123456789abcdef" for char in source_run):
        raise ValueError("기존 자기 run 식별자가 유효하지 않습니다.")
    if source_run != "0608926cd2f249caba9976841f7bc29b":
        raise ValueError("현재 승인된 기존 입력 run만 재사용할 수 있습니다.")
    source = REPOSITORY / "data/issue134" / source_run
    if source.is_symlink() or source.is_junction() or (source / "inputs").is_symlink() or (source / "inputs").is_junction() or (source / ".issue134-owned").read_text() != source_run:
        raise ValueError("기존 자기 입력 소유권 표식이 다릅니다.")
    reference = json.loads((REPOSITORY / "docs/verification/result-transfer-134-evidence.json").read_text())["inputs"]["inputs"]
    (root / "inputs").mkdir()
    for item in reference:
        path = source / "inputs" / item["name"]
        if path.is_symlink() or path.is_junction() or not path.is_file() or path.stat().st_size != item["bytes"] or path.stat().st_size > 20 * 1024**2:
            raise ValueError("기존 자기 입력 파일 크기 또는 종류가 다릅니다.")
        with path.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != item["sha256"]:
                raise ValueError("기존 입력 SHA가 커밋된 증거와 다릅니다.")
        shutil.copyfile(path, root / "inputs" / item["name"])
    return reference


def main(arguments=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--source-run", required=True)
    parser.add_argument("--classpath-file", type=Path, required=True)
    args = parser.parse_args(arguments)
    root = new_root(REPOSITORY, args.run_id)
    (root / ".issue134-http-owned").write_text(args.run_id)
    start = time.monotonic()
    deadline = start + 870
    container = "rendergrid-issue134-" + args.run_id
    database = "rendergrid_issue134_" + args.run_id
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0)); port = reservation.getsockname()[1]
    environment = {**os.environ, "POSTGRES_PASSWORD": secrets.token_urlsafe(24), "INTERNAL_API_TOKEN": secrets.token_urlsafe(24),
                   "TEST_DB_URL": f"jdbc:postgresql://127.0.0.1:{port}/{database}"}
    environment["TEST_DB_PASSWORD"] = environment["POSTGRES_PASSWORD"]
    evidence = {"runId": args.run_id, "startedAt": datetime.now(timezone.utc).isoformat(),
                "budgetSeconds": 900, "budgetGeneratedBytes": FILE_LIMIT, "dbMemoryMiB": 512, "dbCpu": 0.5,
                "dbTmpfsMiB": 256, "javaHeapMiB": 768, "serverClientShareJvm": True,
                "databaseContainerRemoved": False, "toolHashes": {}}
    for relative in ("scripts/measure_result_http.py", "server/src/test/java/io/rendergrid/server/diagnostics/HttpResultTransferProbe.java"):
        evidence["toolHashes"][relative] = hashlib.sha256((REPOSITORY / relative).read_bytes()).hexdigest()
    identifier = None
    process = None
    primary_failure = None

    def command(values, timeout=30):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("전용 HTTP 측정 전체 시간 초과입니다.")
        result = subprocess.run(values, capture_output=True, text=True, encoding="utf-8", env=environment, timeout=min(remaining, timeout))
        if result.returncode:
            raise RuntimeError("전용 명령 실패: " + values[0])
        return result.stdout.strip()

    def inspect():
        return json.loads(command(["docker", "inspect", identifier]))[0]

    try:
        evidence["inputs"] = copy_owned_inputs(root, args.source_run)
        # 입력4개·순차3회·일반/중복/후보·동시2개 및 DB tmpfs 상한을 모두 보수적으로 예약한다.
        projected = 256 * 1024**2 + 16 * sum(item["bytes"] for item in evidence["inputs"]) + 4 * 20 * 1024**2
        if projected > FILE_LIMIT:
            raise ValueError("예상 누적 파일 예산이 상한을 넘습니다.")
        evidence["conservativeLogicalGeneratedBoundBytes"] = projected
        if command(["docker", "container", "ls", "-a", "--filter", "name=^/" + container + "$", "--format", "{{.ID}}"]):
            raise RuntimeError("같은 이름의 기존 컨테이너가 있습니다.")
        identifier = command(["docker", "run", "--pull", "never", "--rm", "-d", "--name", container,
                "--label", "io.rendergrid.issue=134", "--label", "io.rendergrid.run=" + args.run_id,
                "--label", "io.rendergrid.disposable=true", "--memory", "512m", "--cpus", "0.5", "--pids-limit", "128",
                "--mount", "type=tmpfs,destination=/var/lib/postgresql/data,tmpfs-size=268435456",
                "-p", f"127.0.0.1:{port}:5432", "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=" + database, "postgres:17-alpine"])
        if not owned_container(inspect(), args.run_id, identifier):
            raise RuntimeError("전용 DB 소유권과 mount를 입증하지 못했습니다.")
        for _ in range(50):
            try:
                command(["docker", "exec", identifier, "pg_isready", "-U", "postgres", "-d", database]); break
            except RuntimeError:
                time.sleep(0.2)
        else:
            raise RuntimeError("전용 DB가 준비되지 않았습니다.")
        classpath = args.classpath_file.read_text().strip()
        values = ["-Xmx768m", "-XX:ActiveProcessorCount=2", "-cp", classpath,
                  "io.rendergrid.server.diagnostics.HttpResultTransferProbe", str(root), args.run_id]
        argfile = root / "http-java.args"
        argfile.write_text("\n".join('"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"' for value in values))
        with (root / "http.private.log").open("wb") as log:
            process = subprocess.Popen([shutil.which("java") or "java", "@" + str(argfile)], stdout=log, stderr=subprocess.STDOUT, env=environment)
            peak = 0
            while process.poll() is None:
                peak = max(peak, rss_bytes(process))
                if time.monotonic() > deadline or peak > 1536 * 1024**2 or generated_bytes(root) > FILE_LIMIT - 256 * 1024**2:
                    raise RuntimeError("전용 측정의 시간/관측 RSS/파일 상한을 초과했습니다.")
                time.sleep(0.05)
            evidence["processExitCode"] = process.returncode
            evidence["sampledCombinedJvmRssPeakBytes"] = peak
            if process.returncode:
                raise RuntimeError("HTTP 측정 JVM이 실패했습니다.")
        evidence["status"] = "PASS_REAL_HTTP_WITH_DATABASE_FIXTURE"
    except Exception as failure:
        primary_failure = failure
        evidence["status"] = "BLOCKED"
        evidence["errorType"] = type(failure).__name__
        raise
    finally:
        cleanup_errors = []
        if process is not None:
            try:
                if process.poll() is None:
                    process.kill()
                process.wait(timeout=10)
            except Exception as failure:
                cleanup_errors.append(failure)
        if identifier is not None:
            try:
                info = json.loads(subprocess.run(["docker", "inspect", identifier], capture_output=True, text=True, timeout=10).stdout)[0]
                if not owned_container(info, args.run_id, identifier):
                    raise RuntimeError("정리 시 소유권이 다르므로 컨테이너를 건드리지 않습니다.")
                subprocess.run(["docker", "rm", "-f", identifier], check=True, capture_output=True, timeout=15)
                evidence["databaseContainerRemoved"] = True
            except Exception as failure:
                cleanup_errors.append(failure)
        evidence["elapsedSeconds"] = time.monotonic() - start
        evidence["generatedBytesAtEnd"] = generated_bytes(root)
        evidence["cleanupErrorTypes"] = [type(failure).__name__ for failure in cleanup_errors]
        (root / "http-run.json").write_text(json.dumps(evidence, indent=2))
        if cleanup_errors:
            raise ExceptionGroup("전용 검증 정리 오류입니다.", ([primary_failure] if primary_failure else []) + cleanup_errors)


if __name__ == "__main__":
    main()
