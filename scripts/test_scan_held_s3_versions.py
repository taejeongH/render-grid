"""외부 서비스와 자격 증명 없이 대역과 임시 진행 파일로 검증한다."""
import base64
from contextlib import contextmanager, redirect_stdout
from copy import deepcopy
import hashlib
import io
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch
from uuid import UUID

import scan_held_s3_versions as scan

BUCKET = "private-bucket"
ENDPOINT = "https://private.invalid/"
REGION = "test-1"
TARGET = hashlib.sha256(f"{ENDPOINT}\n{REGION}\n{BUCKET}".encode()).hexdigest()
SHA = base64.b64encode(bytes(32)).decode()
SIZE = 1024**2


def owner(number=1, kind="handoff"):
    uid = str(UUID(int=number))
    source = dict(id=uid, task_id=2, attempt_id=3, execution_round=1, bucket=BUCKET,
                  object_key=f"attempt-results/3/transfers/{uid}", storage_target_fingerprint=TARGET,
                  upload_mode="PUT", state="HELD", upload_authorized_until="2000-01-01T00:00:00Z")
    return dict(transfer_id=uid, kind=kind, state="HELD", reason="DOMAIN_DELETION",
                job_id=1, project_id=2, snapshot_schema_version=1, source_snapshot=source, oversize=False)


class FakeDatabase:
    def __init__(self):
        self.rows = [owner()]
        self.live = set()
        self.outputs = []
        self.transfers = []
        self.refreshes = 0

    def ids(self, kind, after, limit):
        return sorted(r["transfer_id"] for r in self.rows
                      if r["kind"] == kind and r["transfer_id"] > after)[:limit]

    def owners(self, uid):
        return deepcopy([r for r in self.rows if r["transfer_id"] == uid])

    def refresh(self, uid, bucket, key, observed):
        self.refreshes += 1
        rows = self.owners(uid)
        for row in rows:
            observed.update(scan.evidence_versions(row["source_snapshot"]))
        return rows, observed & self.live, self.outputs, self.transfers


class Missing(Exception):
    response = {"ResponseMetadata": {"HTTPStatusCode": 404}}


class FakeS3:
    def __init__(self):
        self.versions = ["secret-version"]
        self.lists = []
        self.heads = []
        self.bad = set()
        self.after = lambda: None

    def list_object_versions(self, **params):
        self.budget.charge("ListObjectVersions")
        self.lists.append(params)
        key = params["Prefix"]
        if key in self.bad:
            raise Missing("secret-information")
        start = 0
        if "VersionIdMarker" in params:
            if params["KeyMarker"] != key:
                raise AssertionError("키가 다릅니다.")
            start = self.versions.index(params["VersionIdMarker"]) + 1
        end = start + params["MaxKeys"]
        items = [dict(Key=key, VersionId=v) for v in self.versions[start:end]]
        result = dict(Versions=items, IsTruncated=end < len(self.versions))
        if result["IsTruncated"]:
            result.update(NextKeyMarker=key, NextVersionIdMarker=items[-1]["VersionId"])
        return result

    def head_object(self, **params):
        self.budget.charge("HeadObject")
        self.heads.append(params)
        self.after()
        if params["VersionId"] in self.bad:
            raise Missing("secret-information")
        return dict(VersionId=params["VersionId"], ChecksumType="FULL_OBJECT", ChecksumSHA256=SHA)


class ScanTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "state.sqlite"
        self.db = FakeDatabase()
        self.s3 = FakeS3()
        self.args = scan.arguments(["--endpoint", ENDPOINT, "--region", REGION, "--bucket", BUCKET,
                                    "--environment", "test", "--state", str(self.path)])
        self.clock = 10000

    def run_once(self, elapsed=901):
        self.clock += elapsed
        log = io.StringIO()
        with patch.object(scan.time, "time", return_value=self.clock), redirect_stdout(log):
            with scan.progress(self.path, TARGET, SIZE) as state:
                self.s3.budget = scan.Budget(self.args)
                self.code = scan.scan(self.args, self.db, self.s3, state, self.s3.budget, TARGET)
        for private in (BUCKET, ENDPOINT, "secret", "attempt-results/", owner()["transfer_id"]):
            self.assertNotIn(private, log.getvalue())
        records = [json.loads(line) for line in log.getvalue().splitlines()]
        for record in records:
            self.assertIs(record["canDelete"], False)
            self.assertEqual("HELD", record["state"])
        self.summary = records.pop()
        return records

    def test_target_fingerprint_and_slash(self):
        self.assertEqual(TARGET, scan.fingerprint(ENDPOINT, REGION, BUCKET))
        self.assertNotEqual(TARGET, scan.fingerprint(ENDPOINT[:-1], REGION, BUCKET))
        for suffix in ("a/../b", "./", "/a", "?secret", "#fragment"):
            with self.assertRaises(ValueError):
                scan.fingerprint(ENDPOINT + suffix, REGION, BUCKET)

    def test_bad_identity_no_io(self):
        for field, value in [("bucket", "other"), ("object_key", "prefix"), ("attempt_id", True),
                             ("storage_target_fingerprint", None), ("id", "other")]:
            row = owner()
            row["source_snapshot"][field] = value
            self.db.rows = [row]
            self.assertEqual("TARGET_UNRESOLVED", self.run_once(4000)[0]["event"])
        self.assertFalse(self.s3.lists)

    def test_exact_head_and_evidence_separation(self):
        source = self.db.rows[0]["source_snapshot"]
        source.update(upload_mode="MULTIPART", multipart_operation="COMPLETING")
        with patch.object(scan.diagnostic, "classify", wraps=scan.diagnostic.classify) as classify:
            record = self.run_once()[0]
        self.assertEqual(source, classify.call_args.args[0]["held"]["source_snapshot"])
        self.assertTrue(record["completeOutcomeUnknown"])
        self.assertIn("MULTIPART_COMPLETE_OUTCOME_UNKNOWN", record["existingEvidence"]["reasons"])
        self.assertEqual([dict(Bucket=BUCKET, Key=source["object_key"], VersionId="secret-version",
                               ChecksumMode="ENABLED")], self.s3.heads)

    def test_original_never_fabricates_handoff(self):
        self.db.rows = [owner(kind="original")]
        with patch.object(scan.diagnostic, "classify") as classify:
            self.assertEqual("ORIGINAL", self.run_once()[0]["ownership"])
            classify.assert_not_called()

    def test_move_during_head_and_new_live_output(self):
        self.db.rows = [owner(kind="original")]
        def move():
            self.db.rows = [owner()]
            self.db.live.add("secret-version")
        self.s3.after = move
        record = self.run_once()[0]
        self.assertEqual("MOVED", record["ownership"])
        self.assertEqual("PROTECTED", record["classification"])
        self.assertTrue(record["observations"][0]["liveExact"])
        self.assertNotEqual("PROTECTED", record["existingEvidence"]["classification"])

    def test_live_priority_despite_ambiguous_ownership(self):
        self.s3.after = lambda: self.db.rows.append(owner(kind="original"))
        self.db.live.add("secret-version")
        record = self.run_once()[0]
        self.assertEqual("PROTECTED", record["classification"])
        self.assertEqual("UNRESOLVED", record["ownership"])
        self.assertNotIn("existingEvidence", record)

    def test_reference_and_size_overflow_no_truncation(self):
        self.db.live.add("secret-version")
        with patch.object(scan.diagnostic, "classify") as classify:
            for field in ("outputs", "transfers"):
                setattr(self.db, field, [{}] * 257)
                record = self.run_once()[0]
                self.assertTrue(record["liveExact"])
                self.assertEqual("PROJECTION_LIMIT", record["diagnosticSkipped"])
                setattr(self.db, field, [])
            self.db.rows[0]["source_snapshot"]["extra"] = "한" * 90000
            self.assertTrue(self.run_once()[0]["liveExact"])
            self.db.rows[0]["oversize"] = True
            self.assertTrue(self.run_once()[0]["liveExact"])
            classify.assert_not_called()

    def check_handoff_receipt(self, raw, expected_skip=None, large=False):
        row = owner()
        source = row.pop("source_snapshot")
        full = None if large else dict(source, multipart_receipt=raw, upload_mode="MULTIPART")
        metadata = dict(source, upload_mode="MULTIPART", multipart_receipt=None)
        if large:
            metadata["complete_versions"] = [dict(version="secret-version", type="COMPOSITE",
                                                  sha=SHA+"-1", parts=1, size=1)]
        connection = FakeConnection()
        connection.rows = [dict(row, metadata=metadata, full_source=full, invalid_receipt=not large)]
        with patch.object(connection, "execute", return_value=connection):
            self.db.rows = scan.Database(connection).owners(row["transfer_id"])
        self.assertEqual(large, self.db.rows[0]["oversize"])
        for live in (False, True):
            self.db.live = {"secret-version"} if live else set()
            with patch.object(scan.diagnostic, "classify", wraps=scan.diagnostic.classify) as classify:
                record = self.run_once()[0]
            self.assertEqual("PROTECTED" if live else "BLOCKED", record["classification"])
            self.assertEqual(live, record["liveExact"])
            self.assertEqual(large, record["observations"][0]["inEvidence"])
            self.assertEqual(expected_skip, record.get("diagnosticSkipped"))
            if expected_skip:
                classify.assert_not_called()
            else:
                self.assertEqual(full, classify.call_args.args[0]["held"]["source_snapshot"])
                self.assertIn("STORED_MULTIPART_RECEIPT_MISSING_OR_INVALID", record["existingEvidence"]["reasons"])

    def test_small_broken_handoff(self):
        self.check_handoff_receipt('{"operation":"COMPLETE",')

    def test_nested_duplicate_handoff(self):
        self.check_handoff_receipt('{"operation":"COMPLETE","versionId":"secret-version","x":{"a":1,"a":2}}')

    def test_jsonb_incompatible_handoff(self):
        self.check_handoff_receipt(r'{"operation":"COMPLETE","versionId":"secret-version","x":"\u0000"}',
                                    "INVALID_MULTIPART_RECEIPT")

    def test_large_valid_handoff(self):
        self.check_handoff_receipt(None, "PROJECTION_LIMIT", large=True)

    def test_other_version_does_not_protect_observation(self):
        self.db.rows[0]["source_snapshot"]["multipart_receipt"] = json.dumps(
            dict(operation="COMPLETE", versionId="old"))
        self.db.live.add("old")
        record = self.run_once()[0]
        self.assertTrue(record["liveExact"])
        self.assertFalse(record["observations"][0]["liveExact"])

    def test_null_delete_and_neighbor(self):
        key = owner()["source_snapshot"]["object_key"]
        result = dict(IsTruncated=False, Versions=[dict(Key=key, VersionId=v) for v in (None, "null", " ")]
                      + [dict(Key=key+"suffix", VersionId="other")],
                      DeleteMarkers=[dict(Key=key, VersionId="marker")])
        with patch.object(self.s3, "list_object_versions", return_value=result):
            records = self.run_once()[0]["observations"]
        self.assertEqual(["NO_EXACT_VERSION"]*3 + ["DELETE_MARKER"], [r["observation"] for r in records])
        self.assertFalse(self.s3.heads)

    def test_checksum_types(self):
        for kind, value, status in [(None, None, "CHECKSUM_MISSING"), (None, SHA, "TYPE_UNSPECIFIED"),
                                    ("COMPOSITE", SHA+"-2", "COMPOSITE"), ("FULL_OBJECT", SHA, "FULL_OBJECT"),
                                    ("COMPOSITE", SHA, "CHECKSUM_INVALID_OR_UNKNOWN")]:
            response = dict(VersionId="v", ChecksumSHA256=value, ChecksumType=kind)
            self.assertEqual(status, scan.head_result(response, "v"))
            self.assertEqual("VERSION_MISMATCH", scan.head_result(response, "another"))

    def test_restart_large_page_late_insert_and_full_walk(self):
        original = [str(i) for i in range(111)]
        self.s3.versions = original.copy()
        self.run_once()
        self.assertEqual(5, len(self.s3.heads))
        self.s3.versions.insert(0, "late")
        for _ in range(40):
            self.run_once()
        self.assertEqual("24", self.s3.lists[1]["VersionIdMarker"])
        self.assertNotIn("KeyMarker", self.s3.lists[2])
        self.assertEqual("49", self.s3.lists[3]["VersionIdMarker"])
        self.assertEqual(set(original + ["late"]), {r["VersionId"] for r in self.s3.heads})

    def test_invalid_marker_not_committed(self):
        with patch.object(self.s3, "list_object_versions", return_value=dict(IsTruncated=True)):
            self.assertEqual("REQUEST_FAILED", self.run_once()[0]["error"])
        self.assertEqual(1, self.db.refreshes)
        self.run_once(60)
        self.assertNotIn("KeyMarker", self.s3.lists[0])

    def test_expired_empty_and_404_retry(self):
        self.s3.versions = []
        self.run_once()
        self.assertFalse(self.run_once(899))
        self.s3.versions = ["late"]
        self.s3.bad.add("late")
        self.assertEqual("NOT_FOUND", self.run_once(1)[0]["observations"][0]["observation"])
        for delay in (60, 120, 240, 480, 960, 1920, 3600, 3600):
            self.assertFalse(self.run_once(delay-1))
            self.assertEqual(1, len(self.run_once(1)))
        self.s3.bad.clear()
        self.assertEqual("FULL_OBJECT", self.run_once(3600)[0]["observations"][0]["observation"])

    def test_alternation_error_skew_and_wrap(self):
        self.args.targets = 1
        self.db.rows = [owner(i, "original") for i in range(1, 5)] + [owner(5), owner(6)]
        self.s3.bad = {r["source_snapshot"]["object_key"] for r in self.db.rows[:4]}
        kinds = [self.run_once()[0]["origin"] for _ in range(8)]
        self.assertEqual(["original", "handoff"]*4, kinds)
        self.assertEqual(6, len({r["Prefix"] for r in self.s3.lists}))

    def test_global_limits_and_retries(self):
        self.args.heads = 2
        self.db.rows = [owner(i) for i in range(1, 6)]
        self.s3.after = lambda: self.s3.budget.charge("HeadObject")
        self.run_once()
        self.assertEqual(2, self.summary["heads"])
        self.assertEqual(1, self.summary["targets"])
        self.assertRaises(scan.Exhausted, self.s3.budget.charge, "HeadObject")
        self.assertRaises(scan.Exhausted, self.s3.budget.charge, "ListObjectVersions")

    def test_exclusive_and_namespace(self):
        with scan.progress(self.path, TARGET, SIZE):
            with self.assertRaises(sqlite3.OperationalError), scan.progress(self.path, TARGET, SIZE):
                self.fail()
        with self.assertRaises(ValueError), scan.progress(self.path, "other", SIZE):
            self.fail()

    def test_corruption(self):
        self.path.write_bytes(b"invalid sqlite")
        with self.assertRaises(sqlite3.DatabaseError):
            self.run_once()
        self.assertFalse(self.s3.lists)

    def test_state_full_rolls_back(self):
        with scan.progress(self.path, TARGET, 16384) as state:
            with self.assertRaises(sqlite3.DatabaseError):
                state.save("page", {"pending": ["x"*20000]})
        with scan.progress(self.path, TARGET, 16384) as state:
            self.assertIsNone(state.read("page"))
        self.assertLessEqual(self.path.stat().st_size, 16384)


    def test_retry_blocked_after_first_send_still_refreshes(self):
        def retry(**params):
            self.s3.budget.charge("ListObjectVersions")
            self.s3.budget.charge("ListObjectVersions")
        with patch.object(self.s3, "list_object_versions", side_effect=retry):
            self.assertEqual("REQUEST_FAILED", self.run_once()[0]["error"])
        self.assertEqual(1, self.db.refreshes)
        self.assertEqual(1, self.summary["lists"])
        self.assertEqual(1, self.code)

    def test_marker_failure_does_not_block_first_page(self):
        self.args.page_size = 1
        self.s3.versions = ["a", "b", "c"]
        self.run_once()
        with patch.object(self.s3, "list_object_versions", side_effect=Missing()):
            self.run_once()
        self.s3.versions.insert(0, "late")
        self.run_once(60)
        self.run_once()
        self.assertEqual(["a", "late", "b"], [h["VersionId"] for h in self.s3.heads])

    def test_crash_after_list_before_refresh_replays_pending(self):
        self.s3.versions = ["a", "b"]
        with patch.object(self.db, "refresh", side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                self.run_once()
        self.run_once(0)
        self.assertEqual(1, len(self.s3.lists))
        self.assertEqual(["a", "b"]*2, [h["VersionId"] for h in self.s3.heads])

    def test_corrupt_cursor_and_different_database(self):
        from types import SimpleNamespace
        info = SimpleNamespace(host="local", port=123, dbname="one", user="reader")
        with scan.progress(self.path, TARGET, SIZE) as state:
            state.bind_database(info)
            info.dbname = "two"
            with self.assertRaises(ValueError):
                state.bind_database(info)
            with state.db:
                state.db.execute("UPDATE progress SET body='{}'")
        with self.assertRaises(ValueError):
            self.run_once()

    def test_refresh_failure_preserves_pending(self):
        with patch.object(self.db, "refresh", side_effect=RuntimeError("secret")):
            self.assertEqual("LOOKUP_FAILED", self.run_once()[0]["event"])
        self.run_once(60)
        self.assertEqual(1, len(self.s3.lists))
        self.assertEqual(2, len(self.s3.heads))

    def test_deadline_before_send(self):
        budget = scan.Budget(self.args)
        budget.start(self.args)
        with patch.object(scan.time, "monotonic", return_value=budget.end):
            with self.assertRaises(scan.Exhausted):
                budget.charge("HeadObject")
        self.assertEqual(100, budget.remaining["HeadObject"])

    def test_sdk_configuration_and_event_guard(self):
        from unittest.mock import Mock
        boto = Mock()
        config = Mock()
        with patch.dict(scan.sys.modules, {"boto3": boto, "botocore.config": config}), patch.dict(
                scan.os.environ, {"HELD_ACCESS_KEY": "fake", "HELD_SECRET_KEY": "fake"}, clear=True):
            budget = scan.Budget(self.args)
            budget.start(self.args)
            client = scan.s3_client(self.args, budget)
        settings = config.Config.call_args.kwargs
        self.assertEqual(2, settings["connect_timeout"])
        self.assertEqual(5, settings["read_timeout"])
        self.assertEqual(2, settings["retries"]["total_max_attempts"])
        event, guard = client.meta.events.register_first.call_args.args
        self.assertEqual("before-send.s3", event)
        guard(event_name=event+".ListObjectVersions")
        with self.assertRaises(scan.Exhausted):
            guard(event_name=event+".ListObjectVersions")
        with self.assertRaises(ValueError):
            guard(event_name=event+".HeadBucket")

    def test_sql_boundary_and_independent_exact_query(self):
        connection = FakeConnection()
        self.db = scan.Database(connection)
        self.s3.after = lambda: connection.actions.append(("HEAD", connection.in_transaction))
        self.s3.versions = ["new"]
        record = self.run_once()[0]
        self.assertEqual("PROTECTED", record["classification"])
        self.assertEqual("PROJECTION_LIMIT", record["diagnosticSkipped"])
        self.assertEqual([("HEAD", False), ("BEGIN", True), ("EXACT", True), ("END", False)],
                         connection.actions)
        self.assertEqual({"new", "prior"}, connection.versions)
        self.assertTrue(connection.read_only)

    def test_invalid_handoff_during_head(self):
        self.s3.after = lambda: self.db.rows[0].update(snapshot_schema_version=2)
        with patch.object(scan.diagnostic, "classify") as classify:
            self.assertEqual("UNRESOLVED", self.run_once()[0]["ownership"])
            classify.assert_not_called()

    def test_target_and_global_list_limits(self):
        self.args.lists = 2
        self.args.target_lists = 2
        self.args.page_size = 1
        self.s3.versions = ["a", "b", "c"]
        self.db.rows = [owner(1), owner(2)]
        self.run_once()
        self.assertEqual(2, self.summary["lists"])
        self.assertEqual(1, self.summary["targets"])
        self.assertEqual(["a", "b"], [h["VersionId"] for h in self.s3.heads])

    def test_prior_live_output_survives_missing_owner(self):
        self.db.rows[0]["source_snapshot"]["version_id"] = "prior"
        self.db.live.add("prior")
        self.s3.after = self.db.rows.clear
        record = self.run_once()[0]
        self.assertEqual("LIVE_EXACT_OUTPUT_REFERENCE", record["protectionReason"])
        self.assertEqual("UNRESOLVED", record["ownership"])
        self.assertFalse(record["observations"][0]["liveExact"])

    def test_insert_behind_database_cursor_and_no_duplicate(self):
        self.args.targets = 1
        self.db.rows = [owner(4), owner(5)]
        self.run_once()
        self.db.rows.append(owner(2))
        self.run_once()
        self.run_once()
        self.assertEqual([owner(i)["source_snapshot"]["object_key"] for i in (4, 5, 2)],
                         [r["Prefix"] for r in self.s3.lists])
        self.db.rows.append(owner(2, "original"))
        self.args.targets = 20
        self.assertEqual(3, len(self.run_once()))

    def test_failed_head_does_not_starve_later_versions(self):
        self.s3.versions = ["bad", "good"]
        self.s3.bad.add("bad")
        self.args.target_heads = 1
        self.run_once()
        self.run_once(60)
        self.assertEqual(["bad", "good"], [h["VersionId"] for h in self.s3.heads])


    def test_only_compare_same_version(self):
        source = self.db.rows[0]["source_snapshot"]
        source.update(version_id="secret-version", expected_size=55, storage_checksum_type="FULL_OBJECT",
                      storage_checksum_algorithm="SHA256", storage_checksum_value=SHA)
        self.db.live.add("secret-version")
        response = dict(VersionId="secret-version", ContentLength=2, ChecksumType="FULL_OBJECT",
                        ChecksumSHA256=base64.b64encode(bytes(range(32))).decode())
        with patch.object(self.s3, "head_object", return_value=response):
            record = self.run_once()[0]
        self.assertEqual("PROTECTED", record["classification"])
        self.assertEqual(["SIZE_CONFLICT", "SHA_CONFLICT"], record["observations"][0]["comparison"])
        self.assertEqual(["NO_SAME_VERSION_EVIDENCE"], scan.compare_head(response, "other", source))
        del response["ContentLength"]
        self.assertIn("SIZE_MISSING", scan.compare_head(response, "secret-version", source))

    def test_composite_part_count_and_type(self):
        source = owner()["source_snapshot"]
        source.update(worker_whole_sha256="f"*64, expected_size=4,
                      multipart_receipt=json.dumps(dict(operation="COMPLETE", versionId="v",
                          listParts=[dict(size=2), dict(size=2)], checksumType="COMPOSITE", checksum=SHA+"-2")))
        response = dict(ContentLength=4, ChecksumType="COMPOSITE", ChecksumSHA256=SHA+"-2")
        self.assertEqual([], scan.compare_head(response, "v", source))
        response["ChecksumSHA256"] = SHA+"-3"
        self.assertEqual(["PART_COUNT_CONFLICT"], scan.compare_head(response, "v", source))
        response.update(ChecksumType="FULL_OBJECT", ChecksumSHA256=SHA)
        self.assertIn("TYPE_CONFLICT", scan.compare_head(response, "v", source))

    def test_unknown_type_does_not_hide_damaged_sha(self):
        for value, code in [(None, "SHA_MISSING"), ("", "SHA_EMPTY"), ("!", "SHA_ENCODING_INVALID"),
                            ("YQ==", "SHA_LENGTH_INVALID"), (SHA, None)]:
            response = dict(ContentLength=1, ChecksumSHA256=value)
            issues = scan.compare_head(response, "v", {})
            self.assertIn("TYPE_UNSPECIFIED", issues)
            if code:
                self.assertIn(code, issues)
            self.assertNotIn("FULL_OBJECT", issues)

    def test_unspecified_put_checksum_conflict_is_not_promoted(self):
        source = owner(kind="original")["source_snapshot"]
        source.update(expected_size=3, version_id="v", storage_checksum_algorithm="SHA256",
                      storage_checksum_type=None, storage_checksum_value=SHA)
        response = dict(ContentLength=3, ChecksumSHA256=base64.b64encode(b"x"*32).decode())
        issues = scan.compare_head(response, "v", source)
        self.assertIn("TYPE_UNSPECIFIED", issues)
        self.assertIn("SHA_CONFLICT", issues)
        self.assertNotIn("FULL_OBJECT", issues)

    def test_initialization_failure_never_reuses_empty_file(self):
        self.path.touch()
        with self.assertRaises(sqlite3.Error):
            self.run_once()
        self.assertFalse(self.s3.lists)

    def test_binding_change_and_late_receipt(self):
        initial = owner(kind="original")
        for key in ("purpose", "input_fingerprint", "expected_size", "file_format", "worker_whole_sha256",
                    "upload_mode", "multipart_upload_id"):
            changed = owner()
            changed["source_snapshot"][key] = "different"
            result = scan.review(initial, ([changed], set(), [], []), BUCKET, TARGET)
            self.assertEqual("UNRESOLVED", result["ownership"], key)
        moved = owner()
        moved["source_snapshot"].update(late_put_receipt=dict(version_id="v", content_length=1,
            storage_checksum_algorithm="SHA256", storage_checksum_type="FULL_OBJECT", storage_checksum_value=SHA))
        self.assertEqual("MOVED", scan.review(initial, ([moved], set(), [], []), BUCKET, TARGET)["ownership"])
        self.assertEqual([], scan.compare_head(dict(ContentLength=1, ChecksumType="FULL_OBJECT",
                                                    ChecksumSHA256=SHA), "v", moved["source_snapshot"]))

    def test_restart_marker_cycles_and_late_insert(self):
        for cycle in ("AB", "ABC"):
            def listing(**params):
                self.s3.budget.charge("ListObjectVersions")
                key = params["Prefix"]
                last = params.get("VersionIdMarker", cycle[-1])
                following = cycle[(cycle.index(last)+1) % len(cycle)]
                return dict(IsTruncated=True, NextKeyMarker=key, NextVersionIdMarker=following,
                            Versions=[dict(Key=key, VersionId=following)])
            with patch.object(self.s3, "list_object_versions", side_effect=listing):
                for _ in range(8):
                    result = self.run_once()[0]
                    if result["error"]:
                        break
                self.assertEqual("MARKER_NO_PROGRESS", result["error"])
                self.assertEqual("INCOMPLETE", result["walk"])
                self.assertEqual(1, self.code)
            self.s3.versions = ["later"]
            self.run_once()
            self.assertEqual("later", self.s3.heads[-1]["VersionId"])

    def test_bounded_long_cycle_detection(self):
        work = dict(preview=False)
        with self.assertRaises(scan.MarkerCycle):
            for i in range(600):
                scan.record_marker(work, ["key", str(i % 100)])
                self.assertLessEqual(len(work["history"]), scan.HISTORY_LIMIT)

    def test_long_cycle_across_sqlite_reopens(self):
        self.args.page_size = 1
        period = scan.HISTORY_LIMIT + 3

        def listing(**params):
            self.s3.budget.charge("ListObjectVersions")
            key = params["Prefix"]
            current = int(params.get("VersionIdMarker", "-1"))
            following = str((current + 1) % period)
            return dict(IsTruncated=True, NextKeyMarker=key, NextVersionIdMarker=following,
                        Versions=[dict(Key=key, VersionId=following)])

        with patch.object(self.s3, "list_object_versions", side_effect=listing):
            for step in range(8 * period):
                row = self.run_once()[0]
                if row["error"]:
                    break
        self.assertGreaterEqual(step, period)
        self.assertEqual("MARKER_NO_PROGRESS", row["error"])
        self.assertEqual("INCOMPLETE", row["walk"])
        self.assertEqual(1, self.code)
        self.s3.versions = ["later"]
        self.assertEqual("END", self.run_once()[0]["walk"])
        self.assertEqual("later", self.s3.heads[-1]["VersionId"])

    def test_composite_count_bounds(self):
        for suffix in ("0", "00", "01", "1", "9999", "10000", "10001", "99999", "100000"):
            with self.subTest(suffix=suffix):
                valid = suffix in ("1", "9999", "10000")
                head = dict(VersionId="v", ContentLength=1, ChecksumType="COMPOSITE",
                            ChecksumSHA256=SHA+"-"+suffix)
                self.assertEqual(valid, scan.head_result(head, "v") == "COMPOSITE")
                self.assertEqual(not valid, "PART_COUNT_INVALID" in scan.compare_head(head, "v", {}))
        for count in (0, True, "01", 10001, 99999):
            head = dict(VersionId="v", ContentLength=1, ChecksumType="COMPOSITE",
                        ChecksumSHA256=SHA+"-1", PartsCount=count)
            self.assertIn("PART_COUNT_INVALID", scan.compare_head(head, "v", {}))
            self.assertNotEqual("COMPOSITE", scan.head_result(head, "v"))

    def test_summary_size_requires_same_version_and_complete_sum(self):
        source = owner()["source_snapshot"]
        item = dict(version="v", parts=1, type="COMPOSITE", sha=SHA+"-1", size=2)
        source.update(expected_size=1, complete_versions=[item])
        response = dict(ContentLength=1, ChecksumType="COMPOSITE", ChecksumSHA256=SHA+"-1")
        self.assertEqual(["SIZE_CONFLICT"], scan.compare_head(response, "v", source))
        self.assertEqual(["NO_SAME_VERSION_EVIDENCE"], scan.compare_head(response, "other", source))
        item["size"] = None
        self.assertEqual(["SIZE_EVIDENCE_MISSING"], scan.compare_head(response, "v", source))

    def test_truncated_without_progress(self):
        with self.assertRaises(scan.MarkerCycle):
            scan.page(dict(IsTruncated=True, NextKeyMarker="key", NextVersionIdMarker="v"), "key", None, 1)

    def test_preview_does_not_reset_marker_failure_delay(self):
        self.args.page_size = 1
        self.s3.versions = ["a", "b"]
        self.run_once()
        for delay in (60, 120, 240):
            with patch.object(self.s3, "list_object_versions", side_effect=Missing()):
                self.run_once()
            self.assertFalse(self.run_once(delay-1))
            self.assertEqual("PREVIEW", self.run_once(1)[0]["walk"])
            self.assertFalse(self.run_once(delay-1))

    def test_nonpersistent_paths(self):
        for value in (":memory:", "file::memory:?cache=shared", "file:test?mode=memory", ""):
            with self.assertRaises(ValueError), scan.progress(Path(value), TARGET, SIZE):
                self.fail()


class FakeConnection:
    in_transaction = False
    read_only = False

    def __init__(self):
        self.actions = []

    @contextmanager
    def transaction(self):
        self.in_transaction = True
        self.actions.append(("BEGIN", True))
        try:
            yield
        finally:
            self.in_transaction = False
            self.actions.append(("END", False))

    def execute(self, sql, params=()):
        if sql.startswith("SET TRANSACTION"):
            self.read_only = "READ ONLY" in sql and "REPEATABLE READ" in sql
            return
        if "AS uid" in sql:
            return [{"uid": owner()["transfer_id"]}] if "held_result_transfer" in sql else []
        if sql == scan.OWNERS:
            row = owner()
            source = row.pop("source_snapshot")
            source.update(version_id="prior")
            self.rows = [dict(row, metadata=source, full_source=None, invalid_receipt=False)]
        elif "ANY(" in sql:
            self.actions.append(("EXACT", self.in_transaction))
            self.versions = set(params[-1])
            return [{"storage_version_id": "new"}]
        elif sql.startswith(scan.OUTPUTS) and params[-1] == 257:
            self.rows = [{}]*257
        elif sql.startswith(scan.TRANSFERS):
            self.rows = []
        else:
            raise AssertionError("예상하지 않은 쿼리입니다.")
        return self

    def fetchall(self):
        return self.rows


class InstanceTests(unittest.TestCase):
    def setUp(self):
        import verify_held_s3_scan_219 as verify
        self.verify = verify
        self.cid = "a"*64
        self.calls = []
        self.running = False
        self.fault = ""
        self.output = io.StringIO()
        self.enterContext(redirect_stdout(self.output))
        self.enterContext(patch.dict(verify.os.environ, {"DOCKER_HOST": ""}))
        self.enterContext(patch.object(verify, "docker", self.docker))

    def docker(self, command, *args):
        self.calls.append(command)
        if command == "context":
            return "unix:///var/run/docker.sock"
        if command == "create":
            self.name = args[args.index("--name")+1]
            self.assertIn("io.rendergrid.run="+self.name, args)
            if self.fault == "lost":
                raise TimeoutError("생성 응답 유실")
            return self.cid
        if command == "ps":
            if "--no-trunc" in args:
                self.assertIn("name=^/"+self.name+"$", args)
                self.assertIn("label=io.rendergrid.run="+self.name, args)
                return self.cid
            return ""
        self.assertEqual(self.cid, args[-1])
        if command == "container":
            if self.fault == "inspect" or (self.fault == "once" and self.calls.count(command) == 1):
                raise TimeoutError("검사 실패")
            return json.dumps([dict(Id=self.cid, Image=self.verify.PG, Name="/"+self.name,
                Config=dict(Labels={"io.rendergrid.run": "other" if self.fault == "foreign" else self.name}),
                Mounts=[dict(Type="bind" if self.fault == "mount" else "tmpfs")],
                State=dict(Running=self.running),
                NetworkSettings=dict(Ports={"5432/tcp": [dict(HostIp="127.0.0.1", HostPort="1234")]}))])
        if command == "start":
            self.running = True
        elif command == "stop":
            if self.fault == "stop":
                raise TimeoutError("중지 실패")
            self.running = False
        elif command == "rm":
            self.assertFalse(self.running)
        else:
            self.fail("예상하지 않은 명령")
        return self.cid

    def run_instance(self, fault):
        self.fault = fault
        with self.verify.instance(self.verify.PG, 5432, []) as _:
            raise ValueError("원래 오류")

    def test_create_response_lost(self):
        with self.assertRaisesRegex(TimeoutError, "생성 응답 유실"):
            self.run_instance("lost")
        self.assertEqual(1, self.calls.count("rm"))

    def test_one_inspect_failure(self):
        with self.assertRaises(TimeoutError):
            self.run_instance("once")
        self.assertIn("rm", self.calls)

    def test_unsuitable_mount(self):
        with self.assertRaisesRegex(AssertionError, "마운트"):
            self.run_instance("mount")
        self.assertNotIn("start", self.calls)
        self.assertIn("rm", self.calls)

    def test_unidentified_resource_preserved(self):
        for fault in ("foreign", "inspect"):
            with self.assertRaises(ExceptionGroup) as caught:
                self.run_instance(fault)
            self.assertEqual(2, len(caught.exception.exceptions))
            self.assertIn("보존", self.output.getvalue())
            self.assertFalse(set(self.calls) & {"start", "stop", "rm"})

    def test_stop_failure_preserves_both_errors(self):
        with self.assertRaises(ExceptionGroup) as caught:
            self.run_instance("stop")
        self.assertEqual(["원래 오류", "중지 실패"], list(map(str, caught.exception.exceptions)))
        self.assertNotIn("rm", self.calls)
        self.assertIn("보존", self.output.getvalue())


if __name__ == "__main__":
    unittest.main()
