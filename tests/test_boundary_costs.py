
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

        for label in ('REFILL', 'SEED_REFILL', 'OPEN', 'MISSING_INPUT', 'MISSING_SEED'):
            row = ok.replace('FEASIBLE', label)
            self.assertTrue(runner.boundary_costs(row, {'a': 'UNSAT'}, {})['errors'])
        self.assertFalse(runner.boundary_costs(ok.replace('FEASIBLE', 'INFEASIBLE') +
            '\tstop=SEARCH_LIMIT\tplan=REFILL', {'a': 'UNSAT'}, {})['errors'])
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

    def test_corpus_labels_and_independent_boundaries(self):
        import hashlib
        import tempfile
        spec = importlib.util.spec_from_file_location('corpus_runner', BASE / 'cases/run.py')
        corpus = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(corpus)
        with tempfile.TemporaryDirectory() as temp:
            corpus.BASE = Path(temp) / 'cases'
            record = dict(id='k', kind='count-model', expected='UNKNOWN', path='model.json')
            model = dict(lower=[0], upper=[1], rows=[dict(terms={'0': '1'}, upper=-1)])
            source = Path(temp) / record['path']
            source.write_text(json.dumps({**record, 'model': model}), encoding='utf-8')
            proof = dict(id='k', expected='UNKNOWN', truth='UNSAT', sha256=hashlib.sha256(source.read_bytes()).hexdigest(),
                         oracles={'first': dict(status='UNSAT'), 'second': dict(status='UNSAT')})
            for order in (0, 7):
                [case] = corpus.count_model_order([record], order)
                self.assertEqual('UNSAT', corpus.count_reference(record, 'UNSAT', proof))
                self.assertEqual('UNKNOWN', case['expected'])
                corpus.write_models(Path(temp) / 'out.bin', [case])
                self.assertIn(b'UNKNOWN', (Path(temp) / 'out.bin').read_bytes())
            for bad in ({}, dict(proof, id='other'), dict(proof, oracles={'one': dict(status='UNSAT')}),
                        dict(proof, oracles={**proof['oracles'], 'third': dict(status='SAT')})):
                with self.assertRaises(ValueError):
                    corpus.count_reference(record, 'UNSAT', bad)
            with self.assertRaises(ValueError):
                corpus.load_case(dict(record, expected='UNSAT'))
            model['rows'][0]['upper'] = 0  # now feasible, same ID, stale negative
            source.write_text(json.dumps({**record, 'model': model}), encoding='utf-8')
            with self.assertRaises(ValueError):
                corpus.count_reference(record, 'UNSAT', proof)
            self.assertEqual('SAT', corpus.count_reference(record, 'SAT', {}))
            self.assertEqual('UNKNOWN', corpus.load_case(record)['expected'])
            raw = json.dumps(dict(id='g', expected='UNKNOWN', model=dict(stock={'a': 1}, recipes=[])))
            boundary = dict(expected='UNSAT', name='other')
            for change in ({}, {'a': 1}):
                with self.assertRaises(ValueError):
                    corpus.execution_variant(raw, dict(boundary, stock=change), 9)
            self.assertEqual('UNSAT', corpus.execution_variant(raw, dict(boundary, stock={'a': 0}), 9)['expected'])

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
        for verdict in ('SAT', 'UNSAT'):
            detail = json.dumps({'truth': verdict})
            self.assertEqual('UNKNOWN', label(dict(name='a', truth='UNKNOWN', detail=detail)))
            self.assertEqual(verdict, label(dict(name='a', detail=detail)))
        with self.assertRaises(ValueError):
            label(dict(name='a', truth='SAT', expected='UNSAT'))
        with self.assertRaises(ValueError):
            label(dict(name='a', truth='SAT', detail='{"truth":"UNSAT"}'))
        with self.assertRaises(ValueError):
            label(dict(name='a', expected='TIMEOUT'))

if __name__ == '__main__':
    unittest.main()
