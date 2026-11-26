"""측정 루트와 유한 예산만 작은 대역으로 검증하며 실제 프로세스는 기동하지 않는다."""

from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import measure_result_storage as measure
from summarize_result_storage import summarize


class SafetyTest(unittest.TestCase):
    def test_summary_separates_concurrency_and_reports_variation(self):
        rows = [{"input": "fixture.png", "concurrency": concurrency, "operation": "stage", "elapsedMs": value}
                for concurrency, value in ((1, 3), (1, 1), (1, 2), (2, 9), (2, 7))]
        summary = summarize(rows)
        self.assertEqual((3, 2, 1, 3), tuple(summary[0][field] for field in ("n", "medianMs", "minMs", "maxMs")))
        self.assertEqual((2, 8), tuple(summary[1][field] for field in ("n", "medianMs")))

    def test_summary_rejects_invalid_measurements(self):
        with self.assertRaises(ValueError):
            summarize([{"input": "fixture", "concurrency": 1, "operation": "stage", "elapsedMs": -1}])

    def test_new_root_is_exclusive_and_marked(self):
        with tempfile.TemporaryDirectory() as temporary:
            repository = Path(temporary)
            with patch.object(measure.shutil, "disk_usage", return_value=Mock(free=10 * 1024**3)):
                root = measure.new_root(repository, "a" * 32)
                self.assertEqual("a" * 32, (root / ".issue134-owned").read_text())
                with self.assertRaises(ValueError):
                    measure.new_root(repository, "a" * 32)

    def test_bad_id_and_low_space_do_not_create_run(self):
        with tempfile.TemporaryDirectory() as temporary:
            repository = Path(temporary)
            for value in ("../bad", "A" * 32, "short"):
                with self.assertRaises(ValueError):
                    measure.new_root(repository, value)
            with patch.object(measure.shutil, "disk_usage", return_value=Mock(free=1024)):
                with self.assertRaises(ValueError):
                    measure.new_root(repository, "a" * 32)
            self.assertEqual([], list(repository.iterdir()))

    def test_link_parent_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            with patch.object(Path, "is_junction", return_value=True):
                with self.assertRaises(ValueError):
                    measure.new_root(Path(temporary), "a" * 32)

    def test_generated_bytes_count_only_new_fixture(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "one").write_bytes(b"123")
            (root / "child").mkdir()
            (root / "child/two").write_bytes(b"45")
            self.assertEqual(5, measure.generated_bytes(root))

    def test_timeout_kills_only_returned_process_and_waits(self):
        with tempfile.TemporaryDirectory() as temporary:
            child = Mock()
            child.poll.side_effect = [None, None]
            with patch.object(measure.subprocess, "Popen", return_value=child):
                with self.assertRaises(TimeoutError):
                    measure.run_owned(["fixture"], Path(temporary), "test", 0, 1, 10)
            child.kill.assert_called_once()
            child.wait.assert_called_once_with(timeout=10)

    def test_rss_failure_is_not_hidden_and_child_is_stopped(self):
        with tempfile.TemporaryDirectory() as temporary:
            child = Mock()
            child.poll.side_effect = [None, None]
            with patch.object(measure.subprocess, "Popen", return_value=child), patch.object(measure, "rss_bytes", side_effect=PermissionError()):
                with self.assertRaises(PermissionError):
                    measure.run_owned(["fixture"], Path(temporary), "test", float("inf"), 1, 10)
            child.kill.assert_called_once()
            child.wait.assert_called_once()


if __name__ == "__main__":
    unittest.main()
