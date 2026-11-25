"""새 전용 DB와 소형 자식 JVM 3개의 저장 경계만 검증한다. 운영 환경에서는 실행하지 않는다."""

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import time

from diagnose_file_ownership import Snapshot, diagnose
from export_file_ownership import collect_database, collect_worker, names, verified_container


REPOSITORY = Path(__file__).resolve().parents[1]


def now():
    return datetime.now(timezone.utc).isoformat()


def main(arguments=None):
    parser = argparse.ArgumentParser(description="새 issue133 전용 환경에서만 실행하는 유한 검증입니다.")
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--classpath-file", type=Path, required=True)
    args = parser.parse_args(arguments)
    container, database = names(args.run_id)
    root = REPOSITORY / "data/issue133/followup" / args.run_id
    if root.exists() or shutil.disk_usage(REPOSITORY).free < 2 * 1024**3:
        raise RuntimeError("검증 루트가 이미 있거나 여유 공간 2GiB를 확보하지 못했습니다.")
    root.mkdir(parents=True)
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    # 종료 확인·전용 컨테이너 회수에 30초를 남긴다.
    deadline = time.monotonic() + 570
    started = time.monotonic()
    evidence = {"runId": args.run_id, "startedAt": now(), "scope": "DISPOSABLE_DB_AND_JAVA_BOUNDARY_DOUBLES",
                "budgetSeconds": 600, "dbMemoryMiB": 512, "dbCpus": 0.5, "dbTmpfsMiB": 128,
                "port": port, "cases": [], "processStops": [], "productionCodeChanged": False}
    processes = []
    identifier = None
    creation_requested = False
    env = {**os.environ, "POSTGRES_PASSWORD": secrets.token_urlsafe(24), "TEST_DB_USERNAME": "postgres",
           "TEST_DB_URL": f"jdbc:postgresql://127.0.0.1:{port}/{database}"}
    env["TEST_DB_PASSWORD"] = env["POSTGRES_PASSWORD"]

    def command(values, input=None, timeout=60):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("실제 검증 전체 10분 예산을 초과했습니다.")
        result = subprocess.run(values, input=input, env=env, capture_output=True, text=True, encoding="utf-8", timeout=min(remaining, timeout))
        if result.returncode:
            raise RuntimeError("전용 검증 명령 실패: " + Path(values[0]).name)
        return result.stdout

    def sql(value):
        return command(["docker", "exec", "-i", identifier, "psql", "-X", "-q", "-A", "-t", "--set", "ON_ERROR_STOP=1", "-U", "postgres", "-d", database], value)

    def check_file_budget():
        if sum(path.stat().st_size for path in root.rglob("*") if path.is_file()) > 16 * 1024**2:
            raise RuntimeError("새 검증 파일의 16MiB 상한을 초과했습니다.")

    def probe(mode, stop=False):
        directory = root / mode
        directory.mkdir()
        (directory / ".issue133-probe").write_text(args.run_id)
        classpath = args.classpath_file.read_text(encoding="utf-8").strip()
        values = ["-Xmx256m", "-cp", classpath, "io.rendergrid.server.diagnostics.FileOwnershipBoundaryProbe", mode, str(directory), args.run_id]
        argfile = directory / "java.args"
        argfile.write_text("\n".join('"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"' for value in values), encoding="utf-8")
        with (directory / "private-process.log").open("w", encoding="utf-8") as log:
            process = subprocess.Popen([shutil.which("java") or "java", "@" + str(argfile)], stdout=log, stderr=subprocess.STDOUT, env=env)
            processes.append(process)
            if stop:
                limit = min(deadline, time.monotonic() + 25)
                while not (directory / "ready.json").exists():
                    if process.poll() is not None or time.monotonic() >= limit:
                        raise RuntimeError("저장 경계의 준비 표식을 확인하지 못했습니다: " + mode)
                    time.sleep(0.05)
                ready = json.loads((directory / "ready.json").read_text())
                if ready["pid"] != process.pid:
                    raise RuntimeError("자식 JVM 준비 PID가 일치하지 않습니다.")
                stop_at = now()
                process.kill()
                process.wait(timeout=10)
                evidence["processStops"].append({"mode": mode, "pid": process.pid, "stoppedAt": stop_at, "exitObservedAt": now(), "returnCode": process.returncode})
            else:
                process.wait(timeout=min(30, max(1, deadline - time.monotonic())))
                if process.returncode:
                    raise RuntimeError("경계 진단 JVM이 실패했습니다: " + mode)
        return directory

    try:
        if command(["docker", "container", "ls", "-a", "--filter", "name=^/" + container + "$", "--format", "{{.ID}}"]):
            raise RuntimeError("같은 이름의 기존 컨테이너가 있어 생성·정리하지 않습니다.")
        creation_requested = True
        identifier = command(["docker", "run", "-d", "--rm", "--pull", "never", "--name", container,
                 "--label", "io.rendergrid.issue=133", "--label", "io.rendergrid.run=" + args.run_id,
                 "--label", "io.rendergrid.disposable=true", "--memory", "512m", "--cpus", "0.5", "--pids-limit", "128",
                 "--mount", "type=tmpfs,destination=/var/lib/postgresql/data,tmpfs-size=134217728",
                 "-p", f"127.0.0.1:{port}:5432", "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=" + database, "postgres:17-alpine"]).strip()
        if verified_container(args.run_id, command=command) != identifier:
            raise RuntimeError("생성한 전용 컨테이너 ID가 일치하지 않습니다.")
        for attempt in range(40):
            try:
                sql("SELECT 1;")
                break
            except RuntimeError:
                time.sleep(0.25)
        else:
            raise RuntimeError("전용 PostgreSQL 준비 제한 시간을 초과했습니다.")
        migrations = sorted((REPOSITORY / "server/src/main/resources/db/migration").glob("V*__*.sql"), key=lambda path: int(path.name.split("__")[0][1:]))
        sql("\n".join(path.read_text(encoding="utf-8") for path in migrations))
        sql("""
            INSERT INTO project(id,name,archive_path,created_at) VALUES(1,'fixture','fixture/archive.zip',now());
            INSERT INTO job(id,project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES(1,1,'fixture.blend','Scene',1,2,'RUNNING',now());
            INSERT INTO worker(id,name,status,created_at) VALUES(1,'fixture','IDLE',now());
            INSERT INTO task(id,job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES(1,1,1,'PENDING',1,1,now(),now()),(2,1,2,'COMPLETED',1,0,now(),now());
            INSERT INTO task_attempt(id,task_id,worker_id,execution_round,attempt_number,status,lease_expires_at,assigned_at) VALUES(7,1,1,1,1,'EXPIRED',now(),now()),(8,2,1,1,1,'COMPLETED',now(),now());
            UPDATE task SET current_attempt_id=8 WHERE id=2;
            INSERT INTO render_output(task_id,attempt_id,storage_path,file_format,file_size,created_at) VALUES(2,8,'attempt-results/8/result','PNG',7,now());
            INSERT INTO job_deletion_file(job_id,storage_kind,relative_path) VALUES(900,'OUTPUT','queued');
            SELECT setval(pg_get_serial_sequence('project','id'), 1);
        """)
        for mode in ("project", "staging", "metadata"):
            directory = probe(mode, stop=True)
            check_file_budget()
            kind = {"project": "PROJECT", "staging": "OUTPUT", "metadata": "ANALYSIS"}[mode]
            path = directory / {"PROJECT": "projects", "OUTPUT": "outputs", "ANALYSIS": "analysis"}[kind]
            collected = collect_database(args.run_id, command=command)
            report = diagnose({kind: path}, Snapshot.parse(collected["snapshot"]))
            files = [entry for entry in report["entries"] if entry["type"] == "FILE"]
            if not files or any(entry["classification"] != "UNKNOWN" for entry in files):
                raise AssertionError("종료 잔여 파일의 분류가 예상과 다릅니다.")
            evidence["cases"].append({"name": mode, "status": "PASS", "fault": "OWNED_JVM_KILL_AT_TEST_DOUBLE_BARRIER", "residualFiles": files, "analysisUseCount": report["snapshot"]["analysis_use_count_without_workspace_mapping"]})
        directory = probe("commit-uncertain")
        lines = (directory / "private-process.log").read_text(encoding="utf-8").splitlines()
        outcome = json.loads(next(line for line in reversed(lines) if line.startswith('{"')))
        evidence["cases"].append({"name": "commit-uncertain", "status": "FAIL" if outcome["committedRows"] == 1 and not outcome["archiveExists"] else "BLOCKED", **outcome})
        captured = collect_database(args.run_id, command=command)
        (root / "db-projection.json").write_text(json.dumps(captured, ensure_ascii=False, indent=2), encoding="utf-8")
        output_root = root / "owned-output-fixture"
        for relative in ("attempt-results/7/result", "attempt-results/8/result", "queued/result"):
            file = output_root / relative
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(b"fixture")
        output_report = diagnose({"OUTPUT": output_root}, Snapshot.parse(captured["snapshot"]))
        classes = {entry["path"]: entry["classification"] for entry in output_report["entries"] if entry["type"] == "FILE"}
        if classes != {"attempt-results/7/result": "ACTIVE_OR_RECOVERY_PENDING", "attempt-results/8/result": "REFERENCED", "queued/result": "CLEANUP_PENDING"}:
            raise AssertionError("전용 DB 기록과 소형 파일의 소유권 분류가 일치하지 않습니다.")
        evidence["cases"].append({"name": "database-file-projection", "status": "PASS", "scope": "SEEDED_OWNERSHIP_NOT_CANDIDATE_API", "classifiedFiles": classes})
        worker = root / "worker-copy"
        journal = worker / "result-recovery/7-fixture"
        journal.mkdir(parents=True)
        (worker / ".issue133-offline.json").write_text(json.dumps({"issue": 133, "run_id": args.run_id, "offline_copy": True}))
        (journal / "submission.json").write_text(json.dumps({"directoryName": "7-fixture", "task": {"attemptId": 7, "recoverySecret": secrets.token_urlsafe(24)}, "workerId": 1, "phase": "PENDING"}))
        worker_projection = collect_worker(worker, args.run_id)
        worker_report = diagnose({"WORKER": worker}, Snapshot.parse(worker_projection["snapshot"]))
        if not worker_projection["complete"] or not any(entry["path"] == "result-recovery/7-fixture/submission.json" and entry["classification"] == "ACTIVE_OR_RECOVERY_PENDING" for entry in worker_report["entries"]):
            raise AssertionError("새 Worker 저널의 최소 projection 또는 분류를 확인하지 못했습니다.")
        evidence["cases"].append({"name": "new-worker-journal-projection", "status": "PASS", "scope": "NATIVE_FORMAT_FIXTURE_NOT_RENDER_RECOVERY", "classified": worker_report["counts"]})
        (root / "worker-projection.json").write_text(json.dumps(worker_projection, ensure_ascii=False, indent=2), encoding="utf-8")
        # Gradle의 별도 JVM 계층까지 종료 관리하지 않는다. 기존 회귀 테스트는 명시적 별도 명령으로 수행한다.
        evidence["existingCleanupRegression"] = "별도 승인된 Gradle 명령으로 실행하며 이 하네스는 호출하지 않습니다."
        check_file_budget()
    except Exception as failure:
        evidence["blocked"] = {"type": type(failure).__name__, "detail": str(failure) if isinstance(failure, (AssertionError, RuntimeError, TimeoutError)) else "전용 검증 내부 오류"}
    finally:
        for process in processes:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=10)
        if creation_requested:
            try:
                owned = verified_container(args.run_id)
                if identifier is None or owned == identifier:
                    subprocess.run(["docker", "rm", "-f", owned], capture_output=True, timeout=15, check=True)
                    evidence["ownedContainerRemoved"] = True
                else:
                    evidence["ownedContainerRemoved"] = False
                    evidence["cleanupBlocked"] = "OWNER_ID_MISMATCH"
            except Exception:
                evidence["ownedContainerRemoved"] = False
        evidence["endedAt"] = now()
        evidence["elapsedSeconds"] = round(time.monotonic() - started, 3)
        evidence["fixtureBytes"] = sum(path.stat().st_size for path in root.rglob("*") if path.is_file())
        (root / "evidence.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding="utf-8")
        print(json.dumps(evidence, ensure_ascii=False, indent=2))
    return 1 if "blocked" in evidence else 0


if __name__ == "__main__":
    raise SystemExit(main())
