"""본 측정의 고정 실행 수와 원본 검증 선행 조건을 환경 변경 없이 검증한다."""

from collections import Counter
import copy
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch
import zlib

import measure_baseline as baseline


def png(resolution=256):
    def chunk(kind, data):
        return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind + data))
    header = struct.pack('>IIBBBBB', resolution, resolution, 8, 6, 0, 0, 0)
    pixels = (b'\0' + b'\0' * resolution * 4) * resolution
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', header) + chunk(b'IDAT', zlib.compress(pixels)) + chunk(b'IEND', b'')


class BaselineTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)

    def tearDown(self):
        self.temporary.cleanup()

    def test_plan_fixes_forty_main_jobs_and_five_separate_warmups(self):
        plan, base = baseline.profiles()
        counts = Counter(condition for session in plan['sessions'] for condition in session)
        self.assertEqual({'warmup': 5, **{condition: 10 for condition in baseline.CONDITIONS}}, dict(counts))
        self.assertTrue(all(session[0] == 'warmup' and len(session) == 9 for session in plan['sessions']))
        self.assertEqual(3600, base['limits']['session_seconds'])
        self.assertEqual(20 * baseline.common.GIB, base['limits']['min_free_bytes'])

    def test_changed_order_and_lower_limits_are_rejected(self):
        original_read = baseline.common.read
        plan, base = baseline.profiles()
        changed = copy.deepcopy(plan)
        changed['sessions'][0][1:3] = changed['sessions'][0][2:0:-1]
        with patch.object(baseline.common, 'read', side_effect=lambda path: changed if path == baseline.PROFILE else original_read(path)):
            with self.assertRaisesRegex(ValueError, '고정 순서'):
                baseline.profiles()
        changed_base = copy.deepcopy(base)
        changed_base['limits']['min_free_bytes'] -= 1
        with patch.object(baseline.common, 'read', side_effect=lambda path: changed_base if path == baseline.common.PROFILE else original_read(path)):
            with self.assertRaisesRegex(ValueError, '중단 상한'):
                baseline.profiles()

    def test_png_crc_dimensions_and_truncation(self):
        payload = png()
        baseline.validate_png(payload, 256)
        with self.assertRaisesRegex(ValueError, '크기'):
            baseline.validate_png(png(128), 256)
        damaged = bytearray(payload)
        damaged[45] ^= 1
        with self.assertRaises(ValueError):
            baseline.validate_png(bytes(damaged), 256)
        with self.assertRaises(ValueError):
            baseline.validate_png(payload[:-5], 256)

    def test_archive_must_match_original_and_excludes_secret(self):
        (self.root / '.env').write_text('DO_NOT_PUBLISH')
        baseline.common.write(self.root / 'result.json', {'outcome': 'failed'})
        baseline.common.archive(self.root)
        self.assertEqual(1, baseline.verify_archive(self.root))
        (self.root / 'raw.tar.gz').write_bytes(b'corrupt')
        with self.assertRaisesRegex(ValueError, '압축본 해시'):
            baseline.verify_archive(self.root)

    def test_first_failure_does_not_fill_samples_or_start_next_session(self):
        with patch.object(sys, 'argv', ['tool', 'run', '--root', str(self.root)]), \
                patch.object(baseline, 'run_session', side_effect=RuntimeError('실패 표본 보존')) as run:
            with self.assertRaisesRegex(RuntimeError, '실패 표본'):
                baseline.main()
        run.assert_called_once_with(self.root.resolve(), 1)

    def test_deletion_requires_verified_archive_and_own_project(self):
        _, profile = baseline.profiles()
        pilot = baseline.BaselinePilot(self.root, [], profile, self.root, 'test-image')
        baseline.common.write(self.root / 'verification.json', {'archive_verified': False})
        with patch.object(baseline.common, 'command') as command:
            with self.assertRaisesRegex(ValueError, '원본 검증'):
                pilot.remove_verified_resources()
            pilot.project = 'render-grid'
            with self.assertRaisesRegex(ValueError, '전용 프로젝트'):
                pilot.remove_verified_resources()
        command.assert_not_called()

    def test_aggregate_raw_budget_reserves_archive_space(self):
        _, profile = baseline.profiles()
        pilot = baseline.BaselinePilot(self.root, [], profile, self.root, 'test-image')
        with patch.object(baseline.common, 'capacity_report', return_value={'ok': True}), \
                patch.object(baseline.common, 'tree_bytes', return_value=3 * baseline.common.GIB):
            with self.assertRaisesRegex(ValueError, '전체 본 측정 자료 상한'):
                pilot.check_budget()

    def test_failed_session_is_archived_without_deleting_unverified_runtime(self):
        plan, profile = baseline.profiles()
        profile['idle_seconds'] = 0
        baseline.common.write(self.root / 'plan.json', {'source_sha': 'source', 'base_profile': profile,
            'sessions': plan['sessions'], 'approval': plan['approval'], 'storage_paths': []})
        baseline.common.write(self.root / 'build.json', {'image_prefix': 'test-image', 'images': {'server': 'image-id'}})
        def command(*args, **kwargs):
            if args[0] == 'git':
                return '' if args[-1] == '--porcelain' else 'source'
            return 'image-id'
        with patch.object(baseline.common, 'command', side_effect=command), \
                patch.object(baseline.BaselinePilot, 'setup'), patch.object(baseline.BaselinePilot, 'fixture'), \
                patch.object(baseline.BaselinePilot, 'collect'), patch.object(baseline.BaselinePilot, 'cleanup') as cleanup, \
                patch.object(baseline.BaselinePilot, 'run_one', side_effect=RuntimeError('실행 실패')) as run, \
                patch.object(baseline.BaselinePilot, 'remove_verified_resources') as remove:
            with self.assertRaisesRegex(RuntimeError, '실행 실패'):
                baseline.run_session(self.root, 1)
        run.assert_called_once_with(1, 'warmup')
        cleanup.assert_called_once()
        remove.assert_not_called()
        directory = self.root / 'session-01'
        self.assertEqual('failed', baseline.common.read(directory / 'session.json')['status'])
        self.assertTrue(baseline.common.read(directory / 'verification.json')['archive_verified'])


if __name__ == '__main__':
    unittest.main()
