"""본 실험의 대응 차이를 Job 단위의 독립 표본으로 늘리지 않는지 확인한다."""

import unittest
from analyze_delivery_main import paired_interval


class MainAnalysisTest(unittest.TestCase):
    def test_identical_block_differences_have_identical_interval(self):
        value = paired_interval([-2] * 6)
        self.assertEqual([-2, -2], value['bootstrap95'])
        self.assertEqual(6, value['n'])
        self.assertEqual(6, value['improvedBlocks'])

    def test_opposite_effects_are_preserved_and_resampling_is_reproducible(self):
        raw = [-8, -3, -1, 2, 4, 12]
        value = paired_interval(raw)
        self.assertEqual(raw, value['raw'])
        self.assertEqual(3, value['improvedBlocks'])
        self.assertLess(value['bootstrap95'][0], 0)
        self.assertGreater(value['bootstrap95'][1], 0)
        self.assertEqual(value, paired_interval(raw))


if __name__ == '__main__': unittest.main()
