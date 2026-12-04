"""Java/Windows 보호 시험 없이 종료 코드와 최종 기록만 검증한다."""
import ast
import contextlib
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import test_windows_read_handle as runner


class ReadHandleExitTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='c1-exit-unit-')
        self.addCleanup(self.temporary.cleanup)
        self.evidence = Path(self.temporary.name)/'evidence.json'

    def result(self, status='PASS_NARROW_ONLY'):
        return {'runId': 'python-unit-only', 'status': status, 'elapsedSeconds': 0, 'cleanup': {}}

    def test_status_mapping_and_summary_match_persisted_result(self):
        expected = {'PASS_NARROW_ONLY': 0, 'FAIL': 1, 'NO_GO': 2, 'HOLD': 3,
                    'BLOCKED': 4, 'UNSUPPORTED': 5, 'NOT_RUN': 6}
        for status, code in expected.items():
            with self.subTest(status=status):
                result = self.result(status)
                output = []
                self.assertEqual(code, runner.finalize_result(result, [], self.evidence, output.append))
                saved = json.loads(self.evidence.read_text())
                summary = json.loads(output[0])
                self.assertEqual((status, code), (saved['status'], saved['exitCode']))
                self.assertEqual((status, code), (summary['status'], summary['exitCode']))
                self.assertTrue(summary['finalEvidenceWritten'])
                self.assertEqual(hashlib.sha256(self.evidence.read_bytes()).hexdigest(), summary['rawSha256'])

    def test_all_cleanup_precedes_evidence_then_summary_and_return(self):
        events = []
        actual_write = runner.write_final_evidence
        def write(result, path):
            events.append('evidence')
            return actual_write(result, path)
        with patch.object(runner, 'write_final_evidence', side_effect=write):
            code = runner.finalize_result(self.result(), [('job', lambda: events.append('job')),
                ('fixture', lambda: events.append('fixture'))], self.evidence,
                lambda value: events.append('summary'))
        events.append('return')
        self.assertEqual(0, code)
        self.assertEqual(['job', 'fixture', 'evidence', 'summary', 'return'], events)

    def test_cleanup_failure_downgrades_pass_and_still_attempts_later_cleanup(self):
        events = []
        def broken():
            events.append('broken')
            raise OSError('비공개 경로와 원문은 로그에만 남겨야 합니다.')
        result = self.result()
        output = []
        code = runner.finalize_result(result, [('job', broken), ('fixture', lambda: events.append('fixture'))], self.evidence, output.append)
        self.assertEqual(['broken', 'fixture'], events)
        self.assertEqual(1, code)
        self.assertEqual('FAIL', json.loads(self.evidence.read_text())['status'])
        self.assertNotIn('비공개 경로', self.evidence.read_text(encoding='utf-8')+output[0])
        self.assertIn('비공개 경로', (self.evidence.parent/'controller-private.log').read_text(encoding='utf-8'))

    def test_keyboard_interrupt_and_system_exit_do_not_skip_cleanup_or_report_success(self):
        for failure in (KeyboardInterrupt(), SystemExit(0)):
            with self.subTest(failure=type(failure).__name__):
                later = []
                def interrupted():
                    raise failure
                result = self.result()
                code = runner.finalize_result(result, [('interrupted', interrupted),
                    ('later', lambda: later.append(True))], self.evidence, lambda value: None)
                self.assertEqual(1, code)
                self.assertEqual([True], later)
                self.assertEqual(type(failure).__name__, result['errors'][0]['failureType'])

    def test_final_write_failure_does_not_endorse_stale_partial_evidence(self):
        self.evidence.write_text('{"status":"NOT_RUN"}', encoding='utf-8')
        output = []
        with patch.object(runner, 'write_final_evidence', side_effect=OSError('기록 실패')):
            code = runner.finalize_result(self.result(), [], self.evidence, output.append)
        summary = json.loads(output[0])
        self.assertEqual(1, code)
        self.assertEqual('FAIL', summary['status'])
        self.assertFalse(summary['finalEvidenceWritten'])
        self.assertIsNone(summary['rawSha256'])

    def test_summary_output_failure_marks_saved_result_failed(self):
        def broken(value):
            raise BrokenPipeError('비공개 원문')
        code = runner.finalize_result(self.result(), [], self.evidence, broken)
        self.assertEqual(1, code)
        self.assertEqual(1, json.loads(self.evidence.read_text())['exitCode'])
        self.assertEqual('FAIL', json.loads(self.evidence.read_text())['status'])

    def test_unknown_status_is_nonzero_fail(self):
        result = self.result('UNRECOGNIZED')
        self.assertEqual(1, runner.finalize_result(result, [], self.evidence, lambda value: None))
        self.assertEqual('FAIL', result['status'])

    def test_preflight_exception_and_interrupt_are_nonzero_without_exposing_message(self):
        for failure in (ValueError('비공개 절대경로'), KeyboardInterrupt(), SystemExit(0)):
            with self.subTest(failure=type(failure).__name__):
                output = io.StringIO()
                with patch.object(runner, 'main', side_effect=failure), contextlib.redirect_stdout(output):
                    self.assertEqual(1, runner.cli())
                summary = json.loads(output.getvalue())
                self.assertEqual('FAIL', summary['status'])
                self.assertEqual(type(failure).__name__, summary['failureType'])
                self.assertNotIn('비공개 절대경로', output.getvalue())

    def test_script_entrypoint_raises_system_exit_with_cli_code(self):
        tree = ast.parse(Path(runner.__file__).read_text(encoding='utf-8'))
        statement = tree.body[-1].body[0]
        self.assertIsInstance(statement, ast.Raise)
        self.assertEqual('SystemExit', statement.exc.func.id)
        self.assertEqual('cli', statement.exc.args[0].func.id)


if __name__ == '__main__':
    unittest.main()
