"""전용 PostgreSQL과 실제 Java 서버의 강제 종료로 Scheduler 재시작을 검증한다."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import json
import os
import platform
from pathlib import Path
import socket
import struct
import subprocess
import time
import urllib.error
import urllib.request
import uuid
import zlib


def wait_until(check, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(0.1)
    raise AssertionError("검증 조건의 대기 시간이 초과되었습니다.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--db-container", required=True, help="이 검증 전용 PostgreSQL 컨테이너")
    parser.add_argument("--db-url", required=True)
    parser.add_argument("--db-user", required=True)
    parser.add_argument("--db-password", required=True)
    parser.add_argument("--db-name", required=True)
    parser.add_argument("--result-directory", type=Path, required=True)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    # PATH의 Java가 중간 실행기여도 실제 JVM을 직접 실행해야 kill이 서버를 종료한다.
    probe = subprocess.run([args.java, "-XshowSettings:properties", "-version"],
                           capture_output=True, text=True, check=True, timeout=15)
    java_home = next(line.split("=", 1)[1].strip() for line in probe.stderr.splitlines()
                     if line.strip().startswith("java.home ="))
    java_executable = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
    result = args.result_directory.resolve()
    result.mkdir(parents=True, exist_ok=True)
    schema = "rg_restart_" + uuid.uuid4().hex
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    events = []
    process = None
    log_file = None
    generation = 0

    def record(event, **fields):
        events.append({"observedAt": datetime.now(timezone.utc).isoformat(), "event": event, **fields})
        (result / "events.json").write_text(json.dumps(events, ensure_ascii=False, indent=2), encoding="utf-8")

    def sql(statement):
        command = ["docker", "exec", "-i", "-e", f"PGOPTIONS=-csearch_path={schema}", args.db_container,
                   "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", args.db_user, "-d", args.db_name]
        return subprocess.run(command, input=statement, text=True, encoding="utf-8", capture_output=True,
                              check=True, timeout=15).stdout.strip()

    def request(path, data=None, worker=None, method=None, expected=200):
        headers = {"Authorization": "Bearer restart-test-token"}
        if worker is not None:
            headers["X-Worker-Id"] = str(worker)
        if isinstance(data, bytes):
            headers["Content-Type"] = "application/octet-stream"
        elif data is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(data).encode()
        try:
            with urllib.request.urlopen(urllib.request.Request(base + path, data, headers, method=method), timeout=15) as response:
                status, body = response.status, response.read()
        except urllib.error.HTTPError as failure:
            status, body = failure.code, failure.read()
        assert status == expected, (path, status, body)
        return json.loads(body) if body else None

    def health():
        if process.poll() is not None:
            raise AssertionError(f"서버 프로세스가 종료되었습니다. server-{generation}.log를 확인하세요.")
        try:
            return request("/actuator/health")["status"] == "UP"
        except (OSError, AssertionError):
            return False

    def start(enabled, delay="1h", wait_health=True):
        nonlocal process, generation, log_file
        generation += 1
        env = os.environ.copy()
        database_url = args.db_url + ("&" if "?" in args.db_url else "?") + "ApplicationName=" + schema
        env.update(DB_URL=database_url, DB_USERNAME=args.db_user, DB_PASSWORD=args.db_password,
                   SERVER_PORT=str(port), INTERNAL_API_TOKEN="restart-test-token", WORKER_LEASE_DURATION="1h",
                   WORKER_DETECTION_DELAY=delay, WORKER_OFFLINE_THRESHOLD="1h",
                   SPRING_DATASOURCE_HIKARI_SCHEMA=schema, SPRING_FLYWAY_DEFAULT_SCHEMA=schema,
                   SPRING_JPA_PROPERTIES_HIBERNATE_DEFAULT_SCHEMA=schema,
                   PROJECTS_DIRECTORY=str(result / "projects"), OUTPUTS_DIRECTORY=str(result / "outputs"),
                   ANALYSIS_DIRECTORY=str(result / "analysis"), LOGGING_STRUCTURED_FORMAT_CONSOLE="logstash")
        log_file = (result / f"server-{generation}.log").open("wb")
        process = subprocess.Popen([str(java_executable), "-jar", str(args.jar.resolve()),
                                    f"--rendergrid.worker.detection-enabled={str(enabled).lower()}"],
                                   env=env, stdout=log_file, stderr=subprocess.STDOUT)
        record("server_started", generation=generation, pid=process.pid, port=port, schema=schema, delay=delay)
        if wait_health:
            wait_until(health)

    def kill():
        if process is not None and process.poll() is None:
            process.kill()
            process.wait(timeout=20)
            record("server_killed", generation=generation, pid=process.pid)
        if log_file is not None:
            log_file.close()

    def fixture():
        # 신규 임의 스키마 안에 최소 프로젝트와 Task만 만든다. 할당과 전이는 HTTP API로 수행한다.
        return int(sql("WITH p AS (INSERT INTO project(name,archive_path,created_at) VALUES('재시작 검증','fixture.zip',now()) RETURNING id), "
                       "j AS (INSERT INTO job(project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) "
                       "SELECT id,'fixture.blend','Scene',1,1,'PENDING',now() FROM p RETURNING id) "
                       "INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) "
                       "SELECT id,1,'PENDING',1,0,now(),now() FROM j RETURNING job_id;"))

    def worker(name="재시작 Worker"):
        worker_id = request("/api/v1/internal/workers/register", {"name": name, "cpuCores": 2, "memoryBytes": 1000}, expected=201)["workerId"]
        heartbeat(worker_id)
        return worker_id

    def heartbeat(worker_id, attempt_id=None):
        return request(f"/api/v1/internal/workers/{worker_id}/heartbeat",
                       {"availableSlots": 1 if attempt_id is None else 0,
                        "activeAttemptIds": [] if attempt_id is None else [attempt_id]})

    def claim(worker_id):
        return request("/api/v1/internal/tasks/claim", {"workerId": worker_id})

    def attempt_path(claimed, action):
        return f'/api/v1/internal/attempts/{claimed["attemptId"]}/{action}'

    def state(claimed):
        return json.loads(sql("SELECT row_to_json(s) FROM (SELECT t.*, a.status AS attempt_status, a.finished_at, "
                              "a.attempt_number, a.lease_expires_at FROM task t JOIN task_attempt a ON a.id=t.current_attempt_id "
                              f'WHERE t.id={claimed["taskId"]}) s;'))

    def expire(claimed):
        # 실제 1시간 대기 대신 DB Lease만 과거로 옮겨 만료 상태를 통제한다.
        sql(f'UPDATE task_attempt SET lease_expires_at=now()-interval \'1 second\' WHERE id={claimed["attemptId"]};')

    def complete(claimed, worker_id):
        request(attempt_path(claimed, "start"), {}, worker_id, expected=204)
        request(attempt_path(claimed, "output"), png, worker_id, method="PUT", expected=201)
        request(attempt_path(claimed, "complete"), {"fileFormat": "PNG"}, worker_id)

    def chunk(kind, payload):
        return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", zlib.crc32(kind + payload))

    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(b"\x00\xff\x00\x00")) + chunk(b"IEND", b"")
    record("environment", operatingSystem=platform.system(), javaVersion=probe.stderr.splitlines()[-3:],
           jarSha256=hashlib.sha256(args.jar.read_bytes()).hexdigest(), database=sql("SELECT version();"))
    try:
        start(False)
        success_job = fixture()
        success_worker = worker()
        success = claim(success_worker)
        complete(success, success_worker)
        output = result / "outputs" / "attempt-results" / str(success["attemptId"]) / "result"
        original_hash = hashlib.sha256(output.read_bytes()).hexdigest()
        success_before = state(success)
        valid_job = fixture()
        valid_worker = worker()
        valid = claim(valid_worker)
        fixture()
        assigned_worker = worker()
        assigned = claim(assigned_worker)
        fixture()
        running_worker = worker()
        running = claim(running_worker)
        request(attempt_path(running, "start"), {}, running_worker, expected=204)
        request(attempt_path(running, "output"), png, running_worker, method="PUT", expected=201)
        fixture()
        retry_worker = worker()
        retry = claim(retry_worker)
        request(attempt_path(retry, "fail"), {"failureReason": "RENDER_ERROR", "errorMessage": "검증용 실패"}, retry_worker, expected=204)
        sql(f'UPDATE task SET retry_available_at=now()+interval \'1 hour\', execution_round=2 WHERE id={retry["taskId"]};')
        retry_before = state(retry)
        cancel_job = fixture()
        cancel_worker = worker()
        cancelling = claim(cancel_worker)
        request(f"/api/v1/jobs/{cancel_job}/cancel", {}, expected=202)
        for claimed in (assigned, running, cancelling):
            expire(claimed)
        record("fixtures_before_restart", success=success_before, valid=state(valid), assigned=state(assigned),
               running=state(running), retry=retry_before, cancelling=state(cancelling))
        kill()
        # 긴 검사 간격으로 주기 검사 이전의 기동 복구 자체를 확인한다.
        start(True)
        wait_until(lambda: state(cancelling)["attempt_status"] == "EXPIRED")
        for claimed in (assigned, running):
            assert state(claimed)["status"] == "PENDING"
            assert state(claimed)["retry_count"] == 1
        assert state(cancelling)["status"] == "CANCELLED"
        assert state(cancelling)["retry_count"] == 0
        assert state(retry) == retry_before
        assert state(success) == success_before
        assert hashlib.sha256(output.read_bytes()).hexdigest() == original_hash
        assert len(heartbeat(valid_worker, valid["attemptId"])["renewedLeases"]) == 1
        complete(valid, valid_worker)
        assert heartbeat(running_worker, running["attemptId"])["rejectedAttemptIds"] == [running["attemptId"]]
        for action in ("start", "complete", "fail"):
            payload = {"fileFormat": "PNG"} if action == "complete" else {"failureReason": "RENDER_ERROR"} if action == "fail" else {}
            response = request(attempt_path(running, action), payload, running_worker, expected=409)
            assert response["code"] == "TASK_OWNERSHIP_INVALID"
        request(attempt_path(running, "output"), png, running_worker, method="PUT", expected=409)
        assert (result / "outputs" / "attempt-results" / str(running["attemptId"]) / "result").read_bytes() == png
        request(attempt_path(cancelling, "cancelled"), {}, cancel_worker, expected=204)
        assert sql("SELECT count(*) FROM render_output;") == "2"
        reserved = {str(c["taskId"]): state(c) for c in (assigned, running, retry, cancelling)}
        record("startup_recovery_verified", states=reserved, preservedSha256=original_hash)
        kill()
        start(True, "100ms")
        assert {str(c["taskId"]): state(c) for c in (assigned, running, retry, cancelling)} == reserved
        # 아직 예약된 Task는 claim할 수 없고 예약 시각 후 새 Attempt로 이어진다.
        sql("UPDATE task SET retry_available_at=now()+interval '1 hour' WHERE status='PENDING';")
        replacement_worker = worker()
        request("/api/v1/internal/tasks/claim", {"workerId": replacement_worker}, expected=204)
        sql(f'UPDATE task SET retry_available_at=now() WHERE id={assigned["taskId"]};')
        replacement = claim(replacement_worker)
        assert replacement["taskId"] == assigned["taskId"] and replacement["attemptId"] != assigned["attemptId"]
        complete(replacement, replacement_worker)
        assert state(replacement)["retry_count"] == 1
        assert state(replacement)["attempt_number"] == 2
        # 낮은 ID의 복구 커밋 직후 다음 Job 트랜잭션을 멈춘 채 프로세스를 강제 종료한다.
        fixture()
        first = claim(worker())
        fixture()
        second_worker = worker()
        second = claim(second_worker)
        sql("CREATE FUNCTION pause_recovery() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
            f'IF NEW.id={second["taskId"]} AND NEW.status=\'PENDING\' THEN PERFORM pg_sleep(60); END IF; '
            "RETURN NEW; END $$; CREATE TRIGGER pause_recovery BEFORE UPDATE ON task "
            "FOR EACH ROW EXECUTE FUNCTION pause_recovery();")
        expire(first)
        expire(second)
        wait_until(lambda: state(first)["attempt_status"] == "EXPIRED")
        wait_until(lambda: sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event='PgSleep' "
                              f"AND application_name='{schema}';") != "0")
        first_committed = state(first)
        assert state(second)["attempt_status"] == "ASSIGNED"
        record("partial_recovery_before_kill", committed=first_committed, uncommitted=state(second))
        kill()
        # 전용 스키마의 끊어진 연결만 종료하여 미확정 트랜잭션을 롤백한다.
        sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE pid<>pg_backend_pid() "
            f"AND application_name='{schema}';")
        sql("SET lock_timeout='10s'; DROP TRIGGER pause_recovery ON task; DROP FUNCTION pause_recovery();")
        sql("CREATE FUNCTION pause_startup() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
            f'IF NEW.id={second["taskId"]} AND NEW.status=\'PENDING\' THEN PERFORM pg_sleep(10); END IF; '
            "RETURN NEW; END $$; CREATE TRIGGER pause_startup BEFORE UPDATE ON task "
            "FOR EACH ROW EXECUTE FUNCTION pause_startup();")
        start(True, "100ms", wait_health=False)
        wait_until(lambda: sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event='PgSleep' "
                              f"AND application_name='{schema}';") != "0")
        assert request(f"/api/v1/jobs/{success_job}")["status"] == "COMPLETED"
        assert state(second)["attempt_status"] == "ASSIGNED"
        record("api_accepted_during_startup_recovery", generation=generation)
        # 같은 Job의 API는 기동 복구의 잠금 해제 후 소유권을 재검사한다.
        request(attempt_path(second, "start"), {}, second_worker, expected=409)
        wait_until(lambda: state(second)["attempt_status"] == "EXPIRED")
        sql("DROP TRIGGER pause_startup ON task; DROP FUNCTION pause_startup();")
        assert state(first) == first_committed
        assert state(second)["retry_count"] == 1
        # 주기 검사와 API가 같은 만료 후보를 동시에 다뤄도 예산은 한 번만 소비한다.
        sql("UPDATE task SET retry_available_at=now()+interval '1 hour' WHERE status='PENDING';")
        fixture()
        racing_worker = worker()
        racing = claim(racing_worker)
        expire(racing)
        with ThreadPoolExecutor(max_workers=2) as executor:
            late = executor.submit(request, attempt_path(racing, "start"), {}, racing_worker, None, 409)
            rejected = executor.submit(heartbeat, racing_worker, racing["attemptId"])
            assert late.result()["code"] == "TASK_OWNERSHIP_INVALID"
            assert rejected.result()["rejectedAttemptIds"] == [racing["attemptId"]]
        wait_until(lambda: state(racing)["attempt_status"] == "EXPIRED")
        assert state(racing)["retry_count"] == 1
        assert state(success) == success_before
        assert state(retry)["execution_round"] == 2 and state(retry)["retry_count"] == 1
        record("verification_passed", committed=state(first), resumed=state(second), racing=state(racing),
               successJob=success_job, validJob=valid_job, preservedSha256=original_hash)
        print("실제 Java 프로세스 4회 기동·강제 종료, 기동/주기 복구 및 API 검증 통과")
    finally:
        kill()


if __name__ == "__main__":
    main()
