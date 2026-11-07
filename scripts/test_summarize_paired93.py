"""회차 순서와 양쪽 종료 뒤 추가 표본을 원본 검증에서 거부한다."""

import copy
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import measure_paired93 as paired
from summarize_paired93 import validate_pairs


def records(rounds):
    return [{'condition': condition, 'round': number, 'session': (number - 1) // 2 + 1,
             'before': {'job_seconds': 10}, 'after': {'job_seconds': 10}}
            for number in range(1, rounds + 1) for condition in paired.adaptive.order(number)]


class PairHistoryTest(unittest.TestCase):
    def test_complete_fifth_round_and_partial_history_are_distinguished(self):
        self.assertTrue(all(row['status'] == 'stability_rule_met' for row in validate_pairs(records(5)).values()))
        self.assertTrue(all(row['status'] == 'collecting' for row in validate_pairs(records(2)).values()))

    def test_extra_observations_after_both_versions_stopped_are_rejected(self):
        with self.assertRaises(ValueError):
            validate_pairs(records(6))

    def test_wrong_order_round_or_session_is_rejected(self):
        for field, value in (('condition', 'network'), ('round', 2), ('session', 2)):
            changed = copy.deepcopy(records(1))
            changed[0][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                validate_pairs(changed)


if __name__ == '__main__':
    unittest.main()
