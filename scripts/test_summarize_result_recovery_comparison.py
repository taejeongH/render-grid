"""정상 제출과 만료 후 채택의 서로 다른 DB 해시 조건을 검증한다."""

import unittest

from scripts.summarize_result_recovery_comparison import verify_output_hashes


class OutputHashTest(unittest.TestCase):
    def test_current_attempt_can_have_no_database_hash(self):
        verify_output_hashes('same', 'same', {'same'}, {'sha256': None, 'adopted_at': None})

    def test_adopted_output_matches_all_hashes(self):
        verify_output_hashes('same', 'same', {'same'}, {'sha256': 'same', 'adopted_at': '시각'})

    def test_different_original_is_rejected(self):
        with self.assertRaisesRegex(ValueError, '해시 연결'):
            verify_output_hashes('final', 'other', {'final'}, {})

    def test_missing_submission_is_rejected(self):
        with self.assertRaisesRegex(ValueError, '해시 연결'):
            verify_output_hashes('same', 'same', set(), {})

    def test_adoption_requires_database_hash(self):
        with self.assertRaisesRegex(ValueError, 'DB 해시가 없습니다'):
            verify_output_hashes('same', 'same', {'same'}, {'sha256': None, 'adopted_at': '시각'})

    def test_different_database_hash_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'DB 결과 해시'):
            verify_output_hashes('same', 'same', {'same'}, {'sha256': 'different'})


if __name__ == '__main__':
    unittest.main()
