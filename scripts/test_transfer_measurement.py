"""전송이나 서비스 없이 측정 실패 보존·actor 구분·스키마 호환 경계를 검증한다."""
import tempfile
from pathlib import Path
import unittest
from transfer_measurement import record,row,stage,write
from exr_measurement import new_record,validate_record


class TransferMeasurementTest(unittest.TestCase):
    def result(self):return record('a'*32,'b'*40,'c'*64,'d'*64,'S3_PUT')
    def test_zero_and_unknown(self):
        self.assertEqual('MEASURED',row('SERVER','upload','process_cpu_seconds',0)['status'])
        self.assertIsNone(row('STORAGE','upload','process_cpu_seconds')['value'])
    def test_failure_still_records_elapsed_and_sensor(self):
        result=self.result();ticks=iter([1000000,4000000])
        with self.assertRaises(TimeoutError):
            with stage(result,'upload',lambda s:[row('SERVER',s,'sampled_rss_peak_bytes',12)],lambda:next(ticks)):
                raise TimeoutError('대역 시간 초과')
        self.assertEqual('TimeoutError',result['failureType']);self.assertEqual(3,result['rows'][0]['value']);self.assertEqual(12,result['rows'][1]['value'])
    def test_primary_and_sensor_error_are_preserved(self):
        def sensor(_):raise OSError('대역 관측 실패')
        with self.assertRaises(BaseExceptionGroup) as caught:
            with stage(self.result(),'upload',sensor):raise TimeoutError()
        self.assertIsInstance(caught.exception.exceptions[0],TimeoutError)
        self.assertIsInstance(caught.exception.exceptions[1],OSError)
    def test_actor_and_units(self):
        with self.assertRaises(ValueError):row('ALL_JVM','upload','process_cpu_seconds',1)
        with self.assertRaises(ValueError):row('SERVER','upload','process_cpu_seconds',float('nan'))
    def test_v1_remains_v1(self):
        old=new_record('a'*32,'b'*40,'c'*64,'d'*64);validate_record(old);self.assertEqual(1,old['schemaVersion'])
    def test_json_csv_and_public_field_rejection(self):
        with tempfile.TemporaryDirectory() as directory:
            result=self.result();result['rows']=[row('CLIENT','upload','application_retries',0)]
            file=Path(directory)/'metrics.json';write(result,file)
            self.assertTrue(file.with_suffix('.csv').exists())
            result['signedUrl']='private'
            with self.assertRaises(ValueError):write(result,file)


if __name__=='__main__':unittest.main()
