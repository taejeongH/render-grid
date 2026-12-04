"""실전송 없이 고정 순서와 대응 차이, warmup 제외, v2 호환을 검사한다."""
import json
from pathlib import Path
import tempfile
import unittest
from compare_transfer_tiny import three_arm_sequence,three_arm_summary,schema_result
from transfer_measurement import record,write,row


class ThreeArmTest(unittest.TestCase):
    def test_fixed_order_unique_samples_and_warmups(self):
        sequence=three_arm_sequence()
        self.assertEqual(12,len(sequence));self.assertEqual(12,len(set(sequence)))
        self.assertEqual([(0,'HTTP_DISK'),(0,'S3_PUT'),(0,'S3_MULTIPART')],sequence[:3])
        self.assertEqual(['HTTP_DISK','S3_PUT','S3_MULTIPART','S3_PUT','S3_MULTIPART','HTTP_DISK','S3_MULTIPART','HTTP_DISK','S3_PUT'],[r for _,r in sequence[3:]])

    def test_summary_keeps_paired_values_and_excludes_warmup(self):
        values={'HTTP_DISK':[1,10,100],'S3_PUT':[10,11,102],'S3_MULTIPART':[20,30,140]}
        samples=[{'block':b,'route':r,'metrics':{'cost':999999 if b==0 else values[r][b-1]}} for b,r in three_arm_sequence()]
        result=three_arm_summary(samples)
        self.assertEqual([9,1,2],result['metrics']['cost']['B_MINUS_A']['values'])
        self.assertEqual(2,result['metrics']['cost']['B_MINUS_A']['median'])
        self.assertFalse(result['p95Computed']);self.assertEqual(3,result['warmupsExcluded'])
        with self.assertRaises(ValueError):three_arm_summary(samples[:-1])
        with self.assertRaises(ValueError):three_arm_summary(samples+[samples[-1]])

    def test_v2_multipart_warmup_missing_metrics_and_bad_identity(self):
        with tempfile.TemporaryDirectory() as folder:
            path=Path(folder)/'sample.json';result=record('a'*32,'b'*40,'c'*64,'d'*64,'S3_MULTIPART')
            result['warmup']=True
            result['environment']['sample']={'sampleId':'w0-S3_MULTIPART','block':0,'sequenceIndex':3,'serverCpuIntervalStartUtc':'2026-12-04T00:00:00+00:00','serverCpuIntervalEndUtc':'2026-12-04T00:00:01+00:00'}
            result['rows']=[row('SERVER','upload','wire_bytes')];write(result,path)
            self.assertIsNone(json.loads(path.read_text())['rows'][0]['value'])
            result['warmup']=False
            with self.assertRaises(ValueError):write(result,path)


if __name__=='__main__':unittest.main()
