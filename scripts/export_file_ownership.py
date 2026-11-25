"""#133 전용 disposable PostgreSQL과 새 Worker 복제본의 최소 소유권 projection만 읽는다."""

import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import stat
import subprocess
import sys

from diagnose_file_ownership import DiagnosticError, Snapshot, checked_path, read_snapshot, signature


MAX_ROWS = 1000
RUN_ID = re.compile(r"[a-f0-9]{32}\Z")
CONTAINER_ID = re.compile(r"[a-f0-9]{64}\Z")
DB_SECTIONS = ("projects", "render_outputs", "task_attempts", "job_deletion_file", "project_deletion_file", "project_analysis_use")


def names(run_id):
    if not isinstance(run_id, str) or not RUN_ID.fullmatch(run_id):
        raise DiagnosticError("run ID는 새 검증 실행의 32자리 소문자 hex여야 합니다.")
    return "rendergrid-issue133-" + run_id, "rendergrid_issue133_" + run_id


def execute(arguments, **options):
    """자격증명·stderr 원문을 예외나 JSON에 복사하지 않는다."""
    try:
        result = subprocess.run(arguments, capture_output=True, text=True, encoding="utf-8", timeout=15, **options)
    except (OSError, subprocess.TimeoutExpired) as failure:
        raise DiagnosticError("전용 PostgreSQL 조회 명령이 실행되지 않았거나 제한 시간을 초과했습니다.") from failure
    if result.returncode:
        raise DiagnosticError("전용 PostgreSQL 조회 명령이 실패했습니다. 원문 출력은 생략합니다.")
    return result.stdout


def verified_container(run_id, command=execute):
    """이슈·실행 ID·disposable 표식과 무볼륨 상태가 맞는 새 전용 컨테이너만 허용한다."""
    container, _ = names(run_id)
    # 전체 inspect는 환경변수 비밀값을 포함하므로 필요한 필드만 요청한다.
    template = '{"id":{{json .Id}},"labels":{{json .Config.Labels}},"running":{{json .State.Running}},"mounts":{{json .Mounts}}}'
    try:
        value = json.loads(command(["docker", "inspect", "--format", template, container]))
        labels = value["labels"]
        if not isinstance(labels, dict) or not isinstance(value["mounts"], list):
            raise DiagnosticError("전용 컨테이너의 라벨·마운트 응답이 유효하지 않습니다.")
        allowed = value["running"] is True and CONTAINER_ID.fullmatch(value["id"]) and all(
            labels.get(key) == expected for key, expected in {
                "io.rendergrid.issue": "133", "io.rendergrid.run": run_id,
                "io.rendergrid.disposable": "true",
            }.items()) and all(mount["Type"] == "tmpfs" for mount in value["mounts"])
    except (ValueError, TypeError, KeyError) as failure:
        raise DiagnosticError("전용 컨테이너의 소유권 응답을 확인할 수 없습니다.") from failure
    if not allowed:
        raise DiagnosticError("전용 disposable DB의 실행 ID·라벨·마운트 조건이 일치하지 않습니다.")
    return value["id"]


def projection_sql():
    """공개 스키마의 고정 SELECT만 실행한다. 각 목록은 넘치면 결과 전체를 거부한다."""
    selections = {
        "projects": "SELECT id, CASE WHEN octet_length(archive_path) <= 4096 THEN archive_path END archive_path FROM public.project ORDER BY id LIMIT 1001",
        "render_outputs": "SELECT id, attempt_id, CASE WHEN octet_length(storage_path) <= 4096 THEN storage_path END storage_path FROM public.render_output ORDER BY id LIMIT 1001",
        "task_attempts": "SELECT id, status FROM public.task_attempt ORDER BY id LIMIT 1001",
        "job_deletion_file": "SELECT storage_kind, CASE WHEN octet_length(relative_path) <= 4096 THEN relative_path END relative_path FROM public.job_deletion_file ORDER BY job_id, storage_kind, relative_path LIMIT 1001",
        "project_deletion_file": "SELECT storage_kind, CASE WHEN octet_length(relative_path) <= 4096 THEN relative_path END relative_path FROM public.project_deletion_file ORDER BY project_id, storage_kind, relative_path LIMIT 1001",
        "project_analysis_use": "SELECT id, project_id, phase FROM public.project_analysis_use ORDER BY id LIMIT 1001",
    }
    fields = ["'version', 1", "'capture_started_at', statement_timestamp()", "'capture_finished_at', clock_timestamp()"]
    fields += [f"'{section}', (SELECT coalesce(jsonb_agg(to_jsonb(record)), '[]'::jsonb) FROM ({selection}) record)" for section, selection in selections.items()]
    return "\n".join([
        "BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;",
        "SET LOCAL statement_timeout = '5s';", "SET LOCAL lock_timeout = '1s';",
        "WITH document AS (SELECT jsonb_build_object(" + ",\n".join(fields) + ") payload)",
        "SELECT CASE WHEN octet_length(payload::text) <= 4194304 THEN jsonb_build_object('read_only', current_setting('transaction_read_only'), 'snapshot', payload)::text ELSE '{}' END FROM document;",
        "COMMIT;",
    ])


def collect_database(run_id, command=execute):
    identifier = verified_container(run_id, command)
    _, database = names(run_id)
    raw = command(["docker", "exec", "-i", identifier, "psql", "-X", "-q", "-A", "-t", "--set", "ON_ERROR_STOP=1", "--username", "postgres", "--dbname", database], input=projection_sql())
    try:
        value = json.loads(raw)
        document = value["snapshot"]
        if value["read_only"] != "on" or any(len(document[section]) > MAX_ROWS for section in DB_SECTIONS):
            raise DiagnosticError("읽기 전용 상태 또는 기록 건수 상한을 확인할 수 없습니다.")
        Snapshot.parse(document)
    except (ValueError, KeyError, TypeError) as failure:
        raise DiagnosticError("읽기 전용 상태·스키마·건수·경로 상한을 확인할 수 없습니다.") from failure
    return {"source": "DISPOSABLE_POSTGRES_REPEATABLE_READ_READ_ONLY", "complete": True, "snapshot": document,
            "warnings": ["DB 내부만 같은 스냅샷이며 파일 시스템·Worker 기록과 원자적으로 수집되지 않습니다."]}


def collect_worker(root, run_id):
    """새 fixture/오프라인 복제본 표식이 있는 루트의 저널에서 최소 네 필드만 추출한다."""
    names(run_id)
    root = Path(root)
    before = checked_path(root)
    if not stat.S_ISDIR(before.st_mode):
        raise DiagnosticError("Worker 복제본 루트가 디렉터리가 아닙니다.")
    marker = read_snapshot(root / ".issue133-offline.json")
    if marker != {"issue": 133, "run_id": run_id, "offline_copy": True}:
        raise DiagnosticError("새 Worker 복제본의 실행 ID·오프라인 표식이 일치하지 않습니다.")
    started = datetime.now(timezone.utc).isoformat()
    recovery = root / "result-recovery"
    recovery_before = checked_path(recovery)
    records, issues = [], []
    if not stat.S_ISDIR(recovery_before.st_mode):
        raise DiagnosticError("결과 복구 루트가 디렉터리가 아닙니다.")
    for directory in recovery.iterdir():
        if len(records) + len(issues) >= MAX_ROWS:
            issues.append({"code": "MAX_JOURNALS"})
            break
        try:
            attributes = checked_path(directory)
            if not stat.S_ISDIR(attributes.st_mode):
                raise DiagnosticError("복구 기록 항목이 실제 디렉터리가 아닙니다.")
            entry = read_snapshot(directory / "submission.json", max_bytes=65536)
            row = {"directory_name": entry["directoryName"], "attempt_id": entry["task"]["attemptId"],
                   "worker_id": entry["workerId"], "phase": entry["phase"]}
            if row["directory_name"] != directory.name or signature(attributes) != signature(checked_path(directory)):
                raise DiagnosticError("복구 기록의 디렉터리가 일치하지 않거나 관찰 중 변경됐습니다.")
            Snapshot.parse({"version": 1, "capture_started_at": started, "capture_finished_at": started, "worker_journals": [row]})
            records.append(row)
        except (DiagnosticError, OSError, KeyError, TypeError):
            # 원문과 내부 필드값을 내보내지 않는다. 불완전 목록의 누락 항목은 진단에서 UNKNOWN이다.
            issues.append({"code": "JOURNAL_UNAVAILABLE_CHANGED_OR_INVALID"})
    if signature(before) != signature(checked_path(root)) or signature(recovery_before) != signature(checked_path(recovery)):
        records = []
        issues.append({"code": "WORKER_COPY_CHANGED"})
    return {"source": "MARKED_OFFLINE_WORKER_PROJECTION", "complete": not issues, "issues": issues,
            "warnings": ["명시적으로 표식한 새 복제본만 읽으며 DB·파일 시스템과 원자적으로 수집하지 않습니다."],
            "snapshot": {"version": 1, "capture_started_at": started, "capture_finished_at": datetime.now(timezone.utc).isoformat(), "worker_journals": records}}


def main(arguments=None):
    parser = argparse.ArgumentParser(description="#133 전용 disposable DB 또는 새 오프라인 Worker 복제본의 최소 projection만 읽습니다.")
    parser.add_argument("--run-id", required=True)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--disposable-db", action="store_true")
    source.add_argument("--worker-root", type=Path)
    args = parser.parse_args(arguments)
    try:
        report = collect_database(args.run_id) if args.disposable_db else collect_worker(args.worker_root, args.run_id)
    except (DiagnosticError, OSError) as failure:
        print(json.dumps({"error": str(failure) if isinstance(failure, DiagnosticError) else "전용 복제본 입력을 읽을 수 없습니다."}, ensure_ascii=False), file=sys.stderr)
        return 2
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["complete"] else 1


if __name__ == "__main__":
    sys.exit(main())
