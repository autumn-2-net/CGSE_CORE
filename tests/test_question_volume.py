"""Prove the input codec survives exact inventory, permutations and aliasing."""
import gzip
from pathlib import Path
import tempfile
import unittest

from cgpack import write
from check_questions import replay
from corpus_store import compact
from question_volume import LONG_MAX, Catalogs, QuestionVolume, catalog_members, shard_members


class QuestionCodecTest(unittest.TestCase):
    def test_round_trip_and_selection(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src = root / 'file.gz'
            packed = root / 'file.cgpk'
            fixtures = [
                [dict(t=f'k{i % 17}', q=str((2**63 - 1) >> (i % 4)), m='F',
                      s=[None, {}, {'k0': str(2**100 * 5**28), 'k1': '123000'}][i % 3],
                      r=[[], None, [0, 7, 40000]][i % 3], id=f'ZZ{i:04d}', f='network')
                 for i in range(1, 542)],
                [dict(f='mix', t='x2', q='64', s={'x1': '3'}, r=[[{'x1': 3}, {'x2': 5, 'x3': 4}]],
                      e=['x9', 'x5'], id='A01')]]
            for records in fixtures:
                original = [compact(r) + b'\n' for r in records]
                src.write_bytes(gzip.compress(b''.join(original)))
                write(packed, shard_members(src), 113)
                table = QuestionVolume(packed)
                table.verify()
                self.assertEqual(original, list(table.lines()))
                self.assertEqual([r['id'] for r in records], list(table.ids()))
                selected = [records[-1], records[0], records[-1]]
                self.assertEqual(selected, table.select(r['id'] for r in selected))
                for k in ['ZZ0000', 'ZZ001', 'ZZ0020x', 'ZZ0542', 'wrong1']:
                    self.assertRaises(KeyError, table.get, k)
            src.write_bytes(gzip.compress(b''.join(original * 2)))
            self.assertRaises(ValueError, write, packed, shard_members(src))
            self.assertEqual(original, list(QuestionVolume(packed).lines()))

    def test_snapshot_empty_and_full_order(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'graphs').mkdir()
            data = compact(dict(recipes=[['p', [['k0', 1], ['k0', 2]], [['k1', 2]]],
                                          ['q', [['k2', 1]], [['k0', 3]]]],
                                stock=[['k0', '3'], ['k2', '4']], external=['k2']))
            (root / 'graphs/F.json.gz').write_bytes(gzip.compress(data))
            write(root / 'graphs.cgpk', catalog_members(root, ['F']))
            cat = Catalogs(root / 'graphs.cgpk')
            self.assertEqual(data, cat.raw('F'))
            c = dict(id='Z1', m='F', r=[0], s=None, t='k1', q='2')
            self.assertEqual(([({'k0': 3}, {'k1': 2})], {'k0': 3}, set()), cat.expand(c))
            y = dict(id='Z1', w=[[0, 1]], truth='SAT')
            replay(c, y, cat.expand(c))
            c['s'] = {}
            self.assertRaises(ValueError, replay, c, y, cat.expand(c))
            refill = dict(y, truth='UNSAT', add={'k0': 3}, chain=[[0, 'k1']])
            replay(c, refill, cat.expand(c))
            c['r'] = None
            rows, stock, external = cat.expand(c)
            self.assertEqual((2, {}, {'k2'}), (len(rows), stock, external))
            self.assertRaises(ValueError, replay, c, refill, cat.expand(c))
            replay(c, dict(y, w=[[1, 1], [0, 1]]), cat.expand(c))
            with self.assertRaisesRegex(ValueError, 'omit stock'):
                cat.expand(dict(c, s=None))
            for bad in (dict(s={'k2': '1'}), dict(t='k2'), dict(r=[-1]),
                        dict(r=[1, 1]), dict(r=[2]), dict(r=[True])):
                with self.subTest(bad=bad):
                    self.assertRaises(ValueError, cat.expand, {**c, **bad})

    def test_java_quantity_boundary(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'catalogs.cgpk'
            write(path, catalog_members(path.parent, []))
            cat = Catalogs(path)
            c = dict(id='T1', t='x1', q=str(LONG_MAX), s={'x0': str(1 << 120)},
                     r=[[{'x0': LONG_MAX}, {'x1': LONG_MAX}]])
            y = dict(id='T1', w=[[0, '1']], truth='SAT')
            model = cat.expand(c)
            self.assertEqual({'x0': 1 << 120}, model[1])
            replay(c, y, model)
            for n in (0, -1, 1.5, True, LONG_MAX + 1):
                self.assertRaises(ValueError, cat.expand, dict(c, q=n))
                self.assertRaises(ValueError, cat.expand, dict(c, r=[[{'x0': 1}, {'x1': n}]]))
            for bad in (dict(r=[[{}, {'x1': 1}]]), dict(r=[[{'x0': 1}, {}]]),
                        dict(s={'x0': 1.5}), dict(s=None), dict(r=None)):
                self.assertRaises(ValueError, cat.expand, {**c, **bad})
            for step in ([0, 1.5], [False, 1], [0, True]):
                self.assertRaises(ValueError, replay, c, dict(y, w=[step]), model)

    def test_running_deficit_and_negative_proofs(self):
        c = dict(id='order', t='t', q='1000')
        model = [({'a': 2}, {'a': 1, 't': 1})], {'a': 1000}, set()
        y = dict(id='order', w=[[0, 1000]], truth='SAT')
        self.assertRaises(ValueError, replay, c, y, model)
        replay(c, y, (model[0], {'a': 1001}, set()))
        for evidence in [dict(cut={'a': 1, 't': 1}), dict(closure=True)]:
            negative = dict(y, truth='UNSAT', add={'a': 1001}, **evidence)
            replay(c, negative, (model[0], {}, set()))
            self.assertRaises(ValueError, replay, c, negative, model)
        self.assertRaises(ValueError, replay, c, dict(y, truth='UNKNOWN'), model)


if __name__ == '__main__':
    unittest.main()
