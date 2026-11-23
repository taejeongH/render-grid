"""#55 전용 Compose에서 실제 Worker·Blender 장애와 결과 보존을 검증한다."""

from metadata_client import ensure_metadata
import argparse
from datetime import datetime, timezone
import hashlib
import io
import json
from pathlib import Path
import secrets
import socket
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile


REPOSITORY = Path(__file__).resolve().parents[1]
PROJECT = "rendergrid-issue55"
BASE = "http://127.0.0.1:18055"
GATE = "http://127.0.0.1:18056"


def command(*arguments, input=None, timeout=180):
    result = subprocess.run(arguments, input=input, capture_output=True, text=True,
                            encoding="utf-8", check=True, timeout=timeout)
    return result.stdout.strip()


def http(base, path="", data=None, method=None, expected=200, headers=None):
    headers = dict(headers or {})
    if isinstance(data, bytes):
        headers.setdefault("Content-Type", "application/octet-stream")
    if data is not None and not isinstance(data, bytes):
        headers["Content-Type"] = "application/json"
        data = json.dumps(data).encode()
    try:
        with urllib.request.urlopen(urllib.request.Request(base + path, data, headers, method=method), timeout=120) as response:
            status, payload = response.status, response.read()
    except urllib.error.HTTPError as failure:
        status, payload = failure.code, failure.read()
    assert status == expected, (path, status, payload[:1000])
    return json.loads(payload) if payload[:1] in (b"{", b"[") else payload


class Verification:
    def __init__(self, root):
        self.root = root.resolve()
        self.root.mkdir(parents=True, exist_ok=True)
        self.env_file = self.root / ".env"
        self.environment = dict(line.split("=", 1) for line in self.env_file.read_text().splitlines() if "=" in line)
        self.events = []
        self.summary_file = self.root / "summary.json"
        self.summary = json.loads(self.summary_file.read_text(encoding="utf-8")) if self.summary_file.exists() else {}
        self.compose = ["docker", "compose", "-p", PROJECT, "--env-file", str(self.env_file),
                        "-f", str(REPOSITORY / "scripts/compose.recovery.yaml")]

    def save(self, name, value):
        (self.root / name).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")

    def record(self, event, **fields):
        self.events.append({"observedAt": datetime.now(timezone.utc).isoformat(),
                            "monotonicSeconds": time.monotonic(), "event": event, **fields})
        self.save("events-current.json", self.events)

    def wait(self, check, timeout=180):
        deadline = time.monotonic() + timeout
        previous = None
        while time.monotonic() < deadline:
            started = datetime.now(timezone.utc).isoformat()
            value = check()
            received = datetime.now(timezone.utc).isoformat()
            if value:
                self.record("condition_observed", previousFalse=previous, requestStartedAt=started,
                            responseReceivedAt=received)
                return value
            previous = {"requestStartedAt": started, "responseReceivedAt": received}
            time.sleep(0.25)
        raise AssertionError("기능 검증의 대기 시간이 초과되었습니다.")

    def container(self, service):
        name = f"{PROJECT}-{service}-1"
        label = command("docker", "inspect", "--format", '{{index .Config.Labels "com.docker.compose.project"}}', name)
        assert label == PROJECT, "검증 전용 컨테이너가 아닙니다."
        return name

    def sql(self, statement):
        return command("docker", "exec", "-i", self.container("postgres"), "psql", "-XqAt", "-v",
                       "ON_ERROR_STOP=1", "-U", "rendergrid", "-d", "rendergrid", input=statement)

    def snapshot(self, name=None):
        tables = ("project", "job", "task", "task_attempt", "worker", "render_output")
        # 단일 SELECT의 스냅샷으로 모든 테이블을 함께 읽는다.
        statement = "SELECT json_build_object(" + ",".join(
            f"'{table}',(SELECT coalesce(json_agg(x),'[]') FROM (SELECT * FROM {table} ORDER BY id) x)"
            for table in tables) + ");"
        snapshot = json.loads(self.sql(statement))
        if name:
            self.save(name + "-database.json", snapshot)
        return snapshot

    def task(self, job_id, frame=1):
        return next(row for row in self.snapshot()["task"] if row["job_id"] == job_id and row["frame_number"] == frame)

    def attempt(self, task):
        return next(row for row in self.snapshot()["task_attempt"] if row["id"] == task["current_attempt_id"])

    def control(self, **fields):
        return http(GATE, data=fields)

    def stop(self, *services):
        for service in services:
            self.container(service)
        command(*self.compose, "stop", "-t", "3", *services)

    def kill(self, service):
        name = self.container(service)
        self.record("kill_started", service=service)
        command("docker", "kill", "--signal", "KILL", name)
        state = json.loads(command("docker", "inspect", "--format", "{{json .State}}", name))
        assert not state["Running"] and state["ExitCode"] == 137, state
        self.record("kill_confirmed", service=service, state=state)

    def start(self, *services, wait_health=True):
        command(*self.compose, "up", "-d", "--no-build", *services)
        self.record("start_returned", services=services)
        if "server" in services and wait_health:
            def healthy():
                try:
                    return http(BASE, "/actuator/health")["status"] == "UP"
                except (OSError, AssertionError):
                    return False
            self.wait(healthy)
            self.record("server_ready")

    def job(self, file="png", end=1):
        project_id = self.summary["projectId"]
        query = urllib.parse.urlencode({"blendFile": file + ".blend"})
        metadata = ensure_metadata(BASE, project_id, file + ".blend")
        assert any(scene["name"] == "선택 Scene" for scene in metadata["scenes"])
        result = http(BASE, "/api/v1/jobs", {"projectId": project_id, "blendFile": file + ".blend",
            "sceneName": "선택 Scene", "startFrame": 1, "endFrame": end}, expected=201)
        self.record("job_created", jobId=result["jobId"], blendFile=file, endFrame=end)
        return result["jobId"]

    def status(self, job, status):
        self.wait(lambda: http(BASE, f"/api/v1/jobs/{job}")["status"] == status)
        self.record("job_status_observed", jobId=job, status=status)

    def held(self, frame=1):
        def find():
            gate = http(GATE)
            for item in gate["pending"]:
                claims = [row for row in gate["events"] if row["event"] == "claim" and row["attemptId"] == item["attemptId"]]
                if claims and claims[-1]["frameNumber"] == frame:
                    return item
            return None
        return self.wait(find)

    def running(self, job, service):
        self.wait(lambda: self.task(job)["current_attempt_id"] is not None)
        self.wait(lambda: self.attempt(self.task(job))["status"] == "RUNNING")
        def process():
            output = command("docker", "top", self.container(service), "-eo", "pid,args")
            return output if "/opt/blender/blender --background" in output else None
        processes = self.wait(process)
        self.record("blender_process_observed", service=service, processes=processes,
                    task=self.task(job), attempt=self.attempt(self.task(job)))

    def expired(self, job, frame=1, status="PENDING"):
        self.wait(lambda: self.task(job, frame)["status"] == status)
        task = self.task(job, frame)
        attempt = self.attempt(task)
        assert attempt["status"] == "EXPIRED", attempt
        self.record("expiry_observed", task=task, attempt=attempt)
        return task, attempt

    def results(self, job):
        outputs = http(BASE, f"/api/v1/jobs/{job}/outputs")
        hashes = {}
        for output in outputs:
            frame = output["frameNumber"]
            path = f"/api/v1/jobs/{job}/outputs/{frame}"
            payload = http(BASE, path + "/download")
            digest = hashlib.sha256(payload).hexdigest()
            preview = http(BASE, path + "/preview")
            assert preview.startswith(b"\x89PNG\r\n\x1a\n")
            assert hashlib.sha256(http(BASE, path + "/download")).hexdigest() == digest
            # 서버 보관 원본과 다운로드의 바이트를 비교한다.
            row = next(row for row in self.snapshot()["render_output"] if row["task_id"] == self.task(job, frame)["id"])
            disk_hash = command("docker", "exec", self.container("server"), "sha256sum", "/data/outputs/" + row["storage_path"]).split()[0]
            assert disk_hash == digest, (disk_hash, digest)
            hashes[str(frame)] = digest
        archive = http(BASE, f"/api/v1/jobs/{job}/outputs/download")
        with zipfile.ZipFile(io.BytesIO(archive)) as output_zip:
            assert output_zip.testzip() is None
            assert sorted(hashlib.sha256(output_zip.read(name)).hexdigest() for name in output_zip.namelist()) == sorted(hashes.values())
        return hashes

    def baseline(self):
        self.control(discard=True)
        self.start("worker-1", "worker-2")
        jobs = []
        for file in ("png", "exr", "multilayer"):
            job = self.job(file, 2)
            self.status(job, "COMPLETED")
            jobs.append({"jobId": job, "hashes": self.results(job)})
        self.summary["baseline"] = jobs
        task = self.task(jobs[0]["jobId"])
        attempt = self.attempt(task)
        before = self.snapshot()
        headers = {"Authorization": "Bearer " + self.environment["INTERNAL_API_TOKEN"], "X-Worker-Id": str(attempt["worker_id"])}
        for _ in range(2):
            http(BASE, f'/api/v1/internal/attempts/{attempt["id"]}/complete', {"fileFormat": "PNG"}, headers=headers)
        assert self.snapshot()["render_output"] == before["render_output"]
        assert self.task(jobs[0]["jobId"]) == task
        return jobs

    def fixture(self):
        assert "projectId" not in self.summary, "기존 프로젝트를 보존하려면 fixture 단계를 다시 실행하지 마세요."
        server = self.container("server")
        command("docker", "cp", str(REPOSITORY / "scripts/mvp_fixture.py"), server + ":/tmp/mvp_fixture.py")
        command("docker", "exec", server, "blender", "--background", "--python", "/tmp/mvp_fixture.py", "--", "/tmp/fixture55")
        # 긴 정상 렌더는 프로세스 종료 주입 시점을 확보하기 위한 입력이며 제품 설정은 바꾸지 않는다.
        expression = ("import bpy; bpy.ops.wm.open_mainfile(filepath='/tmp/fixture55/png.blend'); "
                      "s=bpy.data.scenes['선택 Scene']; s.render.resolution_x=256; s.render.resolution_y=256; "
                      "s.cycles.samples=2048; s.cycles.use_adaptive_sampling=False; "
                      "bpy.ops.wm.save_as_mainfile(filepath='/tmp/fixture55/recovery.blend')")
        command("docker", "exec", server, "blender", "--background", "--python-expr", expression)
        command("docker", "cp", server + ":/tmp/fixture55", str(self.root / "fixtures"))
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as output:
            for path in sorted((self.root / "fixtures").iterdir()):
                if path.suffix in (".blend", ".png"):
                    output.write(path, path.name)
        payload = archive.getvalue()
        (self.root / "project.zip").write_bytes(payload)
        boundary = "rendergrid-recovery55"
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="recovery55.zip"\r\n'
                'Content-Type: application/zip\r\n\r\n').encode() + payload + f"\r\n--{boundary}--\r\n".encode()
        project = http(BASE, "/api/v1/projects", body, expected=201,
                       headers={"Content-Type": f"multipart/form-data; boundary={boundary}"})
        self.summary["projectId"] = project["id"]
        return {"projectId": project["id"], "zipSha256": hashlib.sha256(payload).hexdigest(),
                "gitSha": command("git", "rev-parse", "HEAD"),
                "blender": command("docker", "exec", server, "blender", "--version"),
                "java": command("docker", "exec", server, "java", "--version"),
                "postgres": self.sql("SELECT version();")}

    def running_kill(self):
        self.stop("worker-2")
        self.control(discard=True)
        self.start("worker-1")
        job = self.job("recovery")
        self.running(job, "worker-1")
        previous = self.attempt(self.task(job))
        self.kill("worker-1")
        reserved, _ = self.expired(job)
        self.start("worker-2")
        self.status(job, "COMPLETED")
        replacement = self.attempt(self.task(job))
        assert replacement["worker_id"] != previous["worker_id"]
        assert replacement["attempt_number"] == 2 and self.task(job)["retry_count"] == 1
        return {"jobId": job, "oldAttempt": previous, "reservation": reserved, "newAttempt": replacement, "hashes": self.results(job)}

    def assigned_kill(self):
        self.stop("worker-2")
        self.control(holdStart=True, discard=True)
        self.start("worker-1")
        job = self.job()
        pending = self.held()
        assert self.attempt(self.task(job))["status"] == "ASSIGNED"
        self.kill("worker-1")
        reservation, previous = self.expired(job)
        self.control(discard=True)
        self.start("worker-2")
        self.status(job, "COMPLETED")
        assert self.attempt(self.task(job))["worker_id"] != previous["worker_id"]
        return {"jobId": job, "heldStart": pending, "reservation": reservation, "hashes": self.results(job)}

    def all_down(self):
        self.control(holdOutput=True, discard=True)
        self.start("worker-1", "worker-2")
        job = self.job(end=2)
        self.wait(lambda: len(http(GATE)["pending"]) == 2)
        assert len({item["workerId"] for item in http(GATE)["pending"]}) == 2
        self.record("both_workers_processes", first=command("docker", "top", self.container("worker-1")),
                    second=command("docker", "top", self.container("worker-2")))
        self.kill("worker-1")
        self.kill("worker-2")
        first, _ = self.expired(job, 1)
        second, _ = self.expired(job, 2)
        time.sleep(13)
        assert self.task(job, 1) == first and self.task(job, 2) == second
        self.control(discard=True)
        self.start("worker-1", "worker-2")
        self.status(job, "COMPLETED")
        assert self.task(job, 1)["retry_count"] == self.task(job, 2)["retry_count"] == 1
        return {"jobId": job, "reservations": [first, second], "hashes": self.results(job)}

    def network(self):
        self.stop("worker-2")
        self.control(holdOutput=True, discard=True)
        self.start("worker-1")
        job = self.job()
        pending = self.held()
        self.control(blockedWorkers=[pending["workerId"]])
        self.expired(job)
        # 보류한 실제 Worker의 원본 업로드를 만료 후 서버에 전달한다.
        self.control(blockedWorkers=[pending["workerId"]], release=True)
        path = f'/api/v1/internal/attempts/{pending["attemptId"]}/output'
        self.wait(lambda: any(row.get("path") == path and row.get("status") == 409 for row in http(GATE)["events"]))
        self.start("worker-2")
        self.status(job, "COMPLETED")
        assert self.attempt(self.task(job))["worker_id"] != pending["workerId"]
        self.control()
        self.wait(lambda: any(worker["id"] == pending["workerId"] and worker["status"] == "IDLE"
                              and worker["availableSlots"] == 1 for worker in http(BASE, "/api/v1/workers")))
        # 같은 실제 Worker의 이전 ID로 HTTP 계약도 별도로 재전송한다.
        headers = {"Authorization": "Bearer " + self.environment["INTERNAL_API_TOKEN"], "X-Worker-Id": str(pending["workerId"])}
        before = self.snapshot()
        for action, payload, method in (("start", {}, "POST"), ("complete", {"fileFormat": "PNG"}, "POST"),
            ("fail", {"failureReason": "RENDER_ERROR"}, "POST"), ("log", b"late", "PUT"),
            ("execution", {"durationMillis": 1, "exitCode": 0}, "POST")):
            response = http(BASE, f'/api/v1/internal/attempts/{pending["attemptId"]}/{action}', payload,
                            method=method, expected=409, headers=headers)
            assert response["code"] == "TASK_OWNERSHIP_INVALID"
        assert self.snapshot()["render_output"] == before["render_output"]
        assert self.task(job) == next(row for row in before["task"] if row["job_id"] == job)
        return {"jobId": job, "oldWorker": pending, "actualLateUploadStatus": 409, "hashes": self.results(job)}

    def cancellation(self):
        self.stop("worker-2")
        self.control(discard=True)
        self.start("worker-1")
        job = self.job("slow")
        self.running(job, "worker-1")
        self.kill("worker-1")
        http(BASE, f"/api/v1/jobs/{job}/cancel", {}, expected=202)
        self.status(job, "CANCELLED")
        task, attempt = self.expired(job, status="CANCELLED")
        assert task["retry_count"] == 0
        self.start("worker-2")
        time.sleep(3)
        assert self.task(job) == task
        assert len([row for row in self.snapshot()["task_attempt"] if row["task_id"] == task["id"]]) == 1
        return {"jobId": job, "task": task, "attempt": attempt}

    def budget(self):
        self.stop("worker-1", "worker-2")
        self.control(holdOutputFrame=2, discard=True)
        job = self.job(end=2)
        previous_hash = None
        for number in range(4):
            self.start("worker-1")
            held = self.held(2)
            if previous_hash is None:
                self.wait(lambda: self.task(job, 1)["status"] == "COMPLETED")
                previous_hash = self.results(job)["1"]
            assert self.attempt(self.task(job, 2))["attempt_number"] == number + 1
            self.kill("worker-1")
            self.control(holdOutputFrame=2, discard=True)
            task, _ = self.expired(job, 2, "FAILED" if number == 3 else "PENDING")
            assert task["retry_count"] == min(number + 1, 3)
        self.status(job, "PARTIALLY_COMPLETED")
        before = self.snapshot("budget-before-retry")
        assert self.results(job)["1"] == previous_hash
        self.control(discard=True)
        http(BASE, f"/api/v1/jobs/{job}/retry", {}, expected=202)
        self.start("worker-2")
        self.status(job, "COMPLETED")
        assert self.task(job, 2)["execution_round"] == 2 and self.task(job, 2)["retry_count"] == 0
        assert self.results(job)["1"] == previous_hash
        assert self.task(job, 1) == next(row for row in before["task"] if row["job_id"] == job and row["frame_number"] == 1)
        return {"jobId": job, "preservedFrame1Sha256": previous_hash, "hashes": self.results(job)}

    def restart(self):
        self.control(holdOutput=True, discard=True)
        self.start("worker-1", "worker-2")
        jobs = [self.job(), self.job()]
        self.wait(lambda: len(http(GATE)["pending"]) == 2)
        self.kill("worker-1")
        self.kill("worker-2")
        tasks = [self.task(job) for job in jobs]
        second_id = tasks[1]["id"]
        # 전용 DB의 두 번째 Job만 지연시켜 첫 Job의 커밋 이후 종료 순서를 고정한다.
        self.sql("CREATE FUNCTION pause_recovery55() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                 f"IF NEW.id={second_id} AND NEW.status='PENDING' THEN PERFORM pg_sleep(60); END IF; "
                 "RETURN NEW; END $$; CREATE TRIGGER pause_recovery55 BEFORE UPDATE ON task "
                 "FOR EACH ROW EXECUTE FUNCTION pause_recovery55();")
        self.kill("server")
        time.sleep(17)
        # 기동 복구가 의도적으로 지연되는 동안 readiness 완료를 기다리면 중간 상태를 놓친다.
        self.start("server", wait_health=False)
        first, _ = self.expired(jobs[0])
        self.wait(lambda: self.sql("SELECT count(*) FROM pg_stat_activity WHERE datname='rendergrid' AND wait_event='PgSleep';") == "1")
        uncommitted = self.task(jobs[1])
        assert uncommitted["status"] == "RUNNING" and uncommitted["retry_count"] == 0
        self.snapshot("restart-partial-commit")
        self.kill("server")
        self.sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname='rendergrid' "
                 "AND pid<>pg_backend_pid() AND application_name='PostgreSQL JDBC Driver';")
        self.sql("SET lock_timeout='10s'; DROP TRIGGER pause_recovery55 ON task; DROP FUNCTION pause_recovery55();")
        self.start("server")
        self.expired(jobs[1])
        assert self.task(jobs[0]) == first
        assert self.task(jobs[1])["retry_count"] == 1
        self.control(discard=True)
        self.start("worker-1", "worker-2")
        for job in jobs:
            self.status(job, "COMPLETED")
        for baseline in self.summary["baseline"]:
            assert self.results(baseline["jobId"]) == baseline["hashes"]
        return {"jobs": jobs, "firstCommittedReservation": first, "secondBeforeRollback": uncommitted,
                "hashes": [self.results(job) for job in jobs]}

    def live_restart(self):
        self.control(discard=True)
        self.stop("worker-2")
        self.start("worker-1")
        job = self.job("recovery")
        self.running(job, "worker-1")
        previous = self.attempt(self.task(job))
        self.kill("server")
        self.start("server")
        self.start("worker-2")
        self.status(job, "COMPLETED")
        task = self.task(job)
        current = self.attempt(task)
        if current["id"] == previous["id"]:
            assert task["retry_count"] == 0
        else:
            original = next(row for row in self.snapshot()["task_attempt"] if row["id"] == previous["id"])
            assert original["status"] == "EXPIRED" and task["retry_count"] == 1
        return {"jobId": job, "beforeShutdown": previous, "completedAttempt": current,
                "retryCount": task["retry_count"], "hashes": self.results(job)}

    def audit(self):
        snapshot = self.snapshot("audit")
        files = []
        for task in snapshot["task"]:
            outputs = [row for row in snapshot["render_output"] if row["task_id"] == task["id"]]
            active = [row for row in snapshot["task_attempt"] if row["task_id"] == task["id"] and row["status"] in ("ASSIGNED", "RUNNING")]
            assert len(active) <= 1 and len(outputs) <= 1
            assert (task["status"] == "COMPLETED") == (len(outputs) == 1)
            for output in outputs:
                attempt = next(row for row in snapshot["task_attempt"] if row["id"] == output["attempt_id"])
                assert attempt["id"] == task["current_attempt_id"] and attempt["status"] == "COMPLETED"
        for job in snapshot["job"]:
            states = [row["status"] for row in snapshot["task"] if row["job_id"] == job["id"]]
            assert job["status"] in ("COMPLETED", "FAILED", "PARTIALLY_COMPLETED", "CANCELLED")
            if job["status"] == "COMPLETED":
                assert all(state == "COMPLETED" for state in states)
            if job["status"] == "FAILED":
                assert all(state == "FAILED" for state in states)
            if job["status"] == "PARTIALLY_COMPLETED":
                assert "COMPLETED" in states and "FAILED" in states
                assert all(state in ("COMPLETED", "FAILED") for state in states)
            if job["status"] == "CANCELLED":
                assert all(state in ("COMPLETED", "FAILED", "CANCELLED") for state in states)
        for output in snapshot["render_output"]:
            task = next(row for row in snapshot["task"] if row["id"] == output["task_id"])
            payload = http(BASE, f'/api/v1/jobs/{task["job_id"]}/outputs/{task["frame_number"]}/download')
            assert len(payload) == output["file_size"]
            assert payload.startswith((b"\x89PNG\r\n\x1a\n", b"\x76\x2f\x31\x01"))
            digest = hashlib.sha256(payload).hexdigest()
            disk_hash = command("docker", "exec", self.container("server"), "sha256sum",
                                "/data/outputs/" + output["storage_path"]).split()[0]
            assert digest == disk_hash
            files.append({"outputId": output["id"], "jobId": task["job_id"], "taskId": task["id"],
                          "attemptId": output["attempt_id"], "sha256": digest, "bytes": len(payload)})
        return {"tasks": len(snapshot["task"]), "attempts": len(snapshot["task_attempt"]),
                "outputs": len(snapshot["render_output"]), "files": files}

    def run(self, scenario):
        self.events = []
        self.record("scenario_started", scenario=scenario)
        try:
            result = getattr(self, scenario)()
            self.summary[scenario] = result
            self.save("summary.json", self.summary)
            self.record("scenario_passed", scenario=scenario, result=result)
            print(scenario + ": 통과", flush=True)
        except Exception as failure:
            self.record("scenario_failed", scenario=scenario, exceptionType=type(failure).__name__, message=str(failure))
            raise
        finally:
            self.save(scenario + "-events.json", self.events)
            self.save(scenario + "-gateway.json", http(GATE))
            self.snapshot(scenario)
            for service in ("server", "worker-1", "worker-2"):
                log = command(*self.compose, "logs", "--no-color", service)
                (self.root / (scenario + "-" + service + ".log")).write_text(log, encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPOSITORY / "data/issue55")
    parser.add_argument("--prepare", action="store_true")
    parser.add_argument("--scenarios", nargs="+", choices=["fixture", "baseline", "running_kill", "assigned_kill", "all_down", "network", "cancellation", "budget", "live_restart", "restart", "audit"], default=["baseline", "running_kill", "assigned_kill", "all_down", "network", "cancellation", "budget", "live_restart", "restart", "audit"])
    args = parser.parse_args()
    if args.prepare:
        assert not command("docker", "ps", "-aq", "--filter", f"label=com.docker.compose.project={PROJECT}"), "기존 검증 컨테이너를 보존하기 위해 준비를 중단합니다."
        assert not command("docker", "volume", "ls", "-q", "--filter", f"label=com.docker.compose.project={PROJECT}"), "기존 검증 볼륨을 보존하기 위해 준비를 중단합니다."
        args.root.mkdir(parents=True, exist_ok=True)
        for port in (18055, 18056, 15155):
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", port))
        # 기존 비밀 설정은 덮어쓰지 않는다.
        with (args.root / ".env").open("x", encoding="utf-8") as output:
            output.write(f"DB_PASSWORD={secrets.token_hex(24)}\nINTERNAL_API_TOKEN={secrets.token_hex(32)}\n")
        return
    verification = Verification(args.root)
    for scenario in args.scenarios:
        verification.run(scenario)


if __name__ == "__main__":
    main()
