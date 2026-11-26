"""새 issue143 자원 확인만 대역으로 검증한다. 실제 자원은 만들지 않는다."""

import unittest
from pathlib import Path
from verify_shared_result_recovery import owned, prepare, identity_labels


class SafetyTest(unittest.TestCase):
    def test_created_identity_uses_same_issue_as_verification(self):
        labels = identity_labels("b" * 32)
        self.assertEqual("143", labels["io.rendergrid.issue"])
        info = {"Id": "new", "Config": {"Labels": labels}, "Mounts": [{"Type": "tmpfs", "Destination": "/var/lib/postgresql/data"}]}
        self.assertTrue(owned(info, "b" * 32, "new"))

    def test_id_run_issue_and_tmpfs_are_all_required(self):
        info = {"Id": "owned", "Config": {"Labels": {"io.rendergrid.issue": "143", "io.rendergrid.run": "a" * 32,
                "io.rendergrid.disposable": "true"}}, "Mounts": [{"Type": "tmpfs", "Destination": "/var/lib/postgresql/data"}]}
        self.assertTrue(owned(info, "a" * 32, "owned"))
        self.assertFalse(owned(info, "a" * 32, "other"))
        self.assertFalse(owned(info, "b" * 32, "owned"))
        info["Config"]["Labels"]["io.rendergrid.issue"] = "132"
        self.assertFalse(owned(info, "a" * 32, "owned"))

    def test_invalid_run_never_reads_source(self):
        for run in ("../outside", "bad", "A" * 32):
            with self.assertRaises(ValueError):
                prepare(run, Path("not-an-input"))


if __name__ == "__main__":
    unittest.main()
