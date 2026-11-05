"""새 사전 확인 승인이 기존 프로필을 약화하거나 실행 수를 늘리지 않는지 검증한다."""

import argparse
from pathlib import Path
import struct
import tempfile
import unittest
from unittest.mock import patch
import zlib

import measure_small_preflight as small
import measure_local as common


def png(size=128):
    def chunk(kind, data):
        return len(data).to_bytes(4, 'big') + kind + data + zlib.crc32(kind + data).to_bytes(4, 'big')
    return (b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', size, size, 8, 6, 0, 0, 0))
        + chunk(b'IDAT', zlib.compress((b'\0' + bytes(size * 4)) * size)) + chunk(b'IEND', b''))


class SmallPreflightTest(unittest.TestCase):
    def test_approval_keeps_policy_and_changes_only_two_input_dimensions(self):
        before = common.read(common.PROFILE)
        approval, actual = small.profile()
        self.assertEqual(actual['input'], {**before['input'], 'frames': 2, 'resolution': 128})
        self.assertEqual({k: v for k, v in actual.items() if k not in ('input', 'schedule', 'approval')},
            {k: v for k, v in before.items() if k not in ('input', 'schedule', 'approval')})
        self.assertEqual(approval['max_jobs'], 4)
        self.assertFalse(approval['main_execution_approved'])
        self.assertEqual(common.read(common.PROFILE), before)

    def test_expanded_scope_is_rejected(self):
        for key, value in [('max_jobs', 5), ('warmup_jobs', 1), ('main_execution_approved', True),
                           ('schedule', small.SCHEDULE + ['normal']), ('approval', '다른 승인')]:
            changed = common.read(small.PROFILE)
            changed[key] = value
            original = common.read
            with self.subTest(key=key), patch.object(common, 'read', side_effect=lambda path: changed if path == small.PROFILE else original(path)):
                with self.assertRaises(ValueError):
                    small.profile()

    def test_render_setting_change_is_rejected(self):
        changed = common.read(small.PROFILE)
        changed['input']['samples'] = 16
        original = common.read
        with patch.object(common, 'read', side_effect=lambda path: changed if path == small.PROFILE else original(path)):
            with self.assertRaises(ValueError):
                small.profile()

    def test_png_requires_expected_dimensions_crc_and_complete_end(self):
        small.verify_png(png())
        for payload in (png(256), png()[:-1], png() + b'x', png()[:40] + b'x' + png()[41:]):
            with self.subTest(length=len(payload)), self.assertRaises(ValueError):
                small.verify_png(payload)

    def test_archive_rejects_modified_payload(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'result.json').write_text('{}', encoding='utf-8')
            (root / '.env').write_text('비밀', encoding='utf-8')
            common.archive(root)
            self.assertEqual(small.verify_archive(root), 1)
            with (root / 'raw.tar.gz').open('ab') as stream:
                stream.write(b'x')
            with self.assertRaises(ValueError):
                small.verify_archive(root)

    def test_first_failure_stops_later_jobs_and_preserves_archive(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'shared-input').mkdir()
            (root / 'shared-input/input.zip').write_bytes(b'input')
            _, selected = small.profile()
            common.write(root / 'plan.json', {'approval': small.APPROVAL, 'profile': selected, 'max_jobs': 4,
                'main_execution_approved': False, 'source_sha': 'fixed', 'images': {},
                'input_sha256': common.digest(root / 'shared-input/input.zip')})
            with patch.object(common, 'command', side_effect=lambda *args, **kwargs: 'fixed' if args[-1] == 'HEAD' else ''), \
                    patch.object(small, 'SmallPilot') as pilot_type:
                pilot = pilot_type.return_value
                pilot.project = 'rendergrid-small54-20261105120000-abcd'
                pilot.cleanup_errors = []
                pilot.run_one.side_effect = ValueError('의도한 실패')
                with self.assertRaisesRegex(ValueError, '의도한 실패'):
                    small.run(argparse.Namespace(root=root))
                pilot.run_one.assert_called_once_with(1, 'normal')
                pilot.cleanup.assert_called_once()
                self.assertEqual(common.read(root / 'session/session.json')['status'], 'failed')
                self.assertTrue(common.read(root / 'session/verification.json')['archive_verified'])

    def test_completed_job_without_required_fault_stops_next_condition(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'shared-input').mkdir()
            (root / 'shared-input/input.zip').write_bytes(b'input')
            _, selected = small.profile()
            common.write(root / 'plan.json', {'approval': small.APPROVAL, 'profile': selected, 'max_jobs': 4,
                'main_execution_approved': False, 'source_sha': 'fixed', 'images': {},
                'input_sha256': common.digest(root / 'shared-input/input.zip')})
            def completed_without_fault(index, condition):
                run = root / 'session/runs' / f'{index:02d}-{condition}'
                run.mkdir(parents=True)
                common.write(run / 'result.json', {'index': index, 'condition': condition,
                    'job_id': index, 'outcome': 'completed', 'fault': None})
            with patch.object(common, 'command', side_effect=lambda *args, **kwargs: 'fixed' if args[-1] == 'HEAD' else ''), \
                    patch.object(small, 'SmallPilot') as pilot_type:
                pilot = pilot_type.return_value
                pilot.project = 'rendergrid-small54-20261105120000-abcd'
                pilot.cleanup_errors = []
                pilot.run_one.side_effect = completed_without_fault
                with self.assertRaisesRegex(ValueError, '장애 주입이 성립하지 않았습니다'):
                    small.run(argparse.Namespace(root=root))
                self.assertEqual(pilot.run_one.call_count, 2)
                self.assertFalse(common.read(root / 'session/runs/02-worker_kill/condition-check.json')['fault_injected'])
                self.assertEqual(common.read(root / 'session/session.json')['status'], 'failed')


if __name__ == '__main__':
    unittest.main()
