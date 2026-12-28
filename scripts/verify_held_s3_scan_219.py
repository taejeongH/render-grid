"""#219 전용 격리 검증. 운영 설정을 받지 않으며 직접 만든 자원만 사용한다."""
from contextlib import closing, contextmanager, redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from base64 import b64encode
from hashlib import sha256
import io
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
from unittest.mock import patch

import scan_held_s3_versions as scan
from test_scan_held_s3_versions import BUCKET, REGION, FakeDatabase, owner, SHA, SIZE

PG = "sha256:3a4264520e121176619f54ff867d12774bc81e95e7b84db58d63bccdb6144b81"
WEED = "sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352"
UID = owner()["transfer_id"]
KEY = owner()["source_snapshot"]["object_key"]
VERSION = "hidden-version"
SECRET = "hidden-error"


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def credentials():
    return secrets.token_hex(10), secrets.token_hex(24)


def run_scan(endpoint, directory, reader, database=None, size=2, attempts=1):
    check(re.fullmatch(r"http://127\.0\.0\.1:[0-9]+", endpoint), "루프백 주소만 허용합니다.")
    target = scan.fingerprint(endpoint, REGION, BUCKET)
    if database is None:
        database = FakeDatabase()
        database.rows[0]["source_snapshot"]["storage_target_fingerprint"] = target
    path = Path(directory) / "progress.sqlite"
    args = scan.arguments(["--endpoint", endpoint, "--region", REGION, "--bucket", BUCKET,
                           "--state", str(path), "--environment", "probe", "--page-size", str(size),
                           "--target-lists", str(attempts), "--target-heads", str(attempts),
                           "--lists", str(attempts), "--heads", str(attempts), "--interval", "1"])
    log = io.StringIO()
    with scan.progress(path, target, SIZE) as state:
        budget = scan.Budget(args)
        with patch.dict(os.environ, {"HELD_ACCESS_KEY": reader[0], "HELD_SECRET_KEY": reader[1]}):
            with closing(scan.s3_client(args, budget)) as client, redirect_stdout(log):
                result = scan.scan(args, database, client, state, budget, target)
    for private in (*reader, VERSION, SECRET, KEY, BUCKET, endpoint):
        check(private not in log.getvalue(), "민감값 출력")
    records = [json.loads(line) for line in log.getvalue().splitlines()]
    check(all(r["state"] == "HELD" and not r["canDelete"] for r in records), "보류 위반")
    return result, records[:-1], records[-1]


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        return

    def do_GET(self):
        self.server.count["lists"] += 1
        self.reply("lists")

    def do_HEAD(self):
        self.server.count["heads"] += 1
        self.reply("heads")

    def reply(self, operation):
        server = self.server
        if operation == "heads" and server.callback:
            try:
                server.callback()
            except Exception as error:
                server.error = error
        status = server.action if operation == server.operation and server.count[operation] == 1 else 200
        if status == "disconnect":
            self.connection.shutdown(socket.SHUT_RDWR)
            return
        if status == "delay":
            time.sleep(5.5)
            return
        version = "other" if status == "mismatch" else VERSION
        if status == "mismatch":
            status = 200
        body = (f"<ListVersionsResult><IsTruncated>false</IsTruncated><Version><Key>{KEY}</Key>"
                f"<VersionId>{VERSION}</VersionId></Version></ListVersionsResult>").encode()
        if status != 200:
            body = f"<Error><Code>Failure</Code><Message>{SECRET}</Message></Error>".encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("x-amz-version-id", version)
        self.send_header("x-amz-request-id", SECRET)
        self.end_headers()
        if operation == "lists":
            self.wfile.write(body)


@contextmanager
def http_server():
    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        server.callback = server.error = None
        server.operation = None
        server.count = dict(lists=0, heads=0)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            yield server, "http://127.0.0.1:" + str(server.server_port)
        finally:
            server.shutdown()
            thread.join()


def http_cases():
    with http_server() as (server, endpoint):
        for operation in ("lists", "heads"):
            cases = [(503, 1), (503, 2), (403, 2), (404, 2), ("delay", 1), ("disconnect", 1)]
            if operation == "heads":
                cases.append(("mismatch", 1))
            for action, attempts in cases:
                server.operation, server.action = operation, action
                server.count = dict(lists=0, heads=0)
                with tempfile.TemporaryDirectory() as directory:
                    result, rows, summary = run_scan(endpoint, directory, credentials(), attempts=attempts)
                print(operation, action, attempts, server.count, result, flush=True)
                success = action == 503 and attempts == 2
                check(result == int(not success), "종료 결과 불일치")
                check(server.count[operation] == (2 if success else 1), "서버 수신 횟수 불일치")
                check(all(summary[k] == n for k, n in server.count.items()), "SDK 전송 계수 불일치")
                code = rows[0]["error"] if operation == "lists" else rows[0]["observations"][0]["observation"]
                if action in (403, 404, "mismatch"):
                    check(code == {403: "DENIED", 404: "NOT_FOUND", "mismatch": "VERSION_MISMATCH"}[action],
                          "오류 분류 불일치")
                if success:
                    check(server.count["heads"] >= 1, "재시도 후 HEAD 누락")


def docker(*args, data=None):
    return subprocess.run(["docker", *args], input=data, capture_output=True, check=True,
                          timeout=40).stdout.decode().strip()


@contextmanager
def instance(image, port, options, command=()):
    check(not os.getenv("DOCKER_HOST") and docker("context", "inspect", "--format",
          "{{.Endpoints.docker.Host}}").startswith(("npipe:////./pipe/", "unix:///")), "로컬 Docker 필요")
    run = "rendergrid-issue219-" + secrets.token_hex(6)
    cid = None

    def owned_info():
        info, = json.loads(docker("container", "inspect", cid))
        check(info["Id"] == cid and info["Image"] == image and info["Name"] == "/"+run
              and info["Config"]["Labels"]["io.rendergrid.run"] == run, "전용 자원 소유권 불명")
        return info

    def suitable():
        info = owned_info()
        check(all(m["Type"] == "tmpfs" for m in info["Mounts"]), "부적합한 마운트")
        return info

    def recover():
        nonlocal cid
        if cid is None:
            # 생성 응답 유실 시 두 조건이 모두 일치하는 ID만 조사한다.
            cid = docker("ps", "-aq", "--no-trunc", "--filter", "name=^/"+run+"$",
                         "--filter", "label=io.rendergrid.run="+run)
        check(re.fullmatch("[a-f0-9]{64}", cid), "전용 ID 미확인")
        if owned_info()["State"]["Running"]:
            docker("stop", "-t", "5", cid)
            check(not owned_info()["State"]["Running"], "전용 컨테이너 중지 실패")
        check(docker("rm", cid) == cid and not docker("ps", "-aq", "--filter", "id="+cid), "회수 실패")
        print(run, cid[:12], "회수 확인", flush=True)

    original = None
    print(run, "생성 시도", flush=True)
    try:
        response = docker("create", "--pull=never", "--name", run, "--label", "io.rendergrid.run="+run,
                          "--log-driver=none", "--memory=768m", "--cpus=1", "--pids-limit=128",
                          "-p", f"127.0.0.1::{port}", *options, image, *command)
        check(re.fullmatch("[a-f0-9]{64}", response), "컨테이너 ID 오류")
        cid = response
        suitable()
        docker("start", cid)
        binding, = suitable()["NetworkSettings"]["Ports"][f"{port}/tcp"]
        check(binding["HostIp"] == "127.0.0.1", "바인딩 오류")
        yield cid, int(binding["HostPort"])
    except BaseException as error:
        original = error
        raise
    finally:
        try:
            recover()
        except BaseException as cleanup:
            print(run, cid or "ID 불명", "회수 미확인, 추가 조작 없이 보존", flush=True)
            if original is not None:
                raise BaseExceptionGroup("검증과 회수 모두 실패", [original, cleanup]) from None
            raise


@contextmanager
def postgres_fixture():
    import psycopg

    admin_key, reader_key = credentials()
    options = ["--tmpfs", "/var/lib/postgresql:rw,size=320m", "-e", "POSTGRES_PASSWORD"]
    with patch.dict(os.environ, {"POSTGRES_PASSWORD": admin_key}), instance(PG, 5432, options) as (_, port):
        config = dict(host="127.0.0.1", port=port, dbname="postgres", autocommit=True,
                      connect_timeout=2, passfile=os.devnull, sslmode="disable")
        for attempt in range(40):
            try:
                admin = psycopg.connect(**config, user="postgres", password=admin_key)
                break
            except psycopg.OperationalError:
                if attempt == 39:
                    raise
                time.sleep(.5)
        with admin:
            migrations = Path(__file__).resolve().parents[1] / "server/src/main/resources/db/migration"
            for version in range(1, 22):
                migration, = migrations.glob(f"V{version}__*.sql")
                admin.execute(migration.read_text(encoding="utf-8-sig"))
            print("PostgreSQL", admin.info.server_version, "V1~V21", flush=True)
            admin.execute(psycopg.sql.SQL("CREATE ROLE scan_reader LOGIN PASSWORD {}").format(
                psycopg.sql.Literal(reader_key)))
            admin.execute("""
                GRANT SELECT ON result_transfer, held_result_transfer, render_output TO scan_reader;
                INSERT INTO project(id,name,archive_path,created_at) VALUES(1,'probe','probe.zip',now());
                INSERT INTO job(id,project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at)
                VALUES(1,1,'a.blend','s',1,1,'RUNNING',now());
                INSERT INTO worker(id,name,status,created_at) VALUES(1,'reader','IDLE',now());
                INSERT INTO task(id,job_id,frame_number,status,execution_round,retry_count,created_at,updated_at)
                VALUES(1,1,1,'RUNNING',1,0,now(),now());
                INSERT INTO task_attempt(id,task_id,worker_id,execution_round,attempt_number,status,
                                         lease_expires_at,assigned_at,started_at)
                VALUES(3,1,1,1,1,'RUNNING',now()+interval '1 hour',now(),now());
            """)
            yield admin, config, reader_key


def seed_transfer(admin, endpoint, uid=UID):
    target = scan.fingerprint(endpoint, REGION, BUCKET)
    admin.execute("""
        INSERT INTO result_transfer(id,task_id,attempt_id,execution_round,input_fingerprint,purpose,
            bucket,object_key,expected_size,file_format,worker_whole_sha256,state,created_at,updated_at,
            storage_target_fingerprint,upload_authorized_until)
        VALUES(%s,1,3,1,repeat('a',64),'NORMAL',%s,%s,1,'PNG',repeat('b',64),'HELD',now(),now(),%s,now())
    """, (uid, BUCKET, KEY, target))


def seed_output(admin, version, uid=UID):
    admin.execute("""
        INSERT INTO render_output(task_id,attempt_id,file_format,file_size,created_at,storage_backend,
            storage_bucket,storage_object_key,storage_version_id,result_transfer_id,sha256,
            verification_proof,storage_checksum_type,storage_checksum_value)
        VALUES(1,3,'PNG',1,now(),'S3',%s,%s,%s,%s,repeat('a',64),'STORAGE_CHECKSUM','FULL_OBJECT',%s)
    """, (BUCKET, KEY, version, uid, SHA))


def receipt_cases(admin, db, version, original):
    def update(raw):
        admin.execute("UPDATE result_transfer SET multipart_receipt=%s", (raw,))
        rows, live, *_ = db.refresh(UID, BUCKET, KEY, {version})
        check(live == {version}, "독립 exact 보호 누락")
        return rows[0]["source_snapshot"]

    head = dict(ContentLength=1, ChecksumType="COMPOSITE", ChecksumSHA256=SHA+"-2")
    for length in (65535, 65536, 65537, 300000):
        for size in (2, False, 0, "2", 1.5, None, 5 * 1024**3 + 1):
            raw = json.dumps(dict(operation="COMPLETE", versionId=version, checksumType="COMPOSITE",
                                  checksum=SHA+"-2", listParts=[dict(size=1), dict(size=size)]))
            source = update(raw.ljust(length))
            if length > 65536:
                check(len(scan.encode(source).encode()) < 4096, "축약 전송 상한 초과")
            if size == 2:
                source["expected_size"] = 3
                check(not scan.compare_head(dict(head, ContentLength=3), version, source), "정확한 합계 누락")
                source["expected_size"] = 1
            expected = "SIZE_CONFLICT" if size == 2 else "SIZE_EVIDENCE_MISSING"
            check(scan.compare_head(head, version, source) == [expected], "파트 합계 불일치")
            check("SIZE_CONFLICT" not in scan.compare_head(head, "other", source), "다른 버전 혼입")
    for bad in ('{"nested":{"a":1,"a":2}}', '{"broken":', r'{"a":"\u0000"}', '{"a":1e999999}'):
        for length in (1024, 300000):
            raw = json.dumps(dict(operation="COMPLETE", versionId=version))[:-1]+","+bad[1:]
            source = update(raw.ljust(length))
            check(not scan.evidence_versions(source), "손상 근거 채택")
    update(original)
    print("파트 합계 28건, 손상 8건, 독립 exact 보호 통과", flush=True)


def handoff(admin, rollback):
    def snapshot():
        return admin.execute("SELECT source_snapshot FROM held_result_transfer WHERE transfer_id=%s",
                             (UID,)).fetchone()

    def live():
        return admin.execute("""SELECT to_jsonb(t), to_jsonb(o) FROM result_transfer t
                                JOIN render_output o ON o.result_transfer_id=t.id WHERE t.id=%s""",
                             (UID,)).fetchone()

    before = live()
    transfer, output = before
    expected = (dict(transfer, confirmed_output=output),)
    with admin.transaction(force_rollback=rollback):
        # JobDeletionRepository.retainResultTransfers와 같이 출력 삭제 전에 전체 행을 인계한다.
        admin.execute("""
            WITH moved AS (
                DELETE FROM result_transfer transfer USING task
                WHERE transfer.task_id=task.id AND task.job_id=1 RETURNING transfer.*
            )
            INSERT INTO held_result_transfer(transfer_id,job_id,project_id,source_snapshot,state,reason,held_at)
            SELECT moved.id,1,1,CASE WHEN EXISTS (
                SELECT 1 FROM render_output output WHERE output.result_transfer_id=moved.id)
                THEN to_jsonb(moved) || jsonb_build_object('confirmed_output', (
                    SELECT to_jsonb(output) FROM render_output output WHERE output.result_transfer_id=moved.id))
                ELSE to_jsonb(moved) END,'HELD','DOMAIN_DELETION',now() FROM moved
        """)
        check(snapshot() == expected, "출력 전체 행 인계 불일치")
        admin.execute("DELETE FROM render_output WHERE task_id IN (SELECT id FROM task WHERE job_id=1)")
    check(snapshot() == (None if rollback else expected), "인계 후 스냅샷 불일치")
    check(live() == (before if rollback else None), "인계 후 원본 또는 출력 불일치")


def check_handoff(row, rollback):
    check(row["ownership"] == ("ORIGINAL" if rollback else "MOVED")
          and row["liveExact"] == rollback and row["liveTransfer"] == rollback
          and row["classification"] == ("PROTECTED" if rollback else "BLOCKED")
          and row["protectionReason"] == ("LIVE_EXACT_OUTPUT_REFERENCE" if rollback else None),
          "인계 후 보호 판정 오류")


def handoff_receipt_cases(admin, db, endpoint, large):
    bad = '{"operation":"COMPLETE","versionId":"bad",'
    cases = [(bad, None), (bad+'"nested":{"a":1,"a":2}}', None),
             (bad+r'"x":"\u0000"}', "INVALID_MULTIPART_RECEIPT"), (large, "PROJECTION_LIMIT")]
    for live in (False, True):
        if live:
            # 별도 전송이 같은 위치를 참조하는 상황을 만들고 탐색 대상은 인계 행으로 한정한다.
            other = owner(2)["transfer_id"]
            seed_transfer(admin, endpoint, other)
            admin.execute("UPDATE result_transfer SET state='ISSUED' WHERE id=%s", (other,))
            seed_output(admin, VERSION, other)
        for raw, skipped in cases:
            admin.execute("""UPDATE held_result_transfer SET source_snapshot =
                jsonb_set(source_snapshot,'{multipart_receipt}',to_jsonb(%s::text)) WHERE transfer_id=%s""",
                (raw, UID))
            source = db.owners(UID)[0]["source_snapshot"]
            check("bad" not in scan.evidence_versions(source), "손상된 버전 채택")
            with tempfile.TemporaryDirectory() as directory:
                result, rows, _ = run_scan(endpoint, directory, credentials(), db)
            row, = rows
            check(not result and row["liveExact"] == live and row["ownership"] == "HANDOFF"
                  and row["classification"] == ("PROTECTED" if live else "BLOCKED")
                  and row["protectionReason"] == ("LIVE_EXACT_OUTPUT_REFERENCE" if live else None)
                  and row.get("diagnosticSkipped") == skipped, "인계 분류 오류")
            if skipped is None:
                reasons = row["existingEvidence"]["reasons"]
                check(("LIVE_EXACT_OUTPUT_REFERENCE" if live else
                       "STORED_MULTIPART_RECEIPT_MISSING_OR_INVALID") in reasons, "기존 진단 불일치")
        print("인계 영수증 4건 통과, liveExact", live, flush=True)


def postgres_cases():
    import psycopg
    from psycopg.rows import dict_row

    with postgres_fixture() as (admin, config, reader_key), http_server() as (server, endpoint):
        seed_transfer(admin, endpoint)
        with psycopg.connect(**config, user="scan_reader", password=reader_key, row_factory=dict_row,
                              options="-c default_transaction_read_only=on -c statement_timeout=5000") as reader:
            db = scan.Database(reader)
            check(reader.execute("SHOW transaction_read_only").fetchone()["transaction_read_only"] == "on",
                  "읽기 전용 설정 실패")
            check(db.ids("original", "", 2) == [UID] and db.ids("original", UID, 1) == [], "UUID 조회")
            check(not db.refresh(UID, BUCKET, KEY, set())[1], "빈 배열 조회")
            seed_output(admin, VERSION)
            check(db.refresh(UID, BUCKET, KEY, {VERSION})[1] == {VERSION}, "정확 참조")
            check(not db.refresh(UID, BUCKET, KEY, {"other"})[1], "다른 버전 충돌")
            receipt = json.dumps(dict(operation="COMPLETE", versionId=VERSION, uploadId="probe",
                                      checksum=SHA+"-1", checksumType="COMPOSITE", padding="x"*400000))
            admin.execute("""
                UPDATE result_transfer SET upload_mode='MULTIPART', multipart_upload_id='probe',
                    multipart_operation='COMPLETING', multipart_plan='{}', multipart_completion_manifest='{}',
                    multipart_receipt=%s
            """, (receipt,))
            check(len(scan.encode(db.owners(UID))) < 4096, "대형 원본 수신")
            check(db.refresh(UID, BUCKET, KEY, set())[1] == {VERSION}, "대형 근거 보호 누락")
            receipt_cases(admin, db, VERSION, receipt)
            admin.execute("""UPDATE result_transfer SET version_id=%s, storage_checksum_algorithm='SHA256',
                             storage_checksum_type='COMPOSITE', storage_checksum_value=%s,
                             verification_proof='STORAGE_CHECKSUM'""", (VERSION, SHA+"-1"))
            admin.execute("""UPDATE render_output SET verification_proof='TRUSTED_WORKER_MULTIPART',
                             storage_checksum_type='COMPOSITE', storage_checksum_value=%s""", (SHA+"-1",))
            pid = reader.info.backend_pid
            for rollback in (True, False):
                def move():
                    idle, = admin.execute("SELECT state='idle' AND xact_start IS NULL FROM pg_stat_activity "
                                          "WHERE pid=%s", (pid,)).fetchone()
                    check(idle, "HEAD 중 열린 트랜잭션")
                    handoff(admin, rollback)

                server.callback = move
                with tempfile.TemporaryDirectory() as directory:
                    result, rows, _ = run_scan(endpoint, directory, credentials(), db)
                if server.error:
                    raise server.error
                check(result == 0 and len(rows) == 1, "인계 조회 실패")
                row = rows[0]
                check_handoff(row, rollback)
                if not rollback:
                    check(row["diagnosticSkipped"] == "PROJECTION_LIMIT"
                          and len(scan.encode(db.owners(UID))) < 4096, "대형 인계 오류")
                print(row["ownership"], row["liveExact"], "HEAD 중 열린 TX 0", flush=True)
            check(db.ids("handoff", "", 1) == [UID], "인계 UUID 조회")
            server.callback = None
            handoff_receipt_cases(admin, db, endpoint, receipt)
            for field in ("multipart_receipt", "late_multipart_receipt"):
                receipt = dict(operation="COMPLETE", versionId="two-parts", checksumType="COMPOSITE",
                               checksum=SHA+"-2", listParts=[dict(size=1), dict(size=2)], padding="x"*300000)
                value = json.dumps(receipt) if field == "multipart_receipt" else receipt
                admin.execute("""UPDATE held_result_transfer SET source_snapshot =
                    (source_snapshot - 'multipart_receipt' - 'late_multipart_receipt') || %s::jsonb""",
                    (json.dumps({field: value}),))
                rows = db.owners(UID)
                source = rows[0]["source_snapshot"]
                check(rows[0]["oversize"] and len(scan.encode(rows).encode()) < 4096, "인계 축약 실패")
                check(source["complete_versions"][0]["size"] == 3, "인계 합계 누락")
                head = dict(ContentLength=1, ChecksumType="COMPOSITE", ChecksumSHA256=SHA+"-2")
                check(scan.compare_head(head, "two-parts", source) == ["SIZE_CONFLICT"], "인계 충돌 누락")
            print("대형 인계 원본과 지연 receipt 합계 3, 충돌 확인", flush=True)


@contextmanager
def weed_fixture():
    import boto3
    import botocore
    from botocore.config import Config

    writer, reader = credentials(), credentials()
    identities = [dict(name=name, actions=actions, credentials=[dict(accessKey=key, secretKey=secret)])
                  for name, actions, (key, secret) in (
                      ("fixture", ["Admin", "Read", "List", "Write"], writer),
                      ("scanner", ["Read", "List"], reader))]
    options = ["--tmpfs", "/data:rw,size=256m,mode=1777", "--tmpfs", "/tmp:rw,size=16m",
               "--entrypoint", "/bin/sh"]
    command = ["-c", "until test -s /tmp/s3.json; do sleep 0.1; done; "
               "exec /usr/bin/weed mini -dir=/data -ip=127.0.0.1 -ip.bind=0.0.0.0 "
               "-s3.config=/tmp/s3.json -volume.max=1 -master.volumeSizeLimitMB=64"]
    with instance(WEED, 8333, options, command) as (cid, port):
        docker("exec", "-i", cid, "sh", "-c", "umask 077; cat >/tmp/config && mv /tmp/config /tmp/s3.json",
               data=json.dumps(dict(identities=identities)).encode())
        version = docker("exec", cid, "/usr/bin/weed", "version").splitlines()[0]
        check("4.55 a98c9e271" in version, "SeaweedFS 버전 오류")
        print(version, flush=True)
        endpoint = f"http://127.0.0.1:{port}"
        config = Config(connect_timeout=2, read_timeout=5, retries={"total_max_attempts": 1},
                        request_checksum_calculation="when_required", s3={"addressing_style": "path"})
        with closing(boto3.client("s3", endpoint_url=endpoint, region_name=REGION, config=config,
                                  aws_access_key_id=writer[0], aws_secret_access_key=writer[1])) as client:
            for attempt in range(40):
                try:
                    client.list_buckets()
                    break
                except (botocore.exceptions.BotoCoreError, botocore.exceptions.ClientError):
                    if attempt == 39:
                        raise
                    time.sleep(.5)
            client.create_bucket(Bucket=BUCKET)
            client.put_bucket_versioning(Bucket=BUCKET, VersioningConfiguration={"Status": "Enabled"})
            check(client.get_bucket_versioning(Bucket=BUCKET)["Status"] == "Enabled", "버전 기능 미확인")
            yield client, endpoint, reader


def weed_cases():
    with weed_fixture() as (client, endpoint, reader):
        obj = dict(Bucket=BUCKET, Key=KEY)
        expected = set()

        def remember(response):
            value = response["VersionId"]
            check(value and value != "null" and value not in expected, "버전 중복 또는 누락")
            expected.add(value)
            return value

        remember(client.put_object(**obj, Body=b"first"))
        client.put_object(Bucket=BUCKET, Key=KEY+"-other", Body=b"neighbor")
        upload = client.create_multipart_upload(**obj)["UploadId"]
        part = client.upload_part(**obj, UploadId=upload, PartNumber=1, Body=b"multipart")
        remember(client.complete_multipart_upload(**obj, UploadId=upload, MultipartUpload={
            "Parts": [dict(ETag=part["ETag"], PartNumber=1)]}))
        # 버전 활성화를 확인한 뒤 버전 ID 없이 삭제 마커만 추가한다.
        marker = client.delete_object(**obj)
        check(marker.get("DeleteMarker") is True, "삭제 마커 생성 실패")
        deleted = remember(marker)
        remember(client.put_object(**obj, Body=b"after"))
        for size in (1, 2):
            with tempfile.TemporaryDirectory() as directory:
                verify_pages(endpoint, directory, reader, size, expected, deleted,
                             lambda: remember(client.put_object(**obj, Body=b"late")))


def verify_pages(endpoint, directory, reader, size, expected, deleted, insert):
    heads, markers, seen = set(), [], set()
    create = scan.s3_client

    def instrument(args, budget):
        client = create(args, budget)
        original_list, original_head = client.list_object_versions, client.head_object

        def listing(**params):
            if "KeyMarker" in params:
                check(params["KeyMarker"] == KEY and params["VersionIdMarker"] in expected, "잘못된 marker")
                markers.append(params["VersionIdMarker"])
            check(params["MaxKeys"] == size, "페이지 크기 오류")
            return original_list(**params)

        def head(**params):
            check(params["Key"] == KEY and params["VersionId"] != deleted, "잘못된 HEAD")
            heads.add(params["VersionId"])
            return original_head(**params)

        client.list_object_versions, client.head_object = listing, head
        return client

    with patch.object(scan, "s3_client", instrument):
        for step in range(24):
            if step:
                time.sleep(1.05)
            result, rows, _ = run_scan(endpoint, directory, reader, size=size)
            check(not result and rows, "버전 조회 실패")
            for record in rows:
                seen.update(v["locatorFingerprint"] for v in record["observations"])
            row = rows[-1]
            if step == 0:
                insert()
            elif row["walk"] == "END" and len(seen) == len(expected):
                break
        else:
            raise AssertionError("전체 순회 미완료")
    check(markers and heads == expected - {deleted}, "HEAD 버전 집합 불일치")
    check(seen == {scan.digest(scan.encode([BUCKET, KEY, v])) for v in expected}, "버전 집합 불일치")
    print("MaxKeys", size, "실행", step+1, "두 marker 사용", len(markers), "기대/관측", len(expected), len(seen),
          "고유 HEAD", len(heads), flush=True)


def checksum(data):
    return b64encode(sha256(data).digest()).decode()


def joint_cases():
    import psycopg

    with postgres_fixture() as (admin, config, password), weed_fixture() as (writer, endpoint, keys):
        seed_transfer(admin, endpoint)
        dsn = psycopg.conninfo.make_conninfo(**{k: v for k, v in config.items() if k != "autocommit"},
                                           user="scan_reader", password=password)
        env = dict(os.environ, HELD_DSN=dsn, HELD_ACCESS_KEY=keys[0], HELD_SECRET_KEY=keys[1])
        env.pop("POSTGRES_PASSWORD", None)
        obj = dict(Bucket=BUCKET, Key=KEY)

        def cli(directory, size=10, callback=None):
            args = ["--endpoint", endpoint, "--region", REGION, "--bucket", BUCKET, "--state",
                    str(Path(directory) / "state.sqlite"), "--environment", "joint", "--page-size",
                    str(size), "--interval", "1"]
            if callback is None:
                proc = subprocess.run([sys.executable, "-B", scan.__file__, *args], env=env,
                                      capture_output=True, timeout=40)
                log = proc.stdout.decode()
                check(proc.returncode == 0, "합동 CLI 실행 실패")
            else:
                # 실제 SDK 응답을 받은 직후 호출자에게 반환하기 전에 인계를 실행한다.
                create = scan.s3_client

                def instrument(args, budget):
                    client = create(args, budget)
                    client.meta.events.register("after-call.s3.HeadObject", callback)
                    return client

                output = io.StringIO()
                with patch.dict(os.environ, env, clear=True), patch.object(scan, "s3_client", instrument), redirect_stdout(output):
                    result = scan.main(args)
                log = output.getvalue()
                check(result == 0, "인계 중 CLI 실패")
            check(not any(secret in log for secret in (*keys, password, KEY, endpoint)), "민감값 출력")
            records = [json.loads(line) for line in log.splitlines()]
            check(len(records) >= 2 and all(r["state"] == "HELD" and r["canDelete"] is False
                                           for r in records), "보류 위반")
            return records[:-1]

        def observe(version):
            with tempfile.TemporaryDirectory() as directory:
                row, = cli(directory)
            fingerprint = scan.digest(scan.encode([BUCKET, KEY, version]))
            detail, = [v for v in row["observations"] if v["locatorFingerprint"] == fingerprint]
            check(detail["liveExact"] and row["classification"] == "PROTECTED"
                  and row["protectionReason"] == "LIVE_EXACT_OUTPUT_REFERENCE", "exact 보호 실패")
            print(detail["observation"], detail["comparison"], "PROTECTED", flush=True)
            return detail["comparison"]

        body = b"p"
        put = writer.put_object(**obj, Body=body, ChecksumSHA256=checksum(body))["VersionId"]
        seed_output(admin, put)
        put_head = writer.head_object(**obj, VersionId=put, ChecksumMode="ENABLED")
        check(put_head["ChecksumSHA256"] == checksum(body) and put_head["ContentLength"] == 1, "PUT HEAD")
        kind = put_head.get("ChecksumType")
        admin.execute("""UPDATE render_output SET verification_proof=%s, storage_checksum_type=%s,
                         storage_checksum_value=%s""",
                      ("STORAGE_CHECKSUM" if kind else "AUTHORIZED_SINGLE_PUT", kind, checksum(body)))
        for conflict in (False, True):
            admin.execute("""UPDATE result_transfer SET version_id=%s, storage_checksum_algorithm='SHA256',
                verification_proof=%s, storage_checksum_type=%s, storage_checksum_value=%s, expected_size=%s""",
                (put, "STORAGE_CHECKSUM" if kind else "AUTHORIZED_SINGLE_PUT", kind,
                 SHA if conflict else checksum(body), 2 if conflict else 1))
            issues = observe(put)
            check(("SIZE_CONFLICT" in issues) == conflict and ("SHA_CONFLICT" in issues) == conflict,
                  "PUT 대조 오류")
        data = b"multipart"
        upload = writer.create_multipart_upload(**obj, ChecksumAlgorithm="SHA256",
                                                ChecksumType="COMPOSITE")["UploadId"]
        part = writer.upload_part(**obj, UploadId=upload, PartNumber=1, Body=data, ChecksumSHA256=checksum(data))
        parts = [dict(PartNumber=1, ETag=part["ETag"], ChecksumSHA256=checksum(data))]
        multi = writer.complete_multipart_upload(**obj, UploadId=upload, MultipartUpload={"Parts": parts},
                                                 ChecksumType="COMPOSITE")["VersionId"]
        composite = checksum(sha256(data).digest())+"-1"
        head = writer.head_object(**obj, VersionId=multi, ChecksumMode="ENABLED")
        check(head["ContentLength"] == len(data) and head.get("ChecksumSHA256") == composite
              and head.get("ChecksumType") == "COMPOSITE", "Multipart HEAD")
        admin.execute("UPDATE render_output SET storage_version_id=%s, storage_checksum_type='COMPOSITE', "
                      "verification_proof='TRUSTED_WORKER_MULTIPART', storage_checksum_value=%s, file_size=%s", (multi, composite, len(data)))
        for conflict in (False, True):
            receipt = json.dumps(dict(operation="COMPLETE", versionId=multi, uploadId=upload,
                                      checksumType="COMPOSITE", checksum=SHA+"-1" if conflict else composite,
                                      listParts=[dict(size=len(data)+int(conflict))])).ljust(300000)
            admin.execute("""UPDATE result_transfer SET version_id=NULL, storage_checksum_algorithm=NULL,
                verification_proof=NULL, storage_checksum_type=NULL, storage_checksum_value=NULL,
                expected_size=%s, upload_mode='MULTIPART', multipart_upload_id=%s, multipart_plan='{}',
                multipart_operation='COMPLETING', multipart_completion_manifest='{}', multipart_receipt=%s""",
                (len(data), upload, receipt))
            check(observe(multi) == (["SIZE_CONFLICT", "SHA_CONFLICT"] if conflict else []), "Multipart 대조 오류")
        for bad in ('{"nested":{"a":1,"a":2}}', '{"broken":', r'{"a":"\u0000"}'):
            raw = json.dumps(dict(operation="COMPLETE", versionId=multi))[:-1]+","+bad[1:]
            admin.execute("UPDATE result_transfer SET multipart_receipt=%s", (raw.ljust(300000),))
            check("NO_SAME_VERSION_EVIDENCE" in observe(multi), "손상 근거 채택")
        admin.execute("UPDATE result_transfer SET multipart_receipt=%s", (receipt,))
        with tempfile.TemporaryDirectory() as directory:
            seen = set()
            for step in range(12):
                row, = cli(directory, 1)
                seen.update(v["locatorFingerprint"] for v in row["observations"])
                if step == 0:
                    late = writer.put_object(**obj, Body=b"late")["VersionId"]
                    expected = {scan.digest(scan.encode([BUCKET, KEY, v])) for v in (put, multi, late)}
                if seen == expected and row["walk"] == "END":
                    break
                time.sleep(1.1)
            check(len(seen) == 3 and seen == expected and row["walk"] == "END", "후발 버전 누락")
            print("MaxKeys 1, CLI", step+1, "회, 후발 포함 3/3", flush=True)

        # 정확한 출력과 일치하는 소형 근거로 인계 후 기존 진단까지 검증한다.
        admin.execute("""UPDATE result_transfer SET version_id=%s, storage_checksum_algorithm='SHA256',
                         storage_checksum_type='COMPOSITE', storage_checksum_value=%s,
                         verification_proof='STORAGE_CHECKSUM', multipart_operation='COMPLETED',
                         multipart_receipt=%s""",
                      (multi, composite, json.dumps(dict(operation="COMPLETE", versionId=multi,
                       checksumType="COMPOSITE", checksum=composite, uploadId=upload,
                       listParts=[dict(size=len(data))]))))
        for rollback in (True, False):
            def move(**kwargs):
                active, = admin.execute("""SELECT count(*) FROM pg_stat_activity WHERE usename='scan_reader'
                                         AND state='idle' AND xact_start IS NULL""").fetchone()
                check(active == 1, "HEAD 중 유휴 연결 확인 실패")
                handoff(admin, rollback)

            with tempfile.TemporaryDirectory() as directory:
                row, = cli(directory, 1, move)
            check_handoff(row, rollback)
            if not rollback:
                evidence = row["existingEvidence"]
                check(evidence["classification"] == "NOT_ENOUGH_EVIDENCE"
                      and "DETACHED_CONFIRMED_OUTPUT_REQUIRES_RETENTION_REVIEW" in evidence["reasons"],
                      "인계 출력 보존 진단 누락")
            print(row["ownership"], row["classification"], "열린 TX 0", flush=True)


def main():
    import boto3
    import botocore
    import psycopg

    for key in list(os.environ):
        if key.startswith(("AWS_", "HELD_", "PG", "BOTO")):
            del os.environ[key]
    os.environ.update(AWS_CONFIG_FILE=os.devnull, AWS_SHARED_CREDENTIALS_FILE=os.devnull,
                      AWS_EC2_METADATA_DISABLED="true", BOTO_CONFIG=os.devnull, NO_PROXY="127.0.0.1")
    print(sys.version.split()[0], boto3.__version__, botocore.__version__, psycopg.__version__)
    {"joint": joint_cases, "http": http_cases, "postgres": postgres_cases, "weed": weed_cases}[sys.argv[1]]()


if __name__ == "__main__":
    main()
