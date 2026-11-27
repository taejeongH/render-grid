"""실제 Docker 없이 이번 run의 소유권 검사만 검증한다."""
import unittest
from verify_seaweedfs_integrity_149 import IMAGE, ISSUE, owned, validate_run


class SafetyTest(unittest.TestCase):
    def fixture(self):
        return {"Id": "owned", "Name": "/rendergrid-issue149-" + "a" * 32,
                "Config": {"Image": IMAGE, "Labels": {"io.rendergrid.issue": "149", "io.rendergrid.run": "a" * 32,
                "io.rendergrid.disposable": "true"}}, "Mounts": [{"Type": "tmpfs"}, {"Type": "bind"}]}

    def test_exact_resource_only(self):
        self.assertEqual("149", ISSUE)
        self.assertTrue(owned(self.fixture(), "owned", "a" * 32))
        self.assertFalse(owned(self.fixture(), "other", "a" * 32))
        self.assertFalse(owned(self.fixture(), "owned", "b" * 32))

    def test_other_issue_or_volume_refuses_cleanup(self):
        fixture = self.fixture(); fixture["Config"]["Labels"]["io.rendergrid.issue"] = "132"
        self.assertFalse(owned(fixture, "owned", "a" * 32))
        fixture = self.fixture(); fixture["Mounts"].append({"Type": "volume"})
        self.assertFalse(owned(fixture, "owned", "a" * 32))

    def test_image_or_name_mismatch_refuses_cleanup(self):
        fixture = self.fixture(); fixture["Config"]["Image"] = "untrusted"
        self.assertFalse(owned(fixture, "owned", "a" * 32))
        fixture = self.fixture(); fixture["Name"] = "/other"
        self.assertFalse(owned(fixture, "owned", "a" * 32))

    def test_path_traversal_and_reuse_shape(self):
        for run in ("../existing", "A" * 32, "short"):
            with self.assertRaises(ValueError): validate_run(run)
        validate_run("a" * 32)


if __name__ == "__main__":
    unittest.main()

