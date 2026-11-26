"""기존 자원을 잘못 사용하는 것을 대역으로 검증하며 DB나 프로세스를 시작하지 않는다."""

import copy
from pathlib import Path
import unittest
from verify_shared_result_smoke import owned, prepare


class SafetyTest(unittest.TestCase):
    def test_exact_container_id_labels_and_tmpfs_are_required(self):
        info = {"Id": "owned", "Config": {"Labels": {"io.rendergrid.issue": "141", "io.rendergrid.run": "a" * 32,
                "io.rendergrid.disposable": "true"}}, "Mounts": [{"Type": "tmpfs", "Destination": "/var/lib/postgresql/data"}]}
        self.assertTrue(owned(info, "a" * 32, "owned"))
        self.assertFalse(owned(info, "b" * 32, "owned"))
        self.assertFalse(owned(info, "a" * 32, "other"))
        for kind in ("bind", "volume"):
            wrong = copy.deepcopy(info); wrong["Mounts"][0]["Type"] = kind
            self.assertFalse(owned(wrong, "a" * 32, "owned"))
        wrong = copy.deepcopy(info); wrong["Config"]["Labels"]["io.rendergrid.issue"] = "132"
        self.assertFalse(owned(wrong, "a" * 32, "owned"))

    def test_bad_run_id_cannot_read_source_or_make_root(self):
        for run in ("../outside", "A" * 32, "bad"):
            with self.assertRaises(ValueError):
                prepare(run, Path("not-an-input"))


if __name__ == "__main__":
    unittest.main()
