"""DISK 전용 진단이 S3 결과를 파일 경로로 해석하지 않는지 순수 대역으로 확인한다."""
import unittest
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from scripts import audit_mvp, export_central_recovery_evidence, compare_result_recovery

class DiskOutputAuditGuardsTest(unittest.TestCase):
    def test_legacy_disk_and_explicit_disk_are_preserved(self):
        for module in (audit_mvp, export_central_recovery_evidence, compare_result_recovery):
            with self.subTest(module=module.__name__):
                module.require_disk_outputs([{'storage_path': 'attempt-results/1/result'}, {'storage_backend': 'DISK', 'storage_path': 'result'}])
    def test_s3_unknown_and_missing_paths_fail_before_file_access(self):
        for module in (audit_mvp, export_central_recovery_evidence, compare_result_recovery):
            for row in ({'storage_backend': 'S3', 'storage_path': None}, {'storage_backend': 'S3', 'storage_path': 'key'}, {'storage_path': None}):
                with self.subTest(module=module.__name__, row=row):
                    with self.assertRaises(ValueError): module.require_disk_outputs([row])

if __name__ == '__main__': unittest.main()
