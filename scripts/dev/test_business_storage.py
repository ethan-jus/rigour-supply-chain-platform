import runpy
import unittest
from pathlib import Path

probe = runpy.run_path(str(Path(__file__).with_name('check-business-storage.py')))
growth = probe['growth']


class StorageTest(unittest.TestCase):
    def test_thresholds(self):
        self.assertEqual([probe['disk_level'](x) for x in (59.99, 60, 74, 75, 84.99, 85, 99)],
                         [0, 60, 60, 75, 75, 85, 85])
        self.assertEqual(probe['DAY_LIMIT'], 5 * 1024**3)

    def test_growth_across_rotation_and_purge(self):
        initial = growth({}, '01', {'001': 120, '002': 10})
        self.assertTrue(initial['partial'])
        self.assertEqual(initial['bytes'], 0)
        rotated = growth(initial, '01', {'002': 20, '003': 40, '004': 5})
        self.assertEqual(rotated['bytes'], 55)
        self.assertEqual(growth(rotated, '01', {'004': 8})['bytes'], 58)
        tomorrow = growth(rotated, '02', {'004': 13})
        self.assertFalse(tomorrow['partial'])
        self.assertEqual(tomorrow['bytes'], 8)
        gap = growth(tomorrow, '02', {'006': 200})
        self.assertTrue(gap['partial'])
        self.assertEqual(gap['bytes'], 8)
        self.assertTrue(growth(tomorrow, '02', {'004': 1})['partial'])


if __name__ == '__main__':
    unittest.main()
