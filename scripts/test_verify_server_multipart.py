"""기존 자원을 정리 대상으로 선택하지 않는지 순수 대역으로 검사한다."""
import unittest
from verify_server_multipart import owned


class OwnershipTest(unittest.TestCase):
    def info(self):
        return {'Id':'new','Name':'/owned','Config':{'Labels':{'io.rendergrid.issue':'159','io.rendergrid.run':'run','io.rendergrid.disposable':'true'}},'Mounts':[]}

    def test_exact_owned_identity(self):
        self.assertTrue(owned(self.info(),'new','owned','run'))

    def test_other_id_run_or_issue_is_not_owned(self):
        self.assertFalse(owned(self.info(),'old','owned','run'))
        self.assertFalse(owned(self.info(),'new','owned','other'))
        info=self.info();info['Config']['Labels']['io.rendergrid.issue']='128'
        self.assertFalse(owned(info,'new','owned','run'))

    def test_named_volume_is_never_accepted(self):
        info=self.info();info['Mounts']=[{'Type':'volume'}]
        self.assertFalse(owned(info,'new','owned','run'))

    def test_existing_container_without_label_is_rejected(self):
        info=self.info();info['Config']['Labels']={}
        self.assertFalse(owned(info,'new','owned','run'))


if __name__=='__main__':unittest.main()
