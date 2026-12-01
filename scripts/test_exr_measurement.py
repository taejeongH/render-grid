"""실제 Blender·DB·저장소 없이 공개 기록과 소유 루트의 음성 경계를 검증한다."""
import copy
import json
from pathlib import Path
import struct
import tempfile
import unittest

from exr_measurement import new_record, measure, write_record, validate_record, inspect_exr, digest
from prepare_exr_measurement import owned_root, generated_bytes, run_child
from unittest.mock import Mock, patch


class MeasurementTest(unittest.TestCase):
    def record(self):return new_record('a'*32,'b'*40,'c'*64,'d'*64)
    def test_initial_unmeasured_is_not_zero(self):
        record=self.record();validate_record(record)
        self.assertEqual(72,len(record['rows']))
        self.assertTrue(all(row['value'] is None for row in record['rows']))
    def test_measured_zero_is_distinct(self):
        record=self.record();measure(record,'transfer','actual_body_bytes',0);validate_record(record)
        self.assertEqual(1,sum(r['status']=='MEASURED' for r in record['rows']))
    def test_bad_numeric(self):
        for value in [True,-1,float('nan'),float('inf'),'10']:
            with self.assertRaises(ValueError):measure(self.record(),'transfer','elapsed_ms',value)
    def test_unknown_or_secret_fields(self):
        record=self.record();record['url']='not-allowed'
        with self.assertRaises(ValueError):validate_record(record)
        record=self.record();record['rows'][0]['reason']='private-path'
        with self.assertRaises(ValueError):validate_record(record)
    def test_schema_duplicate_missing_or_unit(self):
        for mode in ['duplicate','missing','unit']:
            record=self.record()
            if mode=='duplicate':record['rows'][1]=copy.deepcopy(record['rows'][0])
            elif mode=='missing':record['rows'].pop()
            else:record['rows'][0]['unit']='seconds'
            with self.assertRaises(ValueError):validate_record(record)
    def test_write_json_csv_same_rows(self):
        with tempfile.TemporaryDirectory() as folder:
            record=self.record();write_record(record,folder)
            root=Path(folder)
            self.assertEqual(record,json.loads((root/'measurement.json').read_text()))
            self.assertEqual(73,len((root/'measurement.csv').read_text().splitlines()))
    def test_bad_identifier(self):
        with self.assertRaises(ValueError):new_record('../root','b'*40,'c'*64,'d'*64)
    def test_owned_fresh_root(self):
        with tempfile.TemporaryDirectory() as folder:
            parent=Path(folder).resolve();root=owned_root(parent,'a'*32);root.mkdir()
            with self.assertRaises(ValueError):owned_root(parent,'a'*32)
            with self.assertRaises(ValueError):owned_root(Path('relative'),'a'*32)
            with self.assertRaises(ValueError):owned_root(parent,'../bad')
    def test_own_bytes_and_hash(self):
        with tempfile.TemporaryDirectory() as folder:
            path=Path(folder);(path/'input').write_bytes(b'abc')
            self.assertEqual(3,generated_bytes(path));self.assertEqual(64,len(digest(path/'input')))
    def test_exr_header_channels(self):
        def attr(name,kind,data):return name.encode()+b'\0'+kind.encode()+b'\0'+struct.pack('<I',len(data))+data
        data=b'Fixture.Energy.V\0'+struct.pack('<iB3xii',2,0,1,1)+b'\0'
        body=struct.pack('<II',20000630,2)+attr('channels','chlist',data)+attr('compression','compression',b'\3')+attr('dataWindow','box2i',struct.pack('<iiii',0,0,31,31))+b'\0'
        with tempfile.TemporaryDirectory() as folder:
            path=Path(folder)/'header.exr';path.write_bytes(body)
            result=inspect_exr(path)
            self.assertEqual('FLOAT',result['channels'][0]['pixelType']);self.assertEqual(3,result['compressionCode'])
            path.write_bytes(body[:12])
            with self.assertRaises(ValueError):inspect_exr(path)
    def test_multiple_headers_are_observed(self):
        def attr(name,kind,data):return name.encode()+b'\0'+kind.encode()+b'\0'+struct.pack('<I',len(data))+data
        def header(name):
            channels=name.encode()+b'\0'+struct.pack('<iB3xii',2,0,1,1)+b'\0'
            return attr('channels','chlist',channels)+attr('compression','compression',b'\3')+attr('dataWindow','box2i',struct.pack('<iiii',0,0,31,31))+b'\0'
        with tempfile.TemporaryDirectory() as folder:
            path=Path(folder)/'multi.exr';path.write_bytes(struct.pack('<II',20000630,0x1002)+header('Combined.R')+header('Energy.X')+b'\0')
            self.assertEqual(2,len(inspect_exr(path)['parts']))
    def test_child_timeout_keeps_stage_and_owned_scope(self):
        with tempfile.TemporaryDirectory() as folder:
            scope=Mock();process=Mock();process.poll.return_value=None
            scope.spawn.return_value=(process,{'pid':123})
            record=self.record()
            with patch('prepare_exr_measurement.time.monotonic',return_value=100):
                with self.assertRaises(TimeoutError):run_child(scope,Path(folder),'fake',['fake'],1,0,record,'generation')
            self.assertTrue(any(r['metric']=='timeout_count' and r['value']==1 for r in record['rows']))
            # 종료는 소유 scope의 finally 책임이며 임의 PID 종료를 호출하지 않는다.
            process.kill.assert_not_called()


if __name__=='__main__':unittest.main()
