"""A tiny mixed selection must reach a single blind process in requested order."""
import gzip
import io
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch

from cgpack import write
from corpus_store import compact
from question_volume import catalog_members, shard_members
from review_volume import Review, members
from benchmarks import packed_orders


class PackedOrdersTest(unittest.TestCase):
    def test_streaming_and_late_judge(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            (base / 'graphs').mkdir()
            graph = dict(recipes=[['p', [['k0', 1]], [['k1', 2]]]], stock=[], external=[])
            (base / 'graphs/A.json.gz').write_bytes(gzip.compress(compact(graph)))
            write(base / 'catalogs.cgpk', catalog_members(base, ['A']))
            records = [
                dict(id='M01', f='full', t='k1', q='2', m='A', s={'k0': str(1 << 100)}, r=None),
                dict(id='M02', f='full', t='k1', q='2', m='A', s={'k0': '2'}, r=None),
                dict(id='S01', f='simple', t='x1', q='2', s={'x0': '1'}, r=[[{'x0': 1}, {'x1': 2}]])]
            for name, rows in [('full', records[:2]), ('simple', records[2:])]:
                src = base / (name + '.gz')
                src.write_bytes(gzip.compress(b''.join(compact(r) + b'\n' for r in rows)))
                write(base / (name + '.cgpk'), shard_members(src))
            (base / 'reference').mkdir()
            labels = [dict(id=r['id'], truth='SAT', w=[[0, 1]]) for r in records]
            (base / 'reference/test.jsonl.gz').write_bytes(gzip.compress(
                b''.join(compact(r) + b'\n' for r in labels)))
            write(base / 'references.cgpk', members(base))

            # Independent serialization of this fixed 1 -> 2 recipe.
            def text(value):
                return struct.pack('>i', len(value)) + value.encode()

            def packet(r):
                key, qty = next(iter(r['s'].items()))
                return (text(r['id']) + text(r['t']) + struct.pack('>qi', 2, 1) + text(key) +
                        text(qty) + struct.pack('>iii', 0, 1, 1) + text(key) +
                        struct.pack('>qi', 1, 1) + text(r['t']) + struct.pack('>q', 2))

            seq = [records[i] for i in (0, 2, 1, 0, 2)]
            ids = [r['id'] for r in seq]
            wire = struct.pack('>i', len(ids)) + b''.join(map(packet, seq))
            report = 'id\tdecision\n' + ''.join(k + '\tSAT\n' for k in ids)
            marker = base / 'done'
            child = [sys.executable, '-B', '-c',
                     'import atexit, sys, pathlib\n'
                     f'atexit.register(pathlib.Path({str(marker)!r}).touch)\n'
                     f'if sys.stdin.buffer.read() != {wire!r}: sys.exit(1)\n'
                     f'sys.stdout.write({report!r})']

            def after_exit(path):
                self.assertTrue(marker.exists())
                return Review(path)

            with patch('review_volume.Review', side_effect=after_exit) as load:
                out = io.StringIO()
                packed_orders.run(child, base, ids, 2, True, out)
                load.assert_called_once()
                self.assertEqual(report, out.getvalue())
            (base / 'references.cgpk').unlink()
            out = io.StringIO()
            packed_orders.run(child, base, ids, 1, False, out)
            self.assertEqual(report, out.getvalue())
            self.assertRaises(ValueError, packed_orders.locate, base, ['unknown'])

    def test_result_boundaries(self):
        class Judge:
            def truth(self, _):
                return 'SAT'

        def check(rows):
            packed_orders.check_results(io.StringIO('id\tdecision\n' + rows), ['A'], Judge())

        check('A\tUNKNOWN\n')
        header = 'id\tdecision\tpricing_excludes\n'
        packed_orders.check_results(io.StringIO(header + 'A\tUNKNOWN\tfalse\n'), ['A'], Judge())
        with self.assertRaisesRegex(ValueError, 'pricing contradicts'):
            packed_orders.check_results(io.StringIO(header + 'A\tUNKNOWN\ttrue\n'), ['A'], Judge())
        for bad in ('', 'A\tUNSAT\n', 'A\tinvalid\n', 'B\tSAT\n', 'A\tSAT\nA\tSAT\n'):
            self.assertRaises(ValueError, check, bad)


if __name__ == '__main__':
    unittest.main()
