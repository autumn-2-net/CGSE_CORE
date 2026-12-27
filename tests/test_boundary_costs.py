
"""Check outcome and cost reporting separately from the Java solver."""
import importlib.util
from pathlib import Path
import sys
import unittest

BASE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('boundary_runner', BASE / 'run.py')
runner = importlib.util.module_from_spec(spec)
sys.path.insert(0, str(BASE))
try:
    spec.loader.exec_module(runner)
finally:
    sys.path.pop(0)


class BoundaryCosts(unittest.TestCase):
    def test_mixed_batch_preserves_all_overruns(self):
        limits = {'a': 100, 'b': 2, 'c': 100, 'd': 100}
        rows = ['a\tPASS\tFEASIBLE\twork=101\tsearch=61\tcompile=40\tpeak=37\tretained=0',
                'b\tUNRESOLVED\tSEARCH_LIMIT',
                'c\tPASS\tINFEASIBLE\twork=300',
                'd\tPASS\tFEASIBLE\twork=100']
        result = runner.boundary_costs('\n'.join(rows), set(limits), limits)
        self.assertEqual(['a', 'c'], result['historical_overruns'])
        self.assertEqual(['b'], result['unresolved'])
        self.assertFalse(result['errors'])
        self.assertEqual(40, result['observations']['a']['compile'])
        self.assertEqual(61, result['observations']['a']['search'])
        self.assertEqual(100, result['observations']['d']['work'])

    def test_invalid_run_is_not_a_cost_change(self):
        ok = 'a\tPASS\tFEASIBLE\twork=5'
        for bad in ('', 'a\tFAIL\tbad schedule', ok + '\n' + ok,
                    ok.replace('work=', 'other='), ok + '\twork=2',
                    ok + '\tsearch=6\tcompile=1', 'a\tUNRESOLVED\tSEARCH_LIMIT\tretained=1',
                    ok + '\tretained=33', ok + '\tpeak=-1', ok + '\tsearch=NaN'):
            with self.subTest(bad=bad):
                result = runner.boundary_costs(bad, {'a'}, {'a': 10})
                self.assertTrue(result['errors'])


if __name__ == '__main__':
    unittest.main()
