"""명시된 오프라인 저장 루트와 최소 소유권 기록을 읽기 전용으로 대조한다."""

import argparse
from collections import Counter
from dataclasses import dataclass
from datetime import datetime, timezone
import json
import os
from pathlib import Path, PurePosixPath, PureWindowsPath
import stat
import sys


MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024
STORAGE_KINDS = {"PROJECT", "OUTPUT", "ANALYSIS", "WORKER"}
SECTIONS = {
    "projects", "render_outputs", "task_attempts", "job_deletion_file",
    "project_deletion_file", "project_analysis_use", "worker_journals", "observed_uses",
}
JOURNAL_PHASES = {
    "RECEIVED_LOCAL", "ACK_CONFIRMED", "ABANDONED_BEFORE_LAUNCH", "PREPARING",
    "RENDERING", "PENDING", "STOPPED", "STOP_CONFIRMED", "HELD_TARGET_REMOVED",
}
ATTEMPT_STATUSES = {"ASSIGNED", "RUNNING", "COMPLETED", "FAILED", "EXPIRED", "CANCELLED"}


class DiagnosticError(ValueError):
    """잘못된 입력이나 안전하게 관찰할 수 없는 루트를 거부한다."""


def relative_path(value):
    """정규화로 경로 탈출 흔적을 숨기지 않고 저장소 기준 상대 경로만 받는다."""
    if not isinstance(value, str) or not value or "\\" in value or ":" in value:
        raise DiagnosticError("상대 경로 형식이 유효하지 않습니다.")
    if any(ord(character) < 32 for character in value):
        raise DiagnosticError("상대 경로에 제어 문자를 사용할 수 없습니다.")
    if PureWindowsPath(value).is_absolute() or PurePosixPath(value).is_absolute():
        raise DiagnosticError("절대 경로를 참조로 사용할 수 없습니다.")
    if any(part in {"", ".", ".."} for part in value.split("/")):
        raise DiagnosticError("상대 경로의 빈 항목이나 상위 경로를 사용할 수 없습니다.")
    return value


def positive_id(value):
    if type(value) is not int or value < 1:
        raise DiagnosticError("식별자는 양의 정수여야 합니다.")
    return value


def timestamp(value):
    if not isinstance(value, str):
        raise DiagnosticError("수집 시각은 timezone을 포함해야 합니다.")
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as failure:
        raise DiagnosticError("수집 시각 형식이 유효하지 않습니다.") from failure
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise DiagnosticError("수집 시각은 timezone을 포함해야 합니다.")
    return parsed


def linked(attributes):
    """Windows junction을 포함한 모든 reparse point를 따라가지 않는다."""
    return stat.S_ISLNK(attributes.st_mode) or bool(getattr(attributes, "st_file_attributes", 0) & 0x400)


def checked_path(path):
    """실제 경로를 resolve하기 전에 루트부터 모든 구성 요소의 링크 여부를 확인한다."""
    path = Path(path)
    if not path.is_absolute() or ".." in path.parts:
        raise DiagnosticError("루트와 스냅샷은 상위 경로 없는 절대 경로로 지정해야 합니다.")
    for current in (*reversed(path.parents), path):
        attributes = current.lstat()
        if linked(attributes):
            raise DiagnosticError("경로에 링크 또는 reparse point가 있습니다.")
    return attributes


def signature(attributes):
    return (attributes.st_dev, attributes.st_ino, attributes.st_mode, attributes.st_size, attributes.st_mtime_ns)


def read_snapshot(path, max_bytes=MAX_SNAPSHOT_BYTES):
    """작은 명시적 입력만 읽으며 이미지·원본 저널은 열지 않는다."""
    before = checked_path(path)
    if not stat.S_ISREG(before.st_mode) or before.st_size > max_bytes:
        raise DiagnosticError("JSON 입력은 지정된 크기 상한 이하의 일반 파일이어야 합니다.")
    descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_BINARY", 0))
    try:
        opened = os.fstat(descriptor)
        if signature(before) != signature(opened):
            raise DiagnosticError("스냅샷 파일이 읽기 전에 변경됐습니다.")
        chunks = []
        size = 0
        while size <= max_bytes:
            chunk = os.read(descriptor, min(65536, max_bytes + 1 - size))
            if not chunk:
                break
            chunks.append(chunk)
            size += len(chunk)
        if size > max_bytes or signature(opened) != signature(os.fstat(descriptor)):
            raise DiagnosticError("스냅샷이 변경됐거나 크기 상한을 초과했습니다.")
        if signature(before) != signature(checked_path(path)):
            raise DiagnosticError("스냅샷 경로가 읽는 동안 변경됐습니다.")
    finally:
        os.close(descriptor)
    def unique_fields(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise DiagnosticError("스냅샷에 중복 JSON 필드가 있습니다.")
            result[key] = value
        return result

    try:
        return json.loads(b"".join(chunks), object_pairs_hook=unique_fields)
    except (ValueError, UnicodeError, RecursionError) as failure:
        raise DiagnosticError("스냅샷 JSON을 해석할 수 없습니다.") from failure


@dataclass(frozen=True)
class Rule:
    storage_kind: str
    path: str
    subtree: bool
    classification: str
    evidence: str

    def matches(self, storage_kind, path):
        return self.storage_kind == storage_kind and (path == self.path or self.subtree and path.startswith(self.path + "/"))


@dataclass(frozen=True)
class Snapshot:
    rules: tuple
    started_at: str
    finished_at: str
    missing_sections: tuple
    analysis_use_count: int

    @staticmethod
    def parse(document):
        """기존 DB·저널의 최소 projection을 검증하고 참조 근거만 만든다."""
        required = {"version", "capture_started_at", "capture_finished_at"}
        if not isinstance(document, dict) or not required <= document.keys() or document.keys() - required - SECTIONS:
            raise DiagnosticError("스냅샷 필드가 없거나 허용되지 않은 필드가 있습니다.")
        if type(document["version"]) is not int or document["version"] != 1:
            raise DiagnosticError("지원하지 않는 스냅샷 버전입니다.")
        if timestamp(document["capture_started_at"]) > timestamp(document["capture_finished_at"]):
            raise DiagnosticError("수집 종료 시각이 시작 시각보다 빠릅니다.")
        rules = []

        def rows(section, fields):
            values = document.get(section, [])
            if not isinstance(values, list):
                raise DiagnosticError("스냅샷의 기록 목록은 배열이어야 합니다.")
            for row in values:
                if not isinstance(row, dict) or set(row) != set(fields):
                    raise DiagnosticError("스냅샷 기록의 필드가 유효하지 않습니다.")
                yield row

        def rule(kind, path, subtree, classification, evidence):
            rules.append(Rule(kind, relative_path(path), subtree, classification, evidence))

        for row in rows("projects", {"id", "archive_path"}):
            identifier = positive_id(row["id"])
            path = relative_path(row["archive_path"])
            rule("PROJECT", path, False, "REFERENCED", f"project:{identifier}")
            if "/" in path:
                parent = path.rsplit("/", 1)[0]
                rule("PROJECT", parent + "/files", True, "REFERENCED", f"project:{identifier}:extracted")
        for row in rows("render_outputs", {"id", "attempt_id", "storage_path"}):
            identifier = positive_id(row["id"])
            positive_id(row["attempt_id"])
            rule("OUTPUT", row["storage_path"], False, "REFERENCED", f"render_output:{identifier}")
        for row in rows("task_attempts", {"id", "status"}):
            identifier = positive_id(row["id"])
            if not isinstance(row["status"], str) or row["status"] not in ATTEMPT_STATUSES:
                raise DiagnosticError("Attempt 상태가 유효하지 않습니다.")
            evidence = f"task_attempt:{identifier}:{row['status']}:eligibility_not_checked"
            rule("OUTPUT", f"attempt-results/{identifier}", True, "ACTIVE_OR_RECOVERY_PENDING", evidence)
            rule("OUTPUT", f"attempt-logs/{identifier}.log", False, "ACTIVE_OR_RECOVERY_PENDING", evidence)
        for section in ("job_deletion_file", "project_deletion_file"):
            for row in rows(section, {"storage_kind", "relative_path"}):
                if row["storage_kind"] not in ("PROJECT", "OUTPUT"):
                    raise DiagnosticError("정리 목록의 저장소 종류가 유효하지 않습니다.")
                rule(row["storage_kind"], row["relative_path"], True, "CLEANUP_PENDING", section)
        analysis_uses = list(rows("project_analysis_use", {"id", "project_id", "phase"}))
        for row in analysis_uses:
            positive_id(row["project_id"])
            if not isinstance(row["id"], str) or not row["id"] or row["phase"] not in ("PREPARING", "LAUNCHING", "RUNNING"):
                raise DiagnosticError("분석 사용 기록이 유효하지 않습니다.")
        for row in rows("worker_journals", {"directory_name", "attempt_id", "worker_id", "phase"}):
            identifier = positive_id(row["attempt_id"])
            positive_id(row["worker_id"])
            directory = relative_path(row["directory_name"])
            if "/" in directory or not directory.startswith(str(identifier) + "-") or len(directory) <= len(str(identifier)) + 1:
                raise DiagnosticError("저널 디렉터리와 Attempt 식별자가 일치하지 않습니다.")
            if not isinstance(row["phase"], str) or row["phase"] not in JOURNAL_PHASES:
                raise DiagnosticError("저널 상태가 유효하지 않습니다.")
            classification = "RETAINED_JOURNAL" if row["phase"] in {"STOPPED", "STOP_CONFIRMED", "HELD_TARGET_REMOVED"} else "ACTIVE_OR_RECOVERY_PENDING"
            rule("WORKER", "result-recovery/" + directory, True, classification, f"result_journal:{identifier}:{row['phase']}:projection_only")
        uses = {"PROJECT_UPLOAD": ("PROJECT", "DIRECTORY"), "UPLOAD": ("OUTPUT", "FILE"), "ANALYSIS": ("ANALYSIS", "DIRECTORY")}
        for row in rows("observed_uses", {"storage_kind", "relative_path", "path_kind", "use_kind"}):
            if not isinstance(row["use_kind"], str) or uses.get(row["use_kind"]) != (row["storage_kind"], row["path_kind"]):
                raise DiagnosticError("활성 경로 관측의 종류가 유효하지 않습니다.")
            rule(row["storage_kind"], row["relative_path"], row["path_kind"] == "DIRECTORY", "ACTIVE_OR_RECOVERY_PENDING", "observed_use:" + row["use_kind"] + ":projection_only")
        return Snapshot(tuple(rules), document["capture_started_at"], document["capture_finished_at"],
                        tuple(sorted(SECTIONS - document.keys())), len(analysis_uses))


def classify(snapshot, storage_kind, path):
    """근거가 없거나 정리 목록과 참조가 충돌하면 처분 가능성을 추정하지 않는다."""
    rules = [rule for rule in snapshot.rules if rule.matches(storage_kind, path)]
    evidence = sorted({rule.evidence for rule in rules})
    classes = {rule.classification for rule in rules}
    if not classes:
        if storage_kind == "OUTPUT" and path.startswith("attempt-results/staging/"):
            evidence = ["staging_has_no_attempt_identity"]
        elif storage_kind == "ANALYSIS":
            evidence = ["analysis_use_does_not_identify_workspace"]
        else:
            evidence = ["no_matching_evidence_not_a_deletion_candidate"]
        return "UNKNOWN", evidence
    if "CLEANUP_PENDING" in classes and len(classes) > 1:
        return "UNKNOWN", evidence + ["conflicting_snapshot_evidence"]
    for category in ("REFERENCED", "CLEANUP_PENDING", "RETAINED_JOURNAL", "ACTIVE_OR_RECOVERY_PENDING"):
        if category in classes:
            return category, evidence
    raise AssertionError("분류 규칙이 누락됐습니다.")


def diagnose(roots, snapshot, max_entries=10000, max_depth=32):
    """파일 내용은 열지 않으며 관찰 중 감지한 변경·링크·접근 실패를 UNKNOWN으로 남긴다."""
    if not roots or roots.keys() - STORAGE_KINDS or type(max_entries) is not int or max_entries < 1 or type(max_depth) is not int or max_depth < 1:
        raise DiagnosticError("저장 루트와 스캔 상한이 유효하지 않습니다.")
    roots = {kind: Path(path) for kind, path in roots.items()}
    for root in roots.values():
        if root == root.parent or not stat.S_ISDIR(checked_path(root).st_mode):
            raise DiagnosticError("저장 루트는 파일 시스템 루트가 아닌 실제 디렉터리여야 합니다.")
    paths = list(roots.values())
    if any(first == second or first in second.parents or second in first.parents for index, first in enumerate(paths) for second in paths[index + 1:]):
        raise DiagnosticError("저장 루트가 서로 겹칩니다.")
    entries, issues, invalid_prefixes = [], [], []
    reached_limit = False

    def issue(kind, path, code, invalidate=True):
        issues.append({"storage_kind": kind, "path": path, "code": code})
        if invalidate:
            invalid_prefixes.append((kind, path))

    def visit(kind, directory, depth):
        nonlocal reached_limit
        root = roots[kind]
        relative = directory.relative_to(root).as_posix()
        try:
            before = checked_path(directory)
            if depth > max_depth:
                issue(kind, relative, "MAX_DEPTH")
                return
            with os.scandir(directory) as children:
                for child in children:
                    if len(entries) >= max_entries:
                        reached_limit = True
                        issue(kind, relative, "MAX_ENTRIES", invalidate=False)
                        return
                    path = Path(child.path)
                    name = path.relative_to(root).as_posix()
                    # Windows DirEntry.stat는 inode/dev를 0으로 돌려주므로 재검사와 같은 lstat를 사용한다.
                    attributes = path.lstat()
                    file_type = "LINK" if linked(attributes) else "DIRECTORY" if stat.S_ISDIR(attributes.st_mode) else "FILE" if stat.S_ISREG(attributes.st_mode) else "OTHER"
                    entries.append({"storage_kind": kind, "path": name, "type": file_type,
                                    "size_bytes": attributes.st_size if file_type == "FILE" else None,
                                    "_signature": signature(attributes)})
                    if file_type == "DIRECTORY":
                        visit(kind, path, depth + 1)
                    if reached_limit:
                        return
            if signature(before) != signature(checked_path(directory)):
                issue(kind, relative, "DIRECTORY_CHANGED")
        except DiagnosticError:
            issue(kind, relative, "UNSAFE_PATH")
        except OSError:
            issue(kind, relative, "FILESYSTEM_OBSERVATION_FAILED")

    for kind, root in roots.items():
        if reached_limit:
            break
        visit(kind, root, 0)
    for entry in entries:
        kind, name = entry["storage_kind"], entry["path"]
        try:
            if signature(checked_path(roots[kind] / name)) != entry["_signature"]:
                issue(kind, name, "ENTRY_CHANGED")
        except (DiagnosticError, OSError):
            issue(kind, name, "ENTRY_UNAVAILABLE_OR_UNSAFE")
        del entry["_signature"]
        classification, evidence = classify(snapshot, kind, name)
        if entry["type"] not in {"FILE", "DIRECTORY"}:
            classification, evidence = "UNKNOWN", ["link_or_special_file_not_followed"]
        entry.update(classification=classification, evidence=evidence, deletion_authorized=False)
    # 뒤쪽 관찰에서 부모 디렉터리 변경을 감지한 경우도 기존 참조 판정을 유지하지 않는다.
    for entry in entries:
        if any(kind == entry["storage_kind"] and (prefix == "." or entry["path"] == prefix or entry["path"].startswith(prefix + "/")) for kind, prefix in invalid_prefixes):
            entry["classification"] = "UNKNOWN"
            entry["evidence"].append("filesystem_observation_inconsistent")
    return {
        "version": 1, "deletion_authorized": False, "consistency": "NON_ATOMIC_OBSERVATION",
        "observed_at": datetime.now(timezone.utc).isoformat(),
        "snapshot": {"capture_started_at": snapshot.started_at, "capture_finished_at": snapshot.finished_at,
                     "missing_sections": snapshot.missing_sections, "analysis_use_count_without_workspace_mapping": snapshot.analysis_use_count},
        "warnings": ["모든 분류는 입력 기록 시점의 근거이며 삭제·실행·결과 채택 권한이 아닙니다.",
                     "DB와 파일 관찰은 비원자적이며 모든 동시 변경을 탐지하지 못합니다."],
        "scan_complete": not issues, "issues": issues,
        "counts": dict(sorted(Counter(entry["classification"] for entry in entries).items())),
        "entries": sorted(entries, key=lambda entry: (entry["storage_kind"], entry["path"])),
    }


def main(arguments=None):
    parser = argparse.ArgumentParser(description="파일을 변경하지 않고 소유권 근거를 대조합니다. 삭제 가능한 파일을 판정하지 않습니다.")
    parser.add_argument("--snapshot", required=True, type=Path)
    for name in ("project", "output", "analysis", "worker"):
        parser.add_argument("--" + name + "-root", type=Path)
    args = parser.parse_args(arguments)
    roots = {name.upper(): getattr(args, name + "_root") for name in ("project", "output", "analysis", "worker") if getattr(args, name + "_root") is not None}
    try:
        report = diagnose(roots, Snapshot.parse(read_snapshot(args.snapshot)))
    except (DiagnosticError, OSError) as failure:
        # 외부 예외의 절대 경로·원본 JSON·비밀값은 진단 응답에 복사하지 않는다.
        message = str(failure) if isinstance(failure, DiagnosticError) else "입력 파일 또는 저장 루트를 읽을 수 없습니다."
        print(json.dumps({"error": message, "deletion_authorized": False}, ensure_ascii=False), file=sys.stderr)
        return 2
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["scan_complete"] else 1


if __name__ == "__main__":
    sys.exit(main())
