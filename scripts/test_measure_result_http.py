"""기존 컨테이너와 입력을 잘못 사용하는 것을 대역으로 차단한다. DB는 기동하지 않는다."""

import copy
import tempfile
from pathlib import Path
import unittest

from measure_result_http import copy_owned_inputs, owned_container


class HttpSafetyTest(unittest.TestCase):
    def test_container_requires_exact_id_labels_and_only_tmpfs(self):
        run = "a" * 32
        info = {"Id": "owned", "Config": {"Labels": {"io.rendergrid.issue": "134", "io.rendergrid.run": run,
                "io.rendergrid.disposable": "true"}}, "Mounts": [{"Type": "tmpfs", "Destination": "/var/lib/postgresql/data"}]}
        self.assertTrue(owned_container(info, run, "owned"))
        self.assertFalse(owned_container(info, run, "other"))
        self.assertFalse(owned_container(info, "b" * 32, "owned"))
        for changed in ({"io.rendergrid.issue": "128"}, {"io.rendergrid.disposable": "false"}):
            invalid = copy.deepcopy(info)
            invalid["Config"]["Labels"].update(changed)
            self.assertFalse(owned_container(invalid, run, "owned"))
        for mount in ({"Type": "bind", "Destination": "/var/lib/postgresql/data"},
                      {"Type": "volume", "Destination": "/var/lib/postgresql/data"},
                      {"Type": "tmpfs", "Destination": "/other"}):
            invalid = copy.deepcopy(info)
            invalid["Mounts"] = [mount]
            self.assertFalse(owned_container(invalid, run, "owned"))

    def test_unapproved_source_run_is_not_read(self):
        with tempfile.TemporaryDirectory() as temporary:
            for source in ("../elsewhere", "A" * 32, "bad", "b" * 32):
                with self.assertRaises(ValueError):
                    copy_owned_inputs(Path(temporary), source)
            self.assertEqual([], list(Path(temporary).iterdir()))


if __name__ == "__main__":
    unittest.main()
