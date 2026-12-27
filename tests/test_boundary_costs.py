
"""Check outcome and cost reporting separately from the Java solver."""
import importlib.util
import json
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


    def test_result_scope_and_accounting(self):
        ok = 'a\tPASS\tFEASIBLE\twork=5\tsearch=3\tcompile=3\tpeak=21\tretained=0'
        def check(row):
            return runner.boundary_costs(row, {'a': 'SAT'}, {'a': 2}, require_clocks=True)

        good = check(ok)
        self.assertFalse(good['errors'])
        self.assertEqual(['a'], good['historical_overruns'])
        for line in (ok.replace('FEASIBLE', 'SEARCH_LIMIT'), ok.replace('FEASIBLE', 'MISSING_INPUT'),
                     ok.replace('FEASIBLE', 'INFEASIBLE'), ok.split('\tpeak')[0]):
            self.assertTrue(check(line)['errors'])
        pending = check(ok.replace('PASS\tFEASIBLE', 'UNRESOLVED\tINCOMPLETE_MODEL'))
        self.assertFalse(pending['errors'])
        self.assertEqual(['a'], pending['cost_not_measured'])
        self.assertEqual(3, pending['outcomes']['a']['search'])

    def test_fixture_provenance(self):
        spec = importlib.util.spec_from_file_location('fixture_runner', BASE / 'regression/run.py')
        fixtures = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(fixtures)
        label = fixtures.fixture_truth
        cases = BASE / 'regression/fixtures'
        recorded = [json.loads(p.read_text(encoding='utf-8')) for p in cases.rglob('*.json')]
        forced = {case['name']: label(case) for case in recorded if 'expected' in case}
        self.assertEqual('UNSAT', forced['forced-neutral-stock'])
        self.assertEqual('SAT', forced['forced-selfcopy-billion'])
        self.assertTrue(all(label(case) == case['expected'] for case in recorded if 'expected' in case))
        self.assertEqual('UNKNOWN', label(dict(name='a', detail='CGSE Result[status=FEASIBLE]')))
        self.assertEqual('SAT', label(dict(name='a', truth='UNKNOWN', detail='{"truth":"SAT"}')))
        with self.assertRaises(ValueError):
            label(dict(name='a', truth='SAT', expected='UNSAT'))
        with self.assertRaises(ValueError):
            label(dict(name='a', truth='SAT', detail='{"truth":"UNSAT"}'))
        with self.assertRaises(ValueError):
            label(dict(name='a', expected='TIMEOUT'))

if __name__ == '__main__':
    unittest.main()
