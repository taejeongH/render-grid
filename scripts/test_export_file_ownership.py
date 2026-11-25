"""실제 Docker/DB 연결 없이 소유권 export의 하드 가드와 비밀값 배제를 검사한다."""

import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

from diagnose_file_ownership import DiagnosticError, Snapshot
import export_file_ownership as export


RUN_ID = "1" * 32


def inspection():
    return {"id": "a" * 64, "running": True, "mounts": [{"Type": "tmpfs"}],
            "labels": {"io.rendergrid.issue": "133", "io.rendergrid.run": RUN_ID, "io.rendergrid.disposable": "true"}}


def db_document():
    return {"version": 1, "capture_started_at": "2026-11-25T00:00:00Z", "capture_finished_at": "2026-11-25T00:00:01Z",
            **{section: [] for section in export.DB_SECTIONS}}


class ExportTests(unittest.TestCase):
    def test_run_id_cannot_select_arbitrary_container_or_database(self):
        for value in ("", "main", "1;drop", "x" * 32, "A" * 32, None):
            command = Mock()
            with self.subTest(value=value), self.assertRaises(DiagnosticError):
                export.collect_database(value, command)
            command.assert_not_called()

    def test_inspect_selects_no_environment_or_secret_fields(self):
        command = Mock(return_value=json.dumps(inspection()))
        self.assertEqual("a" * 64, export.verified_container(RUN_ID, command))
        args = command.call_args.args[0]
        self.assertEqual("rendergrid-issue133-" + RUN_ID, args[-1])
        self.assertNotIn("Env", args[-2])
        self.assertNotIn("Config}}", args[-2])

    def test_missing_label_wrong_id_mount_and_stopped_container_are_rejected(self):
        invalid = []
        for key in ("io.rendergrid.issue", "io.rendergrid.run", "io.rendergrid.disposable"):
            value = inspection()
            del value["labels"][key]
            invalid.append(value)
        for key, replacement in (("running", False), ("id", "other"), ("labels", None), ("mounts", None), ("mounts", [{"Type": "bind"}]), ("mounts", [{"Type": "volume"}])):
            value = inspection()
            value[key] = replacement
            invalid.append(value)
        for value in invalid:
            with self.subTest(value=value), self.assertRaises(DiagnosticError):
                export.verified_container(RUN_ID, Mock(return_value=json.dumps(value)))

    def test_database_selects_are_static_read_only_and_have_timeouts_and_limits(self):
        sql = export.projection_sql().upper()
        self.assertIn("REPEATABLE READ READ ONLY", sql)
        self.assertIn("SET LOCAL STATEMENT_TIMEOUT = '5S'", sql)
        self.assertIn("SET LOCAL LOCK_TIMEOUT = '1S'", sql)
        self.assertEqual(6, sql.count("LIMIT 1001"))
        for word in ("INSERT ", "UPDATE ", "DELETE ", "DROP ", "TRUNCATE ", "RECOVERY_SECRET", "PASSWORD", "OWNER_PID"):
            self.assertNotIn(word, sql)

    def test_database_export_uses_pinned_container_id_and_no_password_arguments(self):
        command = Mock(side_effect=[json.dumps(inspection()), json.dumps({"read_only": "on", "snapshot": db_document()})])
        report = export.collect_database(RUN_ID, command)
        self.assertTrue(report["complete"])
        Snapshot.parse(report["snapshot"])
        arguments = command.call_args_list[1].args[0]
        self.assertEqual("a" * 64, arguments[3])
        self.assertEqual("rendergrid_issue133_" + RUN_ID, arguments[-1])
        self.assertNotIn("--password", arguments)

    def test_non_read_only_oversized_invalid_and_incomplete_db_projection_fail_closed(self):
        value = {"read_only": "on", "snapshot": db_document()}
        oversized = copy.deepcopy(value)
        oversized["snapshot"]["projects"] = [{"id": 1, "archive_path": "one/archive.zip"}] * 1001
        for raw in ("not json", "{}", json.dumps({**value, "read_only": "off"}), json.dumps(oversized)):
            command = Mock(side_effect=[json.dumps(inspection()), raw])
            with self.subTest(raw=raw[:80]), self.assertRaises(DiagnosticError):
                export.collect_database(RUN_ID, command)

    def test_command_failure_preserves_cause_without_printing_raw_stderr(self):
        with patch.object(export.subprocess, "run", return_value=type("Result", (), {"returncode": 1, "stderr": "private-token", "stdout": "private-path"})()):
            with self.assertRaises(DiagnosticError) as caught:
                export.execute(["unused"])
        self.assertNotIn("private", str(caught.exception))

    def test_worker_requires_matching_new_offline_fixture_marker(self):
        with tempfile.TemporaryDirectory(prefix="rendergrid-133-export-") as temporary:
            root = Path(temporary)
            (root / "result-recovery").mkdir()
            with self.assertRaises(OSError):
                export.collect_worker(root, RUN_ID)
            (root / ".issue133-offline.json").write_text(json.dumps({"issue": 133, "run_id": "2" * 32, "offline_copy": True}))
            with self.assertRaises(DiagnosticError):
                export.collect_worker(root, RUN_ID)

    def test_worker_minimal_projection_does_not_export_secret_paths_or_task_body(self):
        with tempfile.TemporaryDirectory(prefix="rendergrid-133-export-") as temporary:
            root = Path(temporary)
            (root / ".issue133-offline.json").write_text(json.dumps({"issue": 133, "run_id": RUN_ID, "offline_copy": True}))
            directory = root / "result-recovery/7-fixture"
            directory.mkdir(parents=True)
            entry = {"directoryName": "7-fixture", "task": {"attemptId": 7, "recoverySecret": "private-secret", "blendFile": "private-path"}, "workerId": 1, "phase": "PENDING"}
            path = directory / "submission.json"
            path.write_text(json.dumps(entry), encoding="utf-8")
            before = path.read_bytes(), path.stat().st_mtime_ns
            report = export.collect_worker(root, RUN_ID)
            self.assertTrue(report["complete"])
            self.assertEqual([{"directory_name": "7-fixture", "attempt_id": 7, "worker_id": 1, "phase": "PENDING"}], report["snapshot"]["worker_journals"])
            self.assertNotIn("private", json.dumps(report))
            self.assertNotIn(str(root), json.dumps(report))
            self.assertEqual(before, (path.read_bytes(), path.stat().st_mtime_ns))

    def test_invalid_or_secret_sized_journal_is_visible_as_incomplete_without_raw_output(self):
        with tempfile.TemporaryDirectory(prefix="rendergrid-133-export-") as temporary:
            root = Path(temporary)
            (root / ".issue133-offline.json").write_text(json.dumps({"issue": 133, "run_id": RUN_ID, "offline_copy": True}))
            directory = root / "result-recovery/7-fixture"
            directory.mkdir(parents=True)
            (directory / "submission.json").write_bytes(b"private" * 10000)
            report = export.collect_worker(root, RUN_ID)
            self.assertFalse(report["complete"])
            self.assertEqual([], report["snapshot"]["worker_journals"])
            self.assertNotIn("private", json.dumps(report))


if __name__ == "__main__":
    unittest.main()
