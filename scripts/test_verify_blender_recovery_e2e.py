"""실제 프로세스 없이 #128 하네스의 이벤트 및 경로 보호를 검증한다."""
import json
from pathlib import Path
import tempfile
import time
import unittest
from verify_blender_recovery_e2e import Run, owned_root, require, parse_budget, render_events
import argparse
import os
from windows_e2e_scope import WindowsScope


class HarnessTests(unittest.TestCase):
    def test_event_payload_name_does_not_collide_with_event_name(self):
        with tempfile.TemporaryDirectory() as directory:
            run = Run.__new__(Run)
            run.root = Path(directory); run.started = time.monotonic(); run.events = []
            run.event('process_started', name='server', pid=123)
            recorded = json.loads((run.root / 'timeline.jsonl').read_text(encoding='utf-8'))
            self.assertEqual('process_started', recorded['event'])
            self.assertEqual('server', recorded['name'])

    def test_refuses_outside_or_existing_root(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaises(ValueError): owned_root(Path(directory))

    def test_budget_rejects_invalid_values_before_execution(self):
        for value in ('0', '301', '-1', 'x'):
            with self.assertRaises(argparse.ArgumentTypeError): parse_budget(value)
        self.assertEqual(260, parse_budget('260'))

    @unittest.skipUnless(os.name == 'nt', 'Windows 파일 공유 계약 검증')
    def test_shared_observer_does_not_prevent_deletion(self):
        scope = WindowsScope()
        try:
            with tempfile.TemporaryDirectory() as directory:
                file = Path(directory) / 'submission.json'; file.write_text('{}', encoding='utf-8')
                handle = scope.open_shared(file)
                try:
                    file.unlink()
                    self.assertFalse(file.exists())
                finally: scope.kernel.CloseHandle(handle)
        finally: scope.close()

    def test_render_event_uses_existing_test_marker(self):
        self.assertEqual(['render_begin'], render_events('noise\nRG_PERF {"event":"render_begin"}\nRG_PERF {'))

    def test_require_is_not_removed_by_optimized_python(self):
        with self.assertRaises(AssertionError): require(False, '불변식 실패')


if __name__ == '__main__': unittest.main()
