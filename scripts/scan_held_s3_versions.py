"""HELD 전송의 후발 버전을 읽기 전용으로 관측한다."""
import argparse
from base64 import b64decode, b64encode
from contextlib import contextmanager, closing
from datetime import datetime, timezone
from hashlib import sha256
import json
import logging
import os
from pathlib import Path
import re
import sqlite3
import sys
import time
from urllib.parse import urlsplit

import diagnose_held_s3_gc as diagnostic


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)


def digest(value):
    return sha256(value.encode()).hexdigest()


def now():
    return datetime.now(timezone.utc).isoformat()


def emit(event, **fields):
    print(encode(dict(at=now(), event=event, state="HELD", canDelete=False, **fields)), flush=True)


def fingerprint(endpoint, region, bucket):
    # 서버 URI.normalize() 결과와 동일한 정규형만 입력받는다. 끝 슬래시는 보존한다.
    uri = urlsplit(endpoint)
    if (uri.scheme not in ("http", "https") or not uri.hostname or uri.username is not None
            or "?" in endpoint or "#" in endpoint or "\\" in endpoint or "//" in uri.path
            or any(part in (".", "..") for part in uri.path.split("/"))
            or not endpoint.startswith(uri.scheme + "://")
            or not re.fullmatch(r"[!-~]+", endpoint)
            or not re.fullmatch(r"[a-zA-Z0-9-]+", region)
            or not re.fullmatch(r"[a-zA-Z0-9_.-]+", bucket)):
        raise ValueError("정규화된 대상 설정이 필요합니다.")
    return digest("\n".join((endpoint, region, bucket)))


def valid_target(row, transfer, bucket, target):
    source = row["source_snapshot"]
    attempt = source.get("attempt_id")
    return (row["transfer_id"] == transfer == source.get("id")
            and diagnostic.positive(attempt)
            and source.get("storage_target_fingerprint") == target
            and source.get("bucket") == bucket
            and source.get("object_key") == f"attempt-results/{attempt}/transfers/{transfer}")


def valid_handoff(row):
    source = row["source_snapshot"]
    return (row["kind"] == "handoff" and row["state"] == "HELD"
            and row["reason"] == "DOMAIN_DELETION"
            and type(row["snapshot_schema_version"]) is int and row["snapshot_schema_version"] == 1
            and all(diagnostic.positive(row.get(k)) for k in ("job_id", "project_id"))
            and all(diagnostic.positive(source.get(k)) for k in ("task_id", "attempt_id", "execution_round"))
            and source.get("id") == row["transfer_id"])


# 큰 명세는 전송하지 않는다. 축약한 탐색용 메타데이터는 진단기에 전달하지 않는다.
OWNERS = """
    WITH owners AS (
        SELECT 'original' AS kind, id AS transfer_id, state, NULL::text AS reason,
               NULL::integer AS snapshot_schema_version, NULL::bigint AS job_id,
               NULL::bigint AS project_id, to_jsonb(t) AS s
        FROM result_transfer t WHERE id = %s
        UNION ALL
        SELECT 'handoff', transfer_id, state, reason, snapshot_schema_version,
               job_id, project_id, source_snapshot
        FROM held_result_transfer WHERE transfer_id = %s
    )
    SELECT kind, transfer_id::text, state, reason, snapshot_schema_version, job_id, project_id,
           CASE WHEN kind = 'handoff' AND octet_length(s::text) <= %s THEN s END AS full_source,
           raw IS NOT NULL AND NOT usable AS invalid_receipt,
           jsonb_build_object('id', s->'id', 'attempt_id', s->'attempt_id',
              'task_id', s->'task_id', 'execution_round', s->'execution_round',
              'bucket', s->'bucket', 'object_key', s->'object_key',
              'storage_target_fingerprint', s->'storage_target_fingerprint',
              'purpose', s->'purpose', 'input_fingerprint', s->'input_fingerprint',
              'expected_size', s->'expected_size', 'file_format', s->'file_format',
              'worker_whole_sha256', s->'worker_whole_sha256', 'upload_mode', s->'upload_mode',
              'multipart_upload_id', s->'multipart_upload_id',
              'storage_checksum_type', s->'storage_checksum_type',
              'storage_checksum_algorithm', s->'storage_checksum_algorithm',
              'storage_checksum_value', s->'storage_checksum_value',
              'version_id', s->'version_id', 'multipart_operation', s->'multipart_operation',
              'late_put_receipt', CASE WHEN octet_length((s->'late_put_receipt')::text) <= 65536
                   THEN s->'late_put_receipt' END,
              'late_multipart_receipt', CASE WHEN octet_length(late::text) <= 65536 THEN late END,
              'multipart_receipt', CASE WHEN octet_length(raw) <= 65536 AND usable THEN raw END,
              'put_version', CASE WHEN length(s#>>'{late_put_receipt,version_id}') <= 2048
                   THEN s#>'{late_put_receipt,version_id}' END,
              'complete_versions', (SELECT jsonb_agg(jsonb_build_object(
                  'version', item->'versionId',
                  'type', CASE WHEN length(item->>'checksumType') <= 64 THEN item->'checksumType' END,
                  'sha', CASE WHEN length(item->>'checksum') <= 128 THEN item->'checksum' END,
                  'parts', totals.parts, 'size', totals.size))
                  FROM (VALUES (CASE WHEN octet_length(raw) > 65536 AND usable THEN raw::json END),
                               (CASE WHEN octet_length(late::text) > 65536 THEN late::json END)) AS large(item)
                  CROSS JOIN LATERAL (
                      SELECT count(*) AS parts,
                             CASE WHEN count(*) BETWEEN 1 AND 10000 AND count(*) = count(n)
                                   AND max(n) <= 5::bigint * 1024 * 1024 * 1024 THEN sum(n) END AS size
                      FROM (
                          SELECT CASE WHEN json_typeof(part->'size') = 'number'
                                       AND part->>'size' ~ '^[1-9][0-9]{0,9}$'
                                      THEN (part->>'size')::bigint END AS n
                          FROM json_array_elements(CASE WHEN json_typeof(item->'listParts') = 'array'
                                                       THEN item->'listParts' END) AS p(part)
                      ) sizes
                  ) totals
                  WHERE item->>'operation'='COMPLETE' AND length(item->>'versionId') <= 2048)
           ) AS metadata
    FROM owners CROSS JOIN LATERAL
        (SELECT s->>'multipart_receipt' AS raw, s->'late_multipart_receipt' AS late) receipts
    CROSS JOIN LATERAL (
        SELECT CASE WHEN pg_input_is_valid(raw, 'jsonb')
                    THEN raw IS JSON OBJECT WITH UNIQUE KEYS ELSE false END AS usable
    ) validation
"""
OUTPUTS = """
    SELECT storage_backend, storage_bucket, storage_object_key, storage_version_id
    FROM render_output WHERE storage_backend = 'S3'
    AND storage_bucket = %s AND storage_object_key = %s
"""
TRANSFERS = """
    SELECT id::text, bucket, object_key, version_id FROM result_transfer
    WHERE id = %s OR (bucket = %s AND object_key = %s)
"""


def evidence_versions(source):
    versions = [source.get("version_id"), source.get("put_version")]
    versions.extend(item["version"] for item in source.get("complete_versions") or [])
    put = source.get("late_put_receipt")
    if isinstance(put, dict):
        versions.append(put.get("version_id"))
    for receipt in (source.get("late_multipart_receipt"),
                    diagnostic.stored_object(source.get("multipart_receipt"))):
        if isinstance(receipt, dict) and receipt.get("operation") == "COMPLETE":
            versions.append(receipt.get("versionId"))
    return {v for v in versions if diagnostic.locator(source.get("bucket"), source.get("object_key"), v)}


class Database:
    def __init__(self, connection):
        self.connection = connection

    def ids(self, kind, after, limit):
        table, column = (("result_transfer", "id") if kind == "original"
                         else ("held_result_transfer", "transfer_id"))
        seek = f"AND {column} > %s" if after else ""
        sql = f"SELECT {column}::text AS uid FROM {table} WHERE state='HELD' {seek} ORDER BY {column} LIMIT %s"
        params = (after, limit) if after else (limit,)
        return [row["uid"] for row in self.connection.execute(sql, params)]

    def owners(self, transfer):
        rows = self.connection.execute(OWNERS, (transfer, transfer, diagnostic.MAX_BYTES)).fetchall()
        for row in rows:
            full = row.pop("full_source")
            row["oversize"] = row["kind"] == "handoff" and full is None
            # 기존 진단기가 거부하는 손상 TEXT는 원문으로 진단한다. JSONB에서만 거부되는
            # 객체는 Python에서 유효한 COMPLETE 근거로 해석될 수 있어 축약 정보만 쓴다.
            if (row.pop("invalid_receipt") and full is not None
                    and diagnostic.stored_object(full.get("multipart_receipt")) is not None):
                row["diagnosticSkipped"] = "INVALID_MULTIPART_RECEIPT"
                full = None
            row["source_snapshot"] = full if full is not None else row["metadata"]
            del row["metadata"]
        return rows

    def refresh(self, transfer, bucket, key, observed):
        with self.connection.transaction():
            self.connection.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            rows = self.owners(transfer)
            versions = set(observed)
            for row in rows:
                versions.update(evidence_versions(row["source_snapshot"]))
            # 즉시 보호 조회에는 진단용 목록 상한을 적용하지 않는다.
            exact = self.connection.execute(OUTPUTS + " AND storage_version_id = ANY(%s::text[])",
                                            (bucket, key, list(versions)))
            live = {row["storage_version_id"] for row in exact}
            limit = diagnostic.MAX_REFERENCES + 1
            outputs = self.connection.execute(OUTPUTS + " LIMIT %s", (bucket, key, limit)).fetchall()
            transfers = self.connection.execute(TRANSFERS + " LIMIT %s", (transfer, bucket, key, limit)).fetchall()
            return rows, live, outputs, transfers


def review(initial, refreshed, bucket, target):
    rows, live, outputs, transfers = refreshed
    transfer = initial["transfer_id"]
    source = initial["source_snapshot"]
    report = {"liveExact": bool(live), "liveTransfer": bool(transfers)}
    if (len(rows) != 1 or not valid_target(rows[0], transfer, bucket, target)
            or any(encode(rows[0]["source_snapshot"].get(k)) != encode(source.get(k))
                   for k in ("task_id", "execution_round", "object_key", "purpose", "input_fingerprint",
                             "expected_size", "file_format", "worker_whole_sha256", "upload_mode",
                             "multipart_upload_id"))
            or rows[0]["state"] != "HELD"):
        return dict(report, ownership="UNRESOLVED")
    row = rows[0]
    current = row["source_snapshot"]
    if current.get("multipart_operation") == "COMPLETING":
        report["completeOutcomeUnknown"] = True
    if row["kind"] == "original":
        return dict(report, ownership="ORIGINAL" if initial["kind"] == "original" else "UNRESOLVED")
    if not valid_handoff(row) or (initial["kind"] == "handoff" and any(
            initial[k] != row[k] for k in ("job_id", "project_id"))):
        return dict(report, ownership="UNRESOLVED")
    report["ownership"] = "MOVED" if initial["kind"] == "original" else "HANDOFF"
    if row["oversize"] or max(len(outputs), len(transfers)) > diagnostic.MAX_REFERENCES:
        return dict(report, diagnosticSkipped="PROJECTION_LIMIT")
    if "diagnosticSkipped" in row:
        return dict(report, diagnosticSkipped=row["diagnosticSkipped"])
    held = {k: v for k, v in row.items() if k not in ("oversize", "kind")}
    projection = dict(schemaVersion=1, capturedAt=now(), held=held,
                      liveOutputs=outputs, liveTransfers=transfers)
    if len(encode(projection).encode()) > diagnostic.MAX_BYTES:
        return dict(report, diagnosticSkipped="PROJECTION_LIMIT")
    report["existingEvidence"] = diagnostic.classify(projection)
    return report


ZERO = ""
KINDS = ("original", "handoff")


class Progress:
    """단일 로컬 파일을 실행 내내 독점한다. 외부 호출 중에는 쓰기 TX를 열지 않는다."""
    def __init__(self, db, namespace, capacity, fresh):
        self.db = db
        db.execute("PRAGMA locking_mode=EXCLUSIVE")
        db.execute("BEGIN EXCLUSIVE")
        if db.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise ValueError("진행 기록이 손상되었습니다.")
        page_size = db.execute("PRAGMA page_size").fetchone()[0]
        pages = capacity // page_size
        if pages < 3 or db.execute(f"PRAGMA max_page_count={pages}").fetchone()[0] > pages:
            raise ValueError("진행 기록 공간이 부족합니다.")
        if fresh:
            db.execute("CREATE TABLE progress(id TEXT PRIMARY KEY, body TEXT NOT NULL, checksum TEXT NOT NULL)")
            self.cursor = dict(namespace=namespace, original=ZERO, handoff=ZERO, turn=0)
            self.save()
        else:
            self.cursor = self.read("cursor")
            if not self.cursor or self.cursor["namespace"] != namespace:
                raise ValueError("진행 기록 환경이 다릅니다.")
            db.commit()

    def read(self, name):
        row = self.db.execute("SELECT body, checksum FROM progress WHERE id=?", (name,)).fetchone()
        if row is None:
            return None
        if digest(name + row[0]) != row[1]:
            raise ValueError("진행 기록 검증에 실패했습니다.")
        return json.loads(row[0])

    def bind_database(self, info):
        identity = digest(encode([info.host, info.port, info.dbname, info.user]))
        if self.cursor.get("database", identity) != identity:
            raise ValueError("진행 기록의 DB 연결 대상이 다릅니다.")
        self.cursor["database"] = identity
        self.save()

    def save(self, name=None, value=None):
        with self.db:
            for identity, state in (("cursor", self.cursor), (name, value)):
                if identity is not None:
                    body = encode(state)
                    self.db.execute("INSERT OR REPLACE INTO progress VALUES(?,?,?)",
                                    (identity, body, digest(identity + body)))


@contextmanager
def progress(path, namespace, capacity):
    if (not path.name or str(path).lower().startswith("file:") or ":" in path.name
            or getattr(os.path, "isreserved", lambda _: False)(str(path)) or (path.exists() and not path.is_file())):
        raise ValueError("영속 로컬 SQLite 파일이 필요합니다.")
    fresh = not path.exists()
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=rwc", uri=True, timeout=0)) as db:
        if not db.execute("PRAGMA database_list").fetchone()[2]:
            raise ValueError("비영속 SQLite 경로입니다.")
        yield Progress(db, namespace, capacity, fresh)


def candidates(database, state, limit):
    # 두 큐의 시작점과 다음 차례를 영속화한다. 대기 중인 행도 건너뛴 위치를 기록한다.
    cursor = state.cursor
    queues = {}
    for kind in KINDS:
        after = cursor[kind]
        ids = database.ids(kind, after, limit)
        if len(ids) < limit and after != ZERO:
            ids.extend(uid for uid in database.ids(kind, ZERO, limit - len(ids)) if uid <= after)
        queues[kind] = iter(ids)
    seen = set()
    while queues:
        kind = KINDS[cursor["turn"]]
        cursor["turn"] ^= 1
        if kind not in queues:
            continue
        uid = next(queues[kind], None)
        if uid is None:
            del queues[kind]
            continue
        cursor[kind] = uid
        if uid not in seen:
            seen.add(uid)
            yield kind, uid


class Exhausted(Exception):
    pass


class Budget:
    def __init__(self, args):
        self.end = time.monotonic() + args.seconds
        self.remaining = {"ListObjectVersions": args.lists, "HeadObject": args.heads}
        self.local = {}

    def start(self, args):
        self.local = {"ListObjectVersions": args.target_lists, "HeadObject": args.target_heads}

    def available(self, operation):
        return time.monotonic() < self.end and min(self.remaining[operation], self.local[operation]) > 0

    def charge(self, operation):
        if not self.available(operation):
            raise Exhausted()
        self.remaining[operation] -= 1
        self.local[operation] -= 1


def s3_client(args, budget):
    import boto3
    from botocore.config import Config

    config = Config(connect_timeout=2, read_timeout=5, retries={"mode": "standard", "total_max_attempts": 2},
                    s3={"addressing_style": "path"}, signature_version="s3v4")
    client = boto3.client("s3", endpoint_url=args.endpoint, region_name=args.region, config=config,
                          aws_access_key_id=os.environ["HELD_ACCESS_KEY"],
                          aws_secret_access_key=os.environ["HELD_SECRET_KEY"],
                          aws_session_token=os.getenv("HELD_SESSION_TOKEN"))
    # SDK 내부 재시도도 전송 직전에 차감한다.
    def before_send(event_name, **kwargs):
        operation = event_name.split(".")[-1]
        if operation not in budget.remaining:
            raise ValueError("허용하지 않은 S3 요청입니다.")
        budget.charge(operation)

    client.meta.events.register_first("before-send.s3", before_send)
    return client


def page(response, key, marker, size):
    pending = []
    entries = response.get("Versions", [])
    deletes = response.get("DeleteMarkers", [])
    if len(entries) + len(deletes) > size or type(response.get("IsTruncated")) is not bool:
        raise ValueError("버전 페이지 형식이 잘못되었습니다.")
    for group, kind in ((entries, "VERSION"), (deletes, "DELETE_MARKER")):
        for item in group:
            if item["Key"] == key:
                pending.append([kind, item.get("VersionId")])
    following = None
    if response["IsTruncated"]:
        following = [response.get("NextKeyMarker"), response.get("NextVersionIdMarker")]
        if (not all(diagnostic.text(v) for v in following)
                or not following[0].startswith(key)):
            raise ValueError("후속 페이지 위치가 잘못되었습니다.")
        # 접두사가 같은 다른 키에 도달하면 정렬상 정확한 키 구간은 끝났다.
        if following[0] != key:
            following = None
        elif following == marker or not pending:
            raise MarkerCycle()
    return pending, following


def split_checksum(value):
    if not isinstance(value, str):
        return None, None
    base, sep, count = value.partition("-")
    if sep and not re.fullmatch("(?:[1-9][0-9]{0,3}|10000)", count):
        return None, None
    return diagnostic.listed_sha(base), int(count) if sep else None


def valid_parts_count(response):
    count = response.get("PartsCount", 1)
    return diagnostic.positive(count) and count <= 10000


def compare_head(response, version, source):
    """동일 버전의 근거만 대조한다. 응답 원문은 출력하지 않는다."""
    issues = []
    size = response.get("ContentLength")
    if not diagnostic.positive(size):
        issues.append("SIZE_MISSING" if size is None else "SIZE_INVALID")
    kind = response.get("ChecksumType")
    if kind is None:
        issues.append("TYPE_UNSPECIFIED")
    elif kind not in ("FULL_OBJECT", "COMPOSITE"):
        issues.append("TYPE_INVALID")
    value = response.get("ChecksumSHA256")
    actual, count = split_checksum(value)
    if value is None:
        issues.append("SHA_MISSING")
    elif value == "":
        issues.append("SHA_EMPTY")
    elif actual is None:
        issues.append("SHA_INVALID")
        try:
            base = value.partition("-")[0] if isinstance(value, str) else ""
            decoded = b64decode(base, validate=True)
            if not base or b64encode(decoded).decode() != base:
                issues.append("SHA_ENCODING_INVALID")
            elif len(decoded) != 32:
                issues.append("SHA_LENGTH_INVALID")
            else:
                issues.append("PART_COUNT_INVALID")
        except ValueError:
            issues.append("SHA_ENCODING_INVALID")
    elif kind in ("FULL_OBJECT", "COMPOSITE") and (kind == "COMPOSITE") != (count is not None):
        issues.append("TYPE_VALUE_CONFLICT")
    if kind == "COMPOSITE" and not valid_parts_count(response) and "PART_COUNT_INVALID" not in issues:
        issues.append("PART_COUNT_INVALID")
    if not source or version not in evidence_versions(source):
        return issues + ["NO_SAME_VERSION_EVIDENCE"]

    sizes = [source.get("expected_size")]
    checksums = []
    counts = []
    for item in source.get("complete_versions") or []:
        if item["version"] == version:
            checksums.append((item["type"], item["sha"], "SHA256"))
            sizes.append(item.get("size"))
            if not diagnostic.positive(item.get("size")):
                issues.append("SIZE_EVIDENCE_MISSING")
            if diagnostic.positive(item["parts"]):
                counts.append(item["parts"])
    confirmed = source.get("confirmed_output")
    if (isinstance(confirmed, dict) and diagnostic.output_locator(confirmed) ==
            (source["bucket"], source["object_key"], version) and confirmed.get("result_transfer_id") == source["id"]):
        sizes.append(confirmed.get("file_size"))
        checksums.append((confirmed.get("storage_checksum_type"), confirmed.get("storage_checksum_value"), "SHA256"))
    for row in (source, source.get("late_put_receipt")):
        if isinstance(row, dict) and row.get("version_id") == version:
            if row is not source:
                sizes.append(row.get("content_length"))
            checksums.append((row.get("storage_checksum_type"), row.get("storage_checksum_value"),
                              row.get("storage_checksum_algorithm")))
    for receipt in (source.get("late_multipart_receipt"), diagnostic.stored_object(source.get("multipart_receipt"))):
        if (isinstance(receipt, dict) and receipt.get("operation") == "COMPLETE"
                and receipt.get("versionId") == version):
            checksums.append((receipt.get("checksumType"), receipt.get("checksum"), "SHA256"))
            parts = receipt.get("listParts")
            if isinstance(parts, list) and parts:
                counts.append(len(parts))
            if (isinstance(parts, list) and 1 <= len(parts) <= 10000 and
                    all(isinstance(p, dict) and diagnostic.part_size(p.get("size")) for p in parts)):
                sizes.append(sum(p["size"] for p in parts))
            else:
                issues.append("SIZE_EVIDENCE_MISSING")
    if not any(diagnostic.positive(n) for n in sizes):
        issues.append("SIZE_EVIDENCE_MISSING")
    if diagnostic.positive(size) and any(diagnostic.positive(n) and n != size for n in sizes):
        issues.append("SIZE_CONFLICT")
    comparable = False
    for expected_type, expected_value, algorithm in checksums:
        if expected_type not in ("FULL_OBJECT", "COMPOSITE"):
            issues.append("TYPE_EVIDENCE_MISSING")
        elif kind is not None and kind != expected_type:
            issues.append("TYPE_CONFLICT")
        expected, part_count = split_checksum(expected_value)
        if algorithm != "SHA256" or expected is None:
            continue
        if part_count:
            counts.append(part_count)
        # 타입이 양쪽 모두 미제공된 PUT도 저장된 SHA 바이트만 비교한다. 타입 추론은 하지 않는다.
        same_shape = (kind in ("FULL_OBJECT", "COMPOSITE") or
                      (kind is None and source.get("upload_mode") == "PUT" and count is part_count is None))
        if expected_type == kind and same_shape and actual is not None:
            comparable = True
            if actual != expected:
                issues.append("SHA_CONFLICT")
    if not comparable:
        issues.append("CHECKSUM_NOT_COMPARABLE")
    if kind == "COMPOSITE":
        if not counts or count is None:
            issues.append("PART_COUNT_EVIDENCE_MISSING")
        elif any(n != count for n in counts) or response.get("PartsCount", count) != count:
            issues.append("PART_COUNT_CONFLICT")
    return list(dict.fromkeys(issues))


def head_result(response, version):
    if response.get("VersionId") != version:
        return "VERSION_MISMATCH"
    if response.get("DeleteMarker"):
        return "DELETE_MARKER"
    kind = response.get("ChecksumType")
    checksum = response.get("ChecksumSHA256")
    if kind is None:
        if checksum is None:
            return "CHECKSUM_MISSING"
        if checksum == "":
            return "SHA_EMPTY"
        return "TYPE_UNSPECIFIED" if split_checksum(checksum)[0] else "SHA_INVALID"
    if kind == "FULL_OBJECT" and diagnostic.listed_sha(checksum):
        return "FULL_OBJECT"
    if kind == "COMPOSITE" and valid_parts_count(response) and all(split_checksum(checksum)):
        return "COMPOSITE"
    return "CHECKSUM_INVALID_OR_UNKNOWN"


def failure_code(error):
    status = getattr(error, "response", {}).get("ResponseMetadata", {}).get("HTTPStatusCode")
    return {404: "NOT_FOUND", 403: "DENIED", 405: "METHOD_NOT_ALLOWED"}.get(status, "REQUEST_FAILED")


# 최근 이력 밖의 긴 순환도 일정 공간에서 검출하도록 비교 기준 간격을 두 배씩 늘린다.
HISTORY_LIMIT = 64


def record_marker(work, following):
    if work["preview"] or not following:
        return
    token = digest(encode(following))
    history = work.setdefault("history", [])
    if token in history or token == work.get("anchor"):
        raise MarkerCycle()
    if work.get("distance", 0) >= work.get("span", 0):
        work.update(anchor=token, distance=0, span=max(1, 2 * work.get("span", 0)))
    work["distance"] += 1
    work["history"] = (history + [token])[-HISTORY_LIMIT:]


class MarkerCycle(Exception):
    pass


def reset_walk(work):
    work.update(marker=None, following=None, preview=False, history=[], anchor=None, distance=0, span=0)


def observe(client, budget, args, state, name, work, key):
    marker = None if work["preview"] else work["marker"]
    observations = []
    if not work["pending"]:
        if not budget.available("ListObjectVersions"):
            raise Exhausted()
        params = dict(Bucket=args.bucket, Prefix=key, MaxKeys=args.page_size)
        if marker:
            params.update(KeyMarker=marker[0], VersionIdMarker=marker[1])
        before = budget.remaining["ListObjectVersions"]
        try:
            response = client.list_object_versions(**params)
        except Exhausted as error:
            if before == budget.remaining["ListObjectVersions"]:
                raise
            raise RuntimeError("목록 재시도 예산이 소진되었습니다.") from error
        pending, following = page(response, key, marker, args.page_size)
        record_marker(work, following)
        work.update(pending=pending, following=following)
        state.save(name, work)

    for kind, version in work["pending"]:
        identity = diagnostic.locator(args.bucket, key, version)
        response = None
        status = kind
        if kind == "VERSION":
            if not identity:
                status = "NO_EXACT_VERSION"
            elif not budget.available("HeadObject"):
                break
            else:
                before = budget.remaining["HeadObject"]
                try:
                    response = client.head_object(Bucket=args.bucket, Key=key, VersionId=version,
                                                  ChecksumMode="ENABLED")
                    status = head_result(response, version)
                except Exhausted:
                    if before == budget.remaining["HeadObject"]:
                        break
                    status = "RETRY_EXHAUSTED"
                except Exception as error:
                    status = failure_code(error)
        observations.append((version if identity else None, status, response))
    return observations


def advance(work, consumed):
    del work["pending"][:consumed]
    if not work["pending"]:
        if work["preview"]:
            work["preview"] = False
        else:
            work["preview"] = bool(work["marker"] and work["following"])
            work["marker"] = work["following"]
        work["following"] = None
        if not work["marker"]:
            reset_walk(work)


def inspect_target(database, client, args, budget, state, kind, transfer, target, work):
    rows = database.owners(transfer)
    name = digest(transfer)
    if (len(rows) != 1 or rows[0]["kind"] != kind or rows[0]["state"] != "HELD"
            or not valid_target(rows[0], transfer, args.bucket, target)
            or (kind == "handoff" and not valid_handoff(rows[0]))):
        emit("TARGET_UNRESOLVED", transferHash=name, origin=kind)
        return False
    initial = rows[0]
    key = initial["source_snapshot"]["object_key"]
    if work["keyHash"] not in (None, digest(key)):
        emit("KEY_CHANGED", transferHash=name, origin=kind)
        return False
    work["keyHash"] = digest(key)
    failed = False
    while work["pending"] or budget.available("ListObjectVersions"):
        error_code = None
        preview = work["preview"]
        try:
            observations = observe(client, budget, args, state, name, work, key)
        except MarkerCycle:
            observations = []
            error_code = "MARKER_NO_PROGRESS"
            reset_walk(work)
        except sqlite3.Error:
            raise
        except Exhausted:
            break
        except Exception as error:
            observations = []
            error_code = failure_code(error)
        known = evidence_versions(initial["source_snapshot"])
        versions = {v for v, _, _ in observations if v is not None}
        refreshed = database.refresh(transfer, args.bucket, key, versions | known)
        report = review(initial, refreshed, args.bucket, target)
        if report["ownership"] != "UNRESOLVED":
            known.update(evidence_versions(refreshed[0][0]["source_snapshot"]))
        details = []
        current = refreshed[0][0]["source_snapshot"] if report["ownership"] != "UNRESOLVED" else None
        for version, status, response in observations:
            comparison = None
            if response is not None and status not in ("VERSION_MISMATCH", "DELETE_MARKER"):
                comparison = compare_head(response, version, current)
            identity = diagnostic.locator(args.bucket, key, version)
            details.append(dict(locatorFingerprint=digest(encode(identity)) if identity else None,
                                observation=status, comparison=comparison, liveExact=version in refreshed[1],
                                inEvidence=version in known))
            if status in ("NOT_FOUND", "DENIED", "METHOD_NOT_ALLOWED", "REQUEST_FAILED",
                          "VERSION_MISMATCH", "RETRY_EXHAUSTED"):
                failed = True
        emit("SCAN", transferHash=name, origin=kind, observations=details, error=error_code,
             walk=("INCOMPLETE" if error_code or failed or report["ownership"] == "UNRESOLVED" else
                   "PREVIEW" if preview else "CONTINUING" if work["following"] or
                   len(observations) < len(work["pending"]) else "END"),
             protectionReason=("LIVE_EXACT_OUTPUT_REFERENCE" if report["liveExact"] else
                               "LIVE_TRANSFER_REFERENCE" if report["liveTransfer"] else None),
             classification="PROTECTED" if report["liveExact"] or report["liveTransfer"] else "BLOCKED",
             **report)
        if error_code and work["marker"] and not work["pending"]:
            # 후속 페이지 오류가 첫 페이지 관측까지 막지 않도록 번갈아 시도한다.
            work["preview"] = not work["preview"]
        if error_code or report["ownership"] == "UNRESOLVED":
            return False
        if not preview and not failed and observations:
            work["errors"] = 0
        advance(work, len(observations))
        if failed or work["pending"] or not work["marker"] or report["ownership"] == "MOVED":
            break
        state.save(name, work)
    return not failed


def scan(args, database, client, state, budget, target):
    count = failures = 0
    for kind, transfer in candidates(database, state, max(100, args.targets * 4)):
        if time.monotonic() >= budget.end:
            break
        name = digest(transfer)
        work = state.read(name) or dict(marker=None, following=None, pending=[], preview=False,
                                        keyHash=None, due=0, errors=0)
        if time.time() >= work["due"]:
            budget.start(args)
            try:
                ok = inspect_target(database, client, args, budget, state, kind, transfer, target, work)
            except (sqlite3.Error, BrokenPipeError):
                raise
            except Exception:
                emit("LOOKUP_FAILED", transferHash=name, origin=kind)
                ok = False
            count += 1
            failures += int(not ok)
            if not ok:
                work["errors"] = min(7, work["errors"] + 1)
            if ok and not work["marker"] and not work["pending"]:
                work["errors"] = 0
            delay = args.interval if not work["errors"] else min(3600, 60 * 2 ** (work["errors"] - 1))
            work["due"] = time.time() + delay
            state.save(name, work)
        if (count >= args.targets or time.monotonic() >= budget.end
                or not budget.remaining["HeadObject"] or not budget.remaining["ListObjectVersions"]):
            break
    state.save()
    emit("SUMMARY", targets=count, failures=failures, lists=args.lists-budget.remaining["ListObjectVersions"],
         heads=args.heads-budget.remaining["HeadObject"])
    return int(bool(failures))


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise ValueError("실행 인자가 잘못되었습니다.")


def arguments(argv):
    parser = Parser(description=__doc__, allow_abbrev=False)
    for field in ("endpoint", "region", "bucket", "environment", "state"):
        parser.add_argument("--" + field, required=True)
    for field, default in (("seconds", 60), ("targets", 20), ("lists", 20), ("heads", 100),
                           ("page-size", 25), ("target-lists", 1), ("target-heads", 5),
                           ("interval", 900), ("max-mib", 64)):
        parser.add_argument("--" + field, type=int, default=default)
    args = parser.parse_args(argv)
    if (any(not value or isinstance(value, int) and value < 1 for value in vars(args).values())
            or args.page_size > 1000):
        raise ValueError("실행 한도가 잘못되었습니다.")
    return args


def main(argv=None):
    logging.disable(logging.CRITICAL)
    try:
        args = arguments(argv)
        target = fingerprint(args.endpoint, args.region, args.bucket)
        namespace = digest(encode([1, args.environment, target]))
        budget = Budget(args)
        with progress(Path(args.state), namespace, args.max_mib * 1024**2) as state:
            import psycopg
            from psycopg.rows import dict_row

            if not all(os.getenv(k) for k in ("HELD_DSN", "HELD_ACCESS_KEY", "HELD_SECRET_KEY")):
                raise ValueError("전용 읽기 설정이 필요합니다.")
            with psycopg.connect(os.environ["HELD_DSN"], autocommit=True, row_factory=dict_row,
                                 connect_timeout=2, options="-c default_transaction_read_only=on -c statement_timeout=5000") as db:
                state.bind_database(db.info)
                with closing(s3_client(args, budget)) as client:
                    return scan(args, Database(db), client, state, budget, target)
    except sqlite3.Error as error:
        emit("STATE_ERROR", code=getattr(error, "sqlite_errorname", "SQLITE_ERROR"))
    except Exception:
        emit("INITIALIZATION_OR_SCAN_FAILED")
    return 2


if __name__ == "__main__":
    sys.exit(main())
