"""The judge may index aliases, but conflicting evidence must not be deduplicated."""
import gzip
from pathlib import Path
import tempfile
import unittest
import zipfile

from cgpack import write
from corpus_store import compact
from review_volume import Review, members, encode, decode


class ReviewVolumeTest(unittest.TestCase):
    def test_annotated_witnesses(self):
        rows = [
            dict(w=[[4, "24"], [3, "12"], [4, "36"]], add={'x0': 2}, cut={'x0': 1},
                 id='K4', truth='UNSAT'),
            dict(id='E8', truth='SAT', w=[[3, '7']], mandatory=1, splits=1, route='00ff'),
            dict(id='M1', truth='SAT', w=[[0, 1 << 130]]),
            dict(w=[], id='unclassified', truth='UNKNOWN')]
        raw = encode(rows)
        self.assertEqual(compact(rows), compact(decode(raw)))
        self.assertRaises(ValueError, decode, raw[:-1])
        self.assertRaises(ValueError, decode, raw + b'\0')
        for runs in (0, -7, '03', True):
            self.assertRaises(ValueError, encode, [dict(id='a', truth='SAT', w=[[1, runs]])])

    def test_aliases_and_conflicts(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'review.zip'
            packed = path.with_suffix('.cgpk')
            row = dict(w=[[0, 10]], id='X2', truth='SAT')
            cert = dict(id='X2', forced={'m': [[0, 9]]})
            a, b = 'reference/main.jsonl.gz', 'reference/alias.jsonl.gz'

            def prepare(duplicate):
                with zipfile.ZipFile(path, 'w') as out:
                    for name, r in [(a, row), (b, duplicate), ('results/proofs.jsonl.gz', cert)]:
                        out.writestr(name, gzip.compress(compact(r) + b'\n'))

            prepare(row)
            write(packed, members(path), 23)
            review = Review(packed)
            self.assertEqual({'SAT': 1}, review.verify())
            self.assertEqual('SAT', review.truth('X2'))
            self.assertEqual(cert, review.get('X2', 'proofs'))
            self.assertEqual(list(review.lines(a)), list(review.lines(b)))
            review.get('X2')['w'].clear()
            self.assertEqual(row, review.get('X2'))
            before = packed.read_bytes()
            prepare({**row, 'truth': 'UNSAT'})
            self.assertRaises(ValueError, write, packed, members(path))
            self.assertEqual(before, packed.read_bytes())


if __name__ == '__main__':
    unittest.main()
