"""실제 Docker/프로세스 없이 전용 자원 생성 실패와 소유권 불일치의 회수 경계를 검사한다."""

from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

import verify_file_ownership_boundaries as verify


class OwnershipHarnessTests(unittest.TestCase):
    def exercise(self, results, owner="a" * 64):
        with tempfile.TemporaryDirectory(prefix="rendergrid-133-harness-unit-") as temporary:
            output = io.StringIO()
            with patch.object(verify, "REPOSITORY", Path(temporary)), patch.object(verify.subprocess, "run", side_effect=results) as command, patch.object(verify.subprocess, "Popen") as process, patch.object(verify, "verified_container", return_value=owner), redirect_stdout(output):
                result = verify.main(["--run-id", "1" * 32, "--classpath-file", "not-read"])
                process.assert_not_called()
            return result, json.loads(output.getvalue()), command.call_args_list

    def test_existing_container_is_not_started_or_removed(self):
        result, report, calls = self.exercise([subprocess.CompletedProcess([], 0, stdout="existing-id", stderr="")])
        self.assertEqual(1, result)
        self.assertEqual(1, len(calls))
        self.assertNotIn("ownedContainerRemoved", report)

    def test_start_timeout_still_recovers_only_verified_run_resource(self):
        result, report, calls = self.exercise([
            subprocess.CompletedProcess([], 0, stdout="", stderr=""),
            subprocess.TimeoutExpired("synthetic-start", 1),
            subprocess.CompletedProcess([], 0, stdout="", stderr=""),
        ])
        self.assertEqual(1, result)
        self.assertTrue(report["ownedContainerRemoved"])
        self.assertEqual(["docker", "rm", "-f", "a" * 64], calls[-1].args[0])

    def test_container_id_mismatch_never_removes_other_id(self):
        result, report, calls = self.exercise([
            subprocess.CompletedProcess([], 0, stdout="", stderr=""),
            subprocess.CompletedProcess([], 0, stdout="b" * 64, stderr=""),
        ])
        self.assertEqual(1, result)
        self.assertFalse(report["ownedContainerRemoved"])
        self.assertEqual("OWNER_ID_MISMATCH", report["cleanupBlocked"])
        self.assertEqual(2, len(calls))


if __name__ == "__main__":
    unittest.main()
