"""Reader 검증 도구의 자원 식별과 SeaweedFS 인자를 실행 없이 확인한다."""
import unittest
from scripts.verify_s3_reader import owned, SEAWEED_ARGS

class ReaderRunnerTest(unittest.TestCase):
    def test_cleanup_requires_exact_identity_and_ownership_without_volumes(self):
        info={'Id':'id','Name':'/name','Config':{'Labels':{'io.rendergrid.run':'run','io.rendergrid.issue':'159','io.rendergrid.disposable':'true'}},'Mounts':[]}
        self.assertTrue(owned(info,'id','name','run'))
        self.assertFalse(owned(info,'other','name','run'))
        self.assertFalse(owned(info,'id','name','other'))
        info['Mounts']=[{'Type':'volume'}]
        self.assertFalse(owned(info,'id','name','run'))
    def test_dotted_values_are_complete_individual_arguments(self):
        self.assertIn('-ip=127.0.0.1',SEAWEED_ARGS)
        self.assertIn('-s3.config=/config/s3.json',SEAWEED_ARGS)
        self.assertIn('-volume.max=2',SEAWEED_ARGS)

if __name__ == '__main__': unittest.main()
