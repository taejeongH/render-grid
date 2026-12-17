"""main 기반 Worker S3 runner의 자원 소유권과 문자열 인자를 실행 없이 확인한다."""
import sys
from pathlib import Path
import unittest
import tempfile
sys.path.insert(0,str(Path(__file__).resolve().parent))
from verify_worker_s3 import CANDIDATE_RESTART, candidate_restart_enabled, owned, SEAWEED_ARGS, run_root
class WorkerS3RunnerTest(unittest.TestCase):
    def test_only_exact_owned_disposable_resource_without_volume_can_be_removed(self):
        info={'Id':'id','Name':'/owned','Config':{'Labels':{'io.rendergrid.issue':'159','io.rendergrid.run':'run','io.rendergrid.disposable':'true'}},'Mounts':[]}
        self.assertTrue(owned(info,'id','owned','run'))
        self.assertFalse(owned(info,'id','owned','other'))
        self.assertFalse(owned(info,'other','owned','run'))
        self.assertFalse(owned(info,'id','owned','run','210'))
        info['Config']['Labels']['io.rendergrid.issue']='210'
        self.assertTrue(owned(info,'id','owned','run','210'))
        self.assertFalse(owned(info,'id','owned','run'))
        info['Config']['Labels']['io.rendergrid.issue']='159'
        info['Mounts']=[{'Type':'volume'}];self.assertFalse(owned(info,'id','owned','run'))
    def test_candidate_restart_is_exclusive_and_opt_in(self):
        for key in ("TEST_WORKER_MULTIPART_RESTART", "TEST_WORKER_MULTIPART_PART_RESTART",
                    "TEST_WORKER_MULTIPART_STATUS_RECOVERY", "TEST_WORKER_CANDIDATE_RACE",
                    "TEST_WORKER_COMPETING_CANDIDATES", "WORKER_S3_RESTART_TEST"):
            self.assertFalse(candidate_restart_enabled({key: "true"}))
            with self.assertRaises(ValueError):
                candidate_restart_enabled({key: "true", CANDIDATE_RESTART: "true"})
        self.assertFalse(candidate_restart_enabled({}))
        self.assertTrue(candidate_restart_enabled({CANDIDATE_RESTART: "true"}))

    def test_candidate_scenario_selection(self):
        for scenario in ("DIRECT", "RESTART", "RECONNECT"):
            self.assertTrue(candidate_restart_enabled({
                CANDIDATE_RESTART: "true", "TEST_WORKER_CANDIDATE_SCENARIO": scenario}))
        with self.assertRaises(ValueError):
            candidate_restart_enabled({CANDIDATE_RESTART: "true", "TEST_WORKER_CANDIDATE_SCENARIO": "UNKNOWN"})

    def test_dotted_arguments_are_preserved_as_single_strings(self):
        self.assertIn('-ip=127.0.0.1',SEAWEED_ARGS)
        self.assertIn('-s3.config=/config/s3.json',SEAWEED_ARGS)
        self.assertIn('-volume.max=2',SEAWEED_ARGS)
    def test_short_root_requires_fresh_exact_uuid_leaf(self):
        run='a'*32
        with tempfile.TemporaryDirectory() as parent:
            root=Path(parent)/('worker-s3-'+run)
            self.assertEqual(root,run_root(run,str(root)))
            self.assertFalse(root.exists())
            root.mkdir()
            with self.assertRaises(ValueError):run_root(run,str(root))
            with self.assertRaises(ValueError):run_root(run,str(Path(parent)/'other'))
            with self.assertRaises(ValueError):run_root(run,'worker-s3-'+run)
    def test_traversal_and_missing_parent_are_rejected(self):
        run='b'*32
        with tempfile.TemporaryDirectory() as parent:
            with self.assertRaises(ValueError):run_root(run,str(Path(parent)/'..'/('worker-s3-'+run)))
            with self.assertRaises(ValueError):run_root(run,str(Path(parent)/'missing'/('worker-s3-'+run)))
if __name__=='__main__':unittest.main()
