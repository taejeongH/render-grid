"""실제 장애 주입 없이 채택 경합의 소유권 판정과 진단 요청 분리를 확인한다."""
import json
import io
from pathlib import Path
from contextlib import redirect_stdout
import unittest
from unittest.mock import patch
import uuid

from verify_attempt_adoption_race import AdoptionRaceRun, Run, verify_owner, main


def state(case):
    common = {'task_status': 'COMPLETED', 'current_attempt_id': 2}
    rows = [dict(common, id=1, status='EXPIRED'), dict(common, id=2,
        status='EXPIRED' if case == 'A' else 'COMPLETED', stop_reason='RESULT_SUPERSEDED',
        stop_confirmed_at='2026-11-25T00:00:00Z', execution_stopped_at='2026-11-25T00:00:00Z')]
    output = [{'attempt_id': 1 if case == 'A' else 2, 'adopted_at': '2026-11-25T00:00:00Z' if case == 'A' else None}]
    return rows, output


class AdoptionRaceTests(unittest.TestCase):
    def test_old_source_can_own_output_without_owning_current_execution(self):
        verify_owner('A', *state('A'), 1, 2)

    def test_adoption_does_not_pass_without_replacement_physical_stop(self):
        rows, output = state('A'); rows[1]['stop_confirmed_at'] = None
        with self.assertRaises(AssertionError): verify_owner('A', rows, output, 1, 2)

    def test_completed_replacement_output_must_not_be_replaced_by_old_source(self):
        verify_owner('B', *state('B'), 1, 2)
        rows, output = state('B'); output[0]['attempt_id'] = 1
        with self.assertRaises(AssertionError): verify_owner('B', rows, output, 1, 2)

    def test_current_reference_must_remain_replacement_after_adoption(self):
        rows, output = state('A'); rows[0]['current_attempt_id'] = 1
        with self.assertRaises(AssertionError): verify_owner('A', rows, output, 1, 2)

    def test_diagnostic_is_explicit_and_does_not_record_credential(self):
        run = AdoptionRaceRun.__new__(AdoptionRaceRun)
        run.auth = {'Authorization': 'Bearer synthetic-token'}; run.summary = {'diagnostics': []}; run.event = lambda *args, **kwargs: None
        entry = {'task': {'attemptId': 1, 'taskId': 1, 'inputFingerprint': 'f' * 64, 'executionRound': 1, 'recoverySecret': 'synthetic-secret'}}
        with patch.object(Run, 'api', return_value={'status': 'ALREADY_COMPLETED'}) as request:
            run.diagnostic('B', entry, b'result', 'adopt', 200, 'ALREADY_COMPLETED')
        self.assertEqual('synthetic-secret', request.call_args.kwargs['headers']['X-Recovery-Secret'])
        recorded = json.dumps(run.summary)
        self.assertIn('harness_diagnostic', recorded)
        self.assertNotIn('synthetic-secret', recorded); self.assertNotIn('synthetic-token', recorded)

    def test_unrelated_409_cannot_count_as_expected_candidate_rejection(self):
        run = AdoptionRaceRun.__new__(AdoptionRaceRun)
        run.auth = {}; run.summary = {'diagnostics': []}; run.event = lambda *args, **kwargs: None
        entry = {'task': {'attemptId': 1, 'taskId': 1, 'inputFingerprint': 'f' * 64, 'executionRound': 1, 'recoverySecret': 'synthetic-secret'}}
        with patch.object(Run, 'api', return_value={'code': 'OTHER_ERROR'}):
            with self.assertRaises(AssertionError): run.diagnostic('B', entry, b'result', 'output', 409)

    def test_dry_run_does_not_create_execution_directory(self):
        root = Path(__file__).resolve().parents[1] / 'data/issue128' / ('unit-dry-' + uuid.uuid4().hex)
        output = io.StringIO()
        with patch('sys.argv', ['verify_attempt_adoption_race.py', '--root', str(root),
                               '--java', 'unused-java', '--blender', 'unused-blender']), redirect_stdout(output):
            main()
        self.assertEqual('dry-run', json.loads(output.getvalue())['mode']); self.assertFalse(root.exists())


if __name__ == '__main__': unittest.main()
