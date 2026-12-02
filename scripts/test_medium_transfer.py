"""실제 서비스 없이 고정 프로필·교차 순서·컨테이너 센서와 v2 표본 식별을 검사한다."""
import csv
from pathlib import Path
import tempfile
import unittest
from exr_measurement import fixture_settings
from compare_transfer_tiny import paired_sequence,paired_summary,parse_container_counters,schema_result
from transfer_measurement import record,row,write


class MediumTransferTest(unittest.TestCase):
    def test_fixed_profile_and_raw_bound(self):
        tiny=fixture_settings('tiny');medium=fixture_settings('medium')
        self.assertEqual('ZIP',tiny['compression']);self.assertEqual(['32'],medium['depths'])
        self.assertEqual(512,medium['resolution']);self.assertEqual('NONE',medium['compression'])
        self.assertLess(512*512*13*4,16*1024**2)
        with self.assertRaises(ValueError):fixture_settings('large')
    def test_predeclared_three_blocks(self):
        self.assertEqual([(1,'HTTP_DISK'),(1,'S3_PUT'),(2,'S3_PUT'),(2,'HTTP_DISK'),(3,'HTTP_DISK'),(3,'S3_PUT')],paired_sequence(3))
        with self.assertRaises(ValueError):paired_sequence(5)
    def test_paired_median_is_not_difference_of_medians(self):
        samples=[{'block':b,'route':r,'metrics':{'uploadMs':v}} for b,r,v in [(1,'HTTP_DISK',1),(1,'S3_PUT',10),(2,'HTTP_DISK',10),(2,'S3_PUT',11),(3,'HTTP_DISK',100),(3,'S3_PUT',102)]]
        result=paired_summary(samples)
        self.assertEqual(2,result['metrics']['uploadMs']['pairedS3MinusHttp']['median'])
        self.assertFalse(result['p95Computed'])
        with self.assertRaises(ValueError):paired_summary(samples[:-1])
    def test_container_counter_units_and_missing(self):
        self.assertEqual({'cpuSeconds':1.25,'memoryCurrentBytes':4096},parse_container_counters('usage_usec 1250000\nuser_usec 500000\nmemory_current 4096'))
        with self.assertRaises(ValueError):parse_container_counters('memory_current 40')
    def test_v2_sample_json_csv_and_old_shape(self):
        with tempfile.TemporaryDirectory() as folder:
            p=Path(folder)/'m.json';r=record('a'*32,'b'*40,'c'*64,'d'*64,'S3_PUT')
            r['rows']=[row('STORAGE','route_total','container_memory_current_bytes',4096)]
            write(r,p)
            r['environment']['sample']={'sampleId':'b2-S3_PUT','block':2,'sequenceIndex':3,'serverCpuIntervalStartUtc':'2026-12-02T00:00:00+00:00','serverCpuIntervalEndUtc':'2026-12-02T00:00:01+00:00'}
            write(r,p)
            with p.with_suffix('.csv').open(newline='') as stream:self.assertEqual('b2-S3_PUT',next(csv.DictReader(stream))['sampleId'])
            r['environment']['sample']['sampleId']='private/url'
            with self.assertRaises(ValueError):write(r,p)
    def test_container_cpu_separate_from_process_rss(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);(root/'config.json').write_text('{}');(root/'input-manifest.json').write_text('{}')
            observed={'SERVER':{'cpuSeconds':.1,'rssPeakBytes':2},'CLIENT':{'cpuSeconds':.2,'rssPeakBytes':3},'elapsedMs':5,
                'storageBefore':{'cpuSeconds':1.,'memoryCurrentBytes':40},'storageAfter':{'cpuSeconds':1.5,'memoryCurrentBytes':60}}
            r=schema_result('a'*32,'b'*40,root,'HTTP_DISK',{'outcome':'PASS'},observed)
            self.assertTrue(any(x['metric']=='container_cpu_seconds' and x['value']==.5 for x in r['rows']))
            self.assertTrue(all(x['value'] is None for x in r['rows'] if x['actor']=='STORAGE' and x['metric']=='sampled_rss_peak_bytes'))


if __name__=='__main__':unittest.main()
