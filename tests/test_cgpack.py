"""Format boundaries and differential replay at the original Python driver boundary."""
import json
from pathlib import Path
import tempfile
import unittest

import cgpack
import corpus_store as corpus
import pack_corpus


class CorpusTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.base = Path(work.name)
        self.path = self.base / 'pack.cgpk'

    def test_direct_and_cross_block_reads(self):
        original = {'zero': b'', 'graph/一': bytes(range(256)), 'pad': b'--', 'last': b'\0' * 29}
        cgpack.write(self.path, original.items(), 17)
        pack = cgpack.Pack(self.path)
        self.assertEqual(list(original), list(pack))
        with pack.open('graph/一') as stream:
            self.assertEqual(bytes(range(25)), stream.read(25))
            self.assertEqual(b'\0' * 29, pack.read('last'))
            self.assertEqual(bytes(range(25, 256)), stream.read())
        for name, raw in reversed(original.items()):
            self.assertEqual(raw, pack.read(name))
        check = self.path.read_bytes()
        cgpack.write(self.path, ((name, (raw[:2], raw[2:])) for name, raw in original.items()), 17)
        self.assertEqual(check, self.path.read_bytes())
        for pos in (0, 12, cgpack.HEADER.size + 14, len(check)-1):
            self.path.write_bytes(check[:pos] + bytes([check[pos] ^ 1]) + check[pos+1:])
            with self.assertRaises(ValueError):
                cgpack.Pack(self.path).read('graph/一')

    def test_atomic_and_no_aliases(self):
        cgpack.write(self.path, [('data', b'old')])
        for name in ('data', '..', '/outside', 'C:outside', 'a/../x', r'a\b', ''):
            with self.assertRaises(ValueError):
                cgpack.write(self.path, [('data', b'new'), (name, b'bad')])
            self.assertEqual(b'old', cgpack.Pack(self.path).read('data'))

    def test_numbers(self):
        numbers = (0, 1, 127, 128, (1 << 63)-1, 1 << 64, (1 << 16384)-1)
        buf = bytearray()
        for n in numbers:
            cgpack.uint(buf, n)
        src = cgpack.Cursor(buf)
        self.assertEqual(numbers, tuple(src.uint() for _ in numbers))
        src.finish()
        for n in (-1, True, 1 << 16384):
            self.assertRaises(ValueError, cgpack.uint, buf, n)
        for invalid in (b'\x80\x00', b'\x81', b'\xff' * 2341 + b'\x7f'):
            self.assertRaises(ValueError, cgpack.Cursor(invalid).uint)

    def test_legacy_round_trip(self):
        graph = dict(target='T', amount=1 << 97, stock={'a': 1, 'b': 2}, recipes=[
            dict(id='cat', inputs={'b': 1, 'a': 1}, outputs={'T': 1, 'b': 1})], external=['x'])
        slots = dict(target='T', amount=1, stock={}, recipes=[
            dict(id='mix', slots=[dict(key='y', amount=1)], outputs={'T': 2})])
        count = dict(lower=['-3'], upper=[None], rows=[dict(terms={'0': '-2'}, upper='1')])
        entries = []
        for i, (kind, model) in enumerate([('graph', graph), ('count-model', count), ('graph', slots)]):
            key = f'{i:064x}'
            name = corpus.case_path(kind, key)
            entry = dict(id=key, kind=kind, names=['a'], expected=corpus.LABELS[i],
                         expectation_conflict=False, seed=None, budget={'work': 128}, path=name, origins=1)
            entries.append(entry)
            case = dict(id=key, kind=kind, model=model, names=['a'], expected=entry['expected'],
                        origins=[dict(source='source', pointer='')], seed=None,
                        budget=entry['budget'], expectation_conflict=False)
            path = self.base / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(corpus.original_json(case))
            wrong = {**entry, 'expected': corpus.LABELS[(i+1) % 3]}
            self.assertRaises(ValueError, corpus.decode_case, wrong, corpus.entry_bytes(case))
        manifest = dict(schema=1, source_revision='test', cases=entries, counts={})
        (self.base / 'cases/manifest.json').write_bytes(corpus.original_json(manifest))
        output = self.base / 'packed'
        pack_corpus.build(self.base, output, 'cases')
        self.assertEqual(list(pack_corpus.case_inputs(self.base)),
                         list(pack_corpus.decoded_cases(corpus.volume(self.base))))
        loaded = corpus.manifest(self.base)
        self.assertEqual(manifest, loaded)
        loaded['cases'][0]['expected'] = 'UNSAT'
        self.assertEqual('UNKNOWN', corpus.load(self.base, entries[0]['path'])['expected'])
        # Recomputing a checksum over the new records alone would miss a
        # changed label, numeric type or recipe key order.
        edited = self.base / entries[0]['path']
        obj = json.loads(edited.read_bytes())
        obj['expected'] = 'UNSAT'
        edited.write_bytes(corpus.original_json(obj))
        with self.assertRaises(ValueError):
            pack_corpus.build(self.base, output, 'cases')
        self.assertEqual('UNKNOWN', corpus.CaseVolume(output / 'cases.cgpk').load(entries[0]['path'])['expected'])


if __name__ == '__main__':
    unittest.main()
