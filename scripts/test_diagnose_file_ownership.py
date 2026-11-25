"""서버·DB·Worker 없이 임시 파일 상태와 최소 소유권 projection만 검증한다."""

from contextlib import redirect_stderr, redirect_stdout
import io
import json
import os
from pathlib import Path
import stat
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import diagnose_file_ownership as diagnostic


def document(**sections):
    return {"version": 1, "capture_started_at": "2026-11-25T10:00:00+09:00",
            "capture_finished_at": "2026-11-25T10:00:01+09:00", **sections}


class OwnershipTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="rendergrid-133-unit-")
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.roots = {kind: self.directory / kind.lower() for kind in diagnostic.STORAGE_KINDS}
        for root in self.roots.values():
            root.mkdir()

    def file(self, kind, relative, content=b"fixture"):
        path = self.roots[kind] / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
        return path

    def report(self, value=None, **limits):
        return diagnostic.diagnose(self.roots, diagnostic.Snapshot.parse(value or document()), **limits)

    def entry(self, report, kind, path):
        return next(entry for entry in report["entries"] if entry["storage_kind"] == kind and entry["path"] == path)

    def test_project_archive_and_extracted_assets_have_recorded_owner(self):
        for path in ("one/archive.zip", "one/files/scene.blend", "one/files/textures/바닥.png", "one/unknown.tmp"):
            self.file("PROJECT", path)
        report = self.report(document(projects=[{"id": 2, "archive_path": "one/archive.zip"}]))
        for path in ("one/archive.zip", "one/files/scene.blend", "one/files/textures/바닥.png"):
            self.assertEqual("REFERENCED", self.entry(report, "PROJECT", path)["classification"])
        self.assertEqual("UNKNOWN", self.entry(report, "PROJECT", "one/unknown.tmp")["classification"])

    def test_unregistered_project_partial_upload_is_unknown_not_orphan(self):
        self.file("PROJECT", "unregistered/archive.zip", b"partial zip")
        self.file("PROJECT", "unregistered/files/scene.blend")
        report = self.report(document(projects=[]))
        self.assertTrue(all(entry["classification"] == "UNKNOWN" for entry in report["entries"]))
        self.assertFalse(report["deletion_authorized"])

    def test_staging_cannot_distinguish_active_transfer_from_crash_residual(self):
        self.file("OUTPUT", "attempt-results/staging/upload-active.tmp")
        self.file("OUTPUT", "attempt-results/staging/upload-crashed.tmp")
        report = self.report()
        for name in ("active", "crashed"):
            entry = self.entry(report, "OUTPUT", f"attempt-results/staging/upload-{name}.tmp")
            self.assertEqual("UNKNOWN", entry["classification"])
            self.assertIn("staging_has_no_attempt_identity", entry["evidence"])

    def test_analysis_use_does_not_identify_metadata_workspace(self):
        self.file("ANALYSIS", "metadata-unlinked/result.json")
        report = self.report(document(project_analysis_use=[{"id": "use-1", "project_id": 7, "phase": "RUNNING"}]))
        entry = self.entry(report, "ANALYSIS", "metadata-unlinked/result.json")
        self.assertEqual("UNKNOWN", entry["classification"])
        self.assertEqual(1, report["snapshot"]["analysis_use_count_without_workspace_mapping"])

    def test_explicit_observed_paths_are_protected_only_as_projection(self):
        self.file("OUTPUT", "attempt-results/staging/upload-active.tmp")
        self.file("ANALYSIS", "metadata-active/process.log")
        self.file("PROJECT", "uploading/archive.zip")
        uses = [
            {"storage_kind": "OUTPUT", "relative_path": "attempt-results/staging/upload-active.tmp", "path_kind": "FILE", "use_kind": "UPLOAD"},
            {"storage_kind": "ANALYSIS", "relative_path": "metadata-active", "path_kind": "DIRECTORY", "use_kind": "ANALYSIS"},
            {"storage_kind": "PROJECT", "relative_path": "uploading", "path_kind": "DIRECTORY", "use_kind": "PROJECT_UPLOAD"},
        ]
        report = self.report(document(observed_uses=uses))
        for kind, path in (("OUTPUT", "attempt-results/staging/upload-active.tmp"), ("ANALYSIS", "metadata-active/process.log"), ("PROJECT", "uploading/archive.zip")):
            entry = self.entry(report, kind, path)
            self.assertEqual("ACTIVE_OR_RECOVERY_PENDING", entry["classification"])
            self.assertTrue(any("projection_only" in reason for reason in entry["evidence"]))

    def test_all_attempt_statuses_preserve_unconfirmed_result_and_log(self):
        self.file("OUTPUT", "attempt-results/7/result")
        self.file("OUTPUT", "attempt-logs/7.log")
        self.file("OUTPUT", "attempt-results/70/result")
        for status in sorted(diagnostic.ATTEMPT_STATUSES):
            with self.subTest(status=status):
                report = self.report(document(task_attempts=[{"id": 7, "status": status}]))
                for path in ("attempt-results/7/result", "attempt-logs/7.log"):
                    self.assertEqual("ACTIVE_OR_RECOVERY_PENDING", self.entry(report, "OUTPUT", path)["classification"])
                self.assertEqual("UNKNOWN", self.entry(report, "OUTPUT", "attempt-results/70/result")["classification"])

    def test_output_record_is_referenced_even_when_attempt_export_is_missing(self):
        self.file("OUTPUT", "attempt-results/7/result")
        report = self.report(document(render_outputs=[{"id": 9, "attempt_id": 7, "storage_path": "attempt-results/7/result"}]))
        self.assertEqual("REFERENCED", self.entry(report, "OUTPUT", "attempt-results/7/result")["classification"])
        self.assertIn("task_attempts", report["snapshot"]["missing_sections"])

    def test_cleanup_queue_is_evidence_not_a_delete_command(self):
        self.file("OUTPUT", "attempt-results/7/result")
        self.file("PROJECT", "deleted/archive.zip")
        report = self.report(document(
            job_deletion_file=[{"storage_kind": "OUTPUT", "relative_path": "attempt-results/7"}],
            project_deletion_file=[{"storage_kind": "PROJECT", "relative_path": "deleted"}]))
        for kind, path in (("OUTPUT", "attempt-results/7/result"), ("PROJECT", "deleted/archive.zip")):
            entry = self.entry(report, kind, path)
            self.assertEqual("CLEANUP_PENDING", entry["classification"])
            self.assertFalse(entry["deletion_authorized"])
            self.assertTrue((self.roots[kind] / path).exists())

    def test_cleanup_reference_conflict_is_unknown(self):
        self.file("PROJECT", "one/archive.zip")
        report = self.report(document(projects=[{"id": 2, "archive_path": "one/archive.zip"}],
                                      project_deletion_file=[{"storage_kind": "PROJECT", "relative_path": "one"}]))
        entry = self.entry(report, "PROJECT", "one/archive.zip")
        self.assertEqual("UNKNOWN", entry["classification"])
        self.assertIn("conflicting_snapshot_evidence", entry["evidence"])

    def test_journal_phases_preserve_receipts_results_and_held_records(self):
        self.file("WORKER", "result-recovery/7-fixture/output/result.exr")
        for phase in sorted(diagnostic.JOURNAL_PHASES):
            with self.subTest(phase=phase):
                report = self.report(document(worker_journals=[{"directory_name": "7-fixture", "attempt_id": 7, "worker_id": 1, "phase": phase}]))
                category = self.entry(report, "WORKER", "result-recovery/7-fixture/output/result.exr")["classification"]
                self.assertEqual("RETAINED_JOURNAL" if phase in {"STOPPED", "STOP_CONFIRMED", "HELD_TARGET_REMOVED"} else "ACTIVE_OR_RECOVERY_PENDING", category)

    def test_unprojected_journal_remains_unknown_and_secret_contents_are_not_read(self):
        self.file("WORKER", "result-recovery/7-fixture/submission.json", b'{"recoverySecret":"private-secret"}')
        with patch("builtins.open", side_effect=AssertionError("파일 본문을 열면 안 됩니다.")), patch.object(os, "open", side_effect=AssertionError("파일 본문을 열면 안 됩니다.")):
            report = self.report()
        self.assertEqual("UNKNOWN", self.entry(report, "WORKER", "result-recovery/7-fixture/submission.json")["classification"])
        self.assertNotIn("private-secret", json.dumps(report))

    def test_read_only_scan_preserves_all_fixture_bytes_and_modification_times(self):
        files = [self.file("PROJECT", "one/archive.zip"), self.file("OUTPUT", "attempt-results/7/result"), self.file("WORKER", "result-recovery/7-fixture/submission.json")]
        before = [(path.read_bytes(), path.stat().st_mtime_ns) for path in files]
        self.report()
        self.assertEqual(before, [(path.read_bytes(), path.stat().st_mtime_ns) for path in files])

    def test_no_root_or_implicit_root_is_allowed(self):
        snapshot = diagnostic.Snapshot.parse(document())
        for roots in ({}, {"OTHER": self.directory}, {"OUTPUT": Path("relative")}, {"OUTPUT": Path(self.directory.anchor)}):
            with self.subTest(roots=roots), self.assertRaises(diagnostic.DiagnosticError):
                diagnostic.diagnose(roots, snapshot)

    def test_overlapping_roots_are_rejected(self):
        with self.assertRaises(diagnostic.DiagnosticError):
            diagnostic.diagnose({"PROJECT": self.directory, "OUTPUT": self.roots["OUTPUT"]}, diagnostic.Snapshot.parse(document()))

    def test_missing_or_file_root_is_not_created_or_replaced(self):
        file = self.file("OUTPUT", "file")
        missing = self.directory / "missing"
        for root in (file, missing):
            with self.subTest(root=root), self.assertRaises((OSError, diagnostic.DiagnosticError)):
                diagnostic.diagnose({"OUTPUT": root}, diagnostic.Snapshot.parse(document()))
        self.assertFalse(missing.exists())

    def test_reparse_points_are_unsafe_even_without_symlink_mode(self):
        self.assertTrue(diagnostic.linked(SimpleNamespace(st_mode=stat.S_IFDIR, st_file_attributes=0x400)))
        self.assertTrue(diagnostic.linked(SimpleNamespace(st_mode=stat.S_IFLNK)))

    def symlink(self, link, target):
        try:
            link.symlink_to(target, target_is_directory=target.is_dir())
        except OSError as failure:
            self.skipTest("임시 symlink 생성 권한 없음: " + type(failure).__name__)

    def test_tree_symlink_is_not_followed_or_classified_as_reference(self):
        outside = self.directory / "outside"
        outside.mkdir()
        (outside / "external-file").write_bytes(b"preserve")
        link = self.roots["OUTPUT"] / "linked"
        self.symlink(link, outside)
        report = self.report(document(job_deletion_file=[{"storage_kind": "OUTPUT", "relative_path": "linked"}]))
        self.assertEqual("UNKNOWN", self.entry(report, "OUTPUT", "linked")["classification"])
        self.assertFalse(any(entry["path"] == "linked/external-file" for entry in report["entries"]))
        self.assertEqual(b"preserve", (outside / "external-file").read_bytes())

    def test_symlink_root_and_symlink_parent_are_rejected(self):
        link = self.directory / "linked-root"
        self.symlink(link, self.roots["OUTPUT"])
        nested = self.roots["OUTPUT"] / "nested"
        nested.mkdir()
        for root in (link, link / "nested"):
            with self.subTest(root=root), self.assertRaises(diagnostic.DiagnosticError):
                diagnostic.diagnose({"OUTPUT": root}, diagnostic.Snapshot.parse(document()))

    def test_size_change_during_observation_downgrades_reference(self):
        path = self.file("OUTPUT", "result")
        checked = diagnostic.checked_path
        changed = False

        def change_before_recheck(current):
            nonlocal changed
            if Path(current) == path and not changed:
                path.write_bytes(b"changed fixture contents")
                changed = True
            return checked(current)

        with patch.object(diagnostic, "checked_path", side_effect=change_before_recheck):
            report = self.report(document(render_outputs=[{"id": 1, "attempt_id": 7, "storage_path": "result"}]))
        self.assertEqual("UNKNOWN", self.entry(report, "OUTPUT", "result")["classification"])
        self.assertFalse(report["scan_complete"])

    def test_windows_direntry_cached_identity_is_not_used_for_recheck(self):
        path = self.file("OUTPUT", "result")
        snapshot = diagnostic.Snapshot.parse(document(render_outputs=[{"id": 1, "attempt_id": 7, "storage_path": "result"}]))
        # Windows DirEntry.stat의 0 inode/dev와 Path.lstat의 실제 식별자를 섞지 않는다.
        with patch.object(os, "scandir") as scandir:
            scandir.return_value.__enter__.return_value = iter([SimpleNamespace(path=str(path))])
            report = diagnostic.diagnose({"OUTPUT": self.roots["OUTPUT"]}, snapshot)
        self.assertTrue(report["scan_complete"])
        self.assertEqual("REFERENCED", self.entry(report, "OUTPUT", "result")["classification"])

    def test_directory_access_error_is_visible_and_does_not_follow_another_root(self):
        original = os.scandir

        def inaccessible(path):
            if Path(path) == self.roots["OUTPUT"]:
                raise PermissionError("개인 경로를 포함할 수 있는 원본 오류")
            return original(path)

        with patch.object(os, "scandir", side_effect=inaccessible):
            report = self.report()
        self.assertFalse(report["scan_complete"])
        self.assertIn("FILESYSTEM_OBSERVATION_FAILED", [issue["code"] for issue in report["issues"]])
        self.assertNotIn("개인 경로", json.dumps(report))

    def test_entry_limit_reports_partial_results(self):
        for index in range(4):
            self.file("OUTPUT", f"file-{index}")
        report = self.report(max_entries=2)
        self.assertEqual(2, len(report["entries"]))
        self.assertFalse(report["scan_complete"])
        self.assertIn("MAX_ENTRIES", [issue["code"] for issue in report["issues"]])

    def test_depth_limit_does_not_recurse_into_deeper_tree(self):
        self.file("OUTPUT", "one/two/three/result")
        report = self.report(max_depth=1)
        self.assertFalse(report["scan_complete"])
        self.assertFalse(any(entry["path"].endswith("result") for entry in report["entries"]))

    def test_stale_snapshot_never_asserts_atomicity_or_deletion_permission(self):
        report = self.report({**document(), "capture_started_at": "2000-01-01T00:00:00Z", "capture_finished_at": "2000-01-01T00:00:01Z"})
        self.assertEqual("NON_ATOMIC_OBSERVATION", report["consistency"])
        self.assertFalse(report["deletion_authorized"])
        self.assertNotIn(str(self.directory), json.dumps(report))


class InputTests(unittest.TestCase):
    def test_traversal_absolute_windows_and_ambiguous_paths_are_rejected(self):
        for path in ("", ".", "..", "../outside", "a/../b", "a/./b", "/outside", "C:/outside", "C:outside", "//server/share", "a\\b", "a//b", "a/", "bad\x00file", 7):
            with self.subTest(path=path), self.assertRaises(diagnostic.DiagnosticError):
                diagnostic.relative_path(path)

    def test_invalid_reference_does_not_degrade_to_a_usable_report(self):
        with self.assertRaises(diagnostic.DiagnosticError):
            diagnostic.Snapshot.parse(document(job_deletion_file=[{"storage_kind": "OUTPUT", "relative_path": "../outside"}]))

    def test_invalid_version_fields_timestamps_and_sections_are_rejected(self):
        for value in (None, [], {}, {**document(), "version": True}, {**document(), "version": 2}, {**document(), "secret": "private"},
                      {**document(), "capture_started_at": "2026-11-25T10:00:00"}, {**document(), "capture_finished_at": "2000-01-01T00:00:00Z"},
                      document(projects={}), document(projects=[None])):
            with self.subTest(value=value), self.assertRaises(diagnostic.DiagnosticError):
                diagnostic.Snapshot.parse(value)

    def test_ids_statuses_and_journal_fields_are_validated(self):
        values = [document(projects=[{"id": identifier, "archive_path": "one/archive.zip"}]) for identifier in (0, -1, True, "7")]
        values += [document(task_attempts=[{"id": 1, "status": status}]) for status in ("UNKNOWN", [], None)]
        values += [document(worker_journals=[{"directory_name": "8-other", "attempt_id": 7, "worker_id": 1, "phase": "PENDING"}]),
                   document(worker_journals=[{"directory_name": "7-one", "attempt_id": 7, "worker_id": 1, "phase": "PENDING", "recoverySecret": "private"}]),
                   document(observed_uses=[{"storage_kind": "OUTPUT", "relative_path": "file", "path_kind": "DIRECTORY", "use_kind": "UPLOAD"}])]
        for value in values:
            with self.subTest(value=value), self.assertRaises(diagnostic.DiagnosticError):
                diagnostic.Snapshot.parse(value)

    def test_snapshot_reader_rejects_invalid_duplicate_and_oversized_json(self):
        with tempfile.TemporaryDirectory(prefix="rendergrid-133-input-") as temporary:
            path = Path(temporary) / "snapshot.json"
            for content in (b"not-json", b'{"version":1,"version":2}', b" " * (diagnostic.MAX_SNAPSHOT_BYTES + 1)):
                path.write_bytes(content)
                with self.subTest(size=len(content)), self.assertRaises(diagnostic.DiagnosticError):
                    diagnostic.read_snapshot(path)

    def test_cli_success_prints_only_diagnostic_and_keeps_input(self):
        with tempfile.TemporaryDirectory(prefix="rendergrid-133-cli-") as temporary:
            directory = Path(temporary)
            root = directory / "outputs"
            root.mkdir()
            path = directory / "snapshot.json"
            source = json.dumps(document())
            path.write_text(source, encoding="utf-8")
            output = io.StringIO()
            with redirect_stdout(output):
                result = diagnostic.main(["--snapshot", str(path), "--output-root", str(root)])
            self.assertEqual(0, result)
            self.assertEqual([], json.loads(output.getvalue())["entries"])
            self.assertNotIn(str(directory), output.getvalue())
            self.assertEqual(source, path.read_text(encoding="utf-8"))

    def test_cli_missing_snapshot_error_does_not_expose_absolute_path(self):
        with tempfile.TemporaryDirectory(prefix="rendergrid-133-cli-") as temporary:
            path = Path(temporary) / "private-missing.json"
            error = io.StringIO()
            with redirect_stderr(error):
                result = diagnostic.main(["--snapshot", str(path)])
            self.assertEqual(2, result)
            self.assertNotIn(str(path), error.getvalue())
            self.assertFalse(json.loads(error.getvalue())["deletion_authorized"])


if __name__ == "__main__":
    unittest.main()
