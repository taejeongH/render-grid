"""Docker와 실전송 없이 새 자원 소유권과 실패 관측 projection을 확인한다."""
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
from compare_transfer_tiny import owned,schema_result,checked_classpath,completion_status


class CompareTinyTest(unittest.TestCase):
    def test_cleanup_only_failure_is_not_reported_pass(self):
        self.assertEqual({'status':'FAIL','cleanupFailureTypes':['OSError']},completion_status([OSError()],0))
        self.assertEqual({'status':'FAIL','cleanupFailureTypes':[]},completion_status([RuntimeError()],1))
    def test_missing_jar_blocks_before_resource_creation(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);cp=root/'cp.txt';cp.write_text(str(root/'missing.jar'))
            with self.assertRaises(ValueError):checked_classpath(cp)
    def test_validator_class_is_required(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);jar=root/'output-validation-test.jar';cp=root/'cp.txt';cp.write_text(str(jar))
            with zipfile.ZipFile(jar,'w') as archive:archive.writestr('different.class',b'fixture')
            with self.assertRaises(ValueError):checked_classpath(cp)
            with zipfile.ZipFile(jar,'w') as archive:archive.writestr('io/rendergrid/validation/InvalidOutputFormatException.class',b'fixture')
            self.assertEqual(str(jar),checked_classpath(cp))
    def test_owned_resource_requires_id_name_labels_and_no_volume(self):
        info={'Id':'ours','Name':'/tiny','Config':{'Labels':{'io.rendergrid.issue':'134','io.rendergrid.run':'r','io.rendergrid.disposable':'true'}},'Mounts':[{'Type':'tmpfs'}]}
        self.assertTrue(owned(info,'ours','tiny','r'))
        self.assertFalse(owned(info,'other','tiny','r'))
        self.assertFalse(owned(info,'ours','tiny','other'))
        info['Mounts']=[{'Type':'volume'}];self.assertFalse(owned(info,'ours','tiny','r'))
    def test_failure_observations_do_not_invent_upload_bytes(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);(root/'config.json').write_text('{}');(root/'input-manifest.json').write_text('{}')
            raw={'outcome':'FAIL','failureType':'HttpTimeoutException','lastStage':'upload','rows':[{'stage':'upload','elapsedMs':5001,'clientCpuSeconds':.1,'clientHeapUsedAtEnd':20}]}
            observed={'SERVER':{'cpuSeconds':.2,'rssPeakBytes':40},'CLIENT':{'cpuSeconds':.1,'rssPeakBytes':30},'elapsedMs':5010}
            result=schema_result('a'*32,'b'*40,root,'S3_PUT',raw,observed)
            self.assertEqual('HttpTimeoutException',result['failureType'])
            payload=[r for r in result['rows'] if r['metric']=='successful_payload_bytes' and r['actor']=='CLIENT' and r['stage']=='upload'][0]
            self.assertIsNone(payload['value'])
            self.assertTrue(any(r['actor']=='SERVER' and r['value']==40 for r in result['rows']))
            self.assertTrue(any(r['stage']=='upload' and r['value']==5001 for r in result['rows']))
    def test_success_payload_is_not_wire_bytes(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);(root/'config.json').write_text('{}');(root/'input-manifest.json').write_text('{}')
            observed={'SERVER':{'cpuSeconds':0,'rssPeakBytes':1},'CLIENT':{'cpuSeconds':0,'rssPeakBytes':1},'elapsedMs':1}
            result=schema_result('a'*32,'b'*40,root,'HTTP_DISK',{'outcome':'PASS','successfulUploadPayloadBytes':13251},observed)
            self.assertTrue(any(r['metric']=='successful_payload_bytes' and r['value']==13251 for r in result['rows']))
            self.assertTrue(all(r['value'] is None for r in result['rows'] if r['metric']=='wire_bytes'))


if __name__=='__main__':unittest.main()
