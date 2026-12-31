"""Lossless CGPK references for the judge. Never import these from a solver adapter."""
import argparse
import collections
import copy
import contextlib
import functools
import gzip
import hashlib
import itertools
import json
import math
from pathlib import Path
import re
import zipfile

from cgpack import Cursor, Pack, uint, write
from corpus_store import LABELS, compact

SCHEMA = 'cgse-answers-1'
ROWS = 128


def encode(rows):
    """Keep execution order. Store ordinals, multiplicities and hashes in parallel columns."""
    metadata = []
    recipes = bytearray()
    amounts = bytearray()
    hashes = bytearray()
    for item in rows:
        row = item.copy()
        if 'w' in item:
            if item['truth'] not in LABELS:
                raise ValueError('Invalid reference status')
            counts = [int(v) for _, v in item['w']]
            divisor = math.gcd(*counts) or 1
            strings = bool(counts and isinstance(item['w'][0][1], str))
            row['w'] = [len(counts), divisor, int(strings)]
            for (r, value), n in zip(item['w'], counts):
                if n <= 0 or type(value) is not (str if strings else int) or (strings and str(n) != value):
                    raise ValueError('Expected canonical positive run lengths of one type per witness')
                uint(recipes, r)
                uint(amounts, n // divisor)
        if 'route' in item:
            digest = bytes.fromhex(item['route'])
            if digest.hex() != item['route']:
                raise ValueError('Non-canonical route fingerprint')
            row['route'] = len(digest)
            hashes.extend(digest)
        metadata.append(row)
    meta = compact(metadata)
    out = bytearray()
    for part in (meta, recipes, amounts, hashes):
        uint(out, len(part))
        out.extend(part)
    return out


def decode(data):
    cur = Cursor(data)
    rows = json.loads(cur.take(cur.uint()))
    ids, counts, hashes = (Cursor(cur.take(cur.uint())) for _ in range(3))
    cur.finish()
    for row in rows:
        if 'w' in row:
            n, divisor, strings = row['w']
            if (row['truth'] not in LABELS or type(n) is not int or n < 0 or n > len(ids.buf)
                    or type(divisor) is not int or divisor < 1 or strings not in (0, 1)):
                raise ValueError('Invalid witness header')
            witness = []
            for _ in range(n):
                r, runs = ids.uint(), counts.uint() * divisor
                if runs <= 0:
                    raise ValueError('Invalid run length')
                witness.append([r, str(runs) if strings else runs])
            row['w'] = witness
        if 'route' in row:
            row['route'] = hashes.take(row['route']).hex()
    for column in (ids, counts, hashes):
        column.finish()
    return rows


def groups(stream):
    while group := list(itertools.islice(stream, ROWS)):
        yield group


def members(source):
    # Judge artifacts only. Deduplicate overlapping subsets by exact ID AND
    # content. Different certificate roles have distinct ID spaces.
    index = {}
    seen = {}
    series = {'answers': [], 'proofs': []}
    source = Path(source)
    with contextlib.ExitStack() as stack:
        if source.is_dir():
            paths = [p.relative_to(source).as_posix() for p in source.glob('reference/*.jsonl.gz')]
            if (source / 'results/proofs.jsonl.gz').is_file():
                paths.append('results/proofs.jsonl.gz')
            def reader(path):
                return (source / path).open('rb')
        else:
            archive = stack.enter_context(zipfile.ZipFile(source))
            paths = [p for p in archive.namelist()
                     if (p.startswith('reference/') and p.endswith('.jsonl.gz'))
                     or p == 'results/proofs.jsonl.gz']
            reader = archive.open
        # Logical order must not depend on gzip level or the ZIP directory.
        paths.sort()
        if not paths or len(set(paths)) != len(paths):
            raise ValueError('Missing or duplicate reference files')
        for path in paths:
            if not re.fullmatch(r'(reference/[a-zA-Z0-9_.-]+|results/proofs)\.jsonl\.gz', path):
                raise ValueError('Invalid reference file name ' + path)
            role = 'answers' if path.startswith('reference/') else 'proofs'
            line_ids = []
            unique = set()
            digest = hashlib.sha256()
            with reader(path) as compressed, gzip.GzipFile(fileobj=compressed) as stream:
                for lines in groups(stream):
                    fresh = []
                    for line in lines:
                        digest.update(line)
                        row = json.loads(line)
                        identifier = row['id']
                        if (not isinstance(identifier, str) or not identifier or identifier in unique
                                or (role == 'answers') != ('w' in row) or compact(row) + b'\n' != line):
                            raise ValueError(f'Invalid record in {path} at {identifier}')
                        unique.add(identifier)
                        line_ids.append(identifier)
                        key = (role, identifier)
                        fingerprint = hashlib.sha256(line).digest()
                        previous = seen.get(key)
                        if previous is not None:
                            if previous != fingerprint:
                                raise ValueError('Conflicting references for ' + identifier)
                            continue
                        seen[key] = fingerprint
                        fresh.append(row)
                    if fresh:
                        name = role + '/' + str(len(series[role]))
                        series[role].append([r['id'] for r in fresh])
                        raw = encode(fresh)
                        if compact(decode(raw)) != compact(fresh):
                            raise ValueError('Reference round trip failed at ' + name)
                        yield name, raw
            index[path] = [role, line_ids, digest.hexdigest()]
    yield SCHEMA, compact([series, index])


class Review:
    """A judge-side random reader. Decoding one answer only loads its small group."""
    def __init__(self, path):
        self.pack = Pack(path)
        series, self.files = json.loads(self.pack.read(SCHEMA))
        self._where = {}
        names = {SCHEMA}
        for role, groups_ in series.items():
            where = self._where[role] = {}
            for number, group in enumerate(groups_):
                name = role + '/' + str(number)
                names.add(name)
                if not 1 <= len(group) <= ROWS:
                    raise ValueError('Invalid group size')
                for pos, identifier in enumerate(group):
                    if identifier in where:
                        raise ValueError('Duplicate question in index')
                    where[identifier] = (name, pos)
        if names != set(self.pack):
            raise ValueError('Missing or unindexed answer groups')
        for role, ids in self._where.items():
            mapped = {identifier for tag, order, _ in self.files.values() if tag == role for identifier in order}
            if mapped != ids.keys():
                raise ValueError('Unreferenced or missing IDs')
        if not self.ids() or not self.ids('proofs') <= self.ids():
            raise ValueError('Missing references or orphan certificates')
        pack = self.pack
        self._read = functools.lru_cache(maxsize=2)(lambda name: decode(pack.read(name)))

    def ids(self, role='answers'):
        return self._where[role].keys()

    def _row(self, identifier, role):
        name, pos = self._where[role][identifier]
        row = self._read(name)[pos]
        if row['id'] != identifier:
            raise ValueError('Incorrect question association')
        return row

    def get(self, identifier, role='answers'):
        return copy.deepcopy(self._row(identifier, role))

    def truth(self, identifier):
        """Compare a decision without copying its potentially long witness."""
        return self._row(identifier, 'answers')['truth']

    def lines(self, path):
        role, order, _ = self.files[path]
        for identifier in order:
            yield compact(self._row(identifier, role)) + b'\n'

    def verify(self):
        labels = {}
        for path, (role, order, expected) in self.files.items():
            if len(set(order)) != len(order):
                raise ValueError('Duplicate IDs in ' + path)
            digest = hashlib.sha256()
            for identifier in order:
                row = self._row(identifier, role)
                digest.update(compact(row) + b'\n')
                if role == 'answers':
                    labels[identifier] = row['truth']
            if digest.hexdigest() != expected:
                raise ValueError('Contents changed in ' + path)
        return collections.Counter(labels.values())


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('volume', type=Path)
    parser.add_argument('--build', type=Path, help='Read reference JSONL files from a review ZIP or tree')
    parser.add_argument('--get', help='Read a single answer by original ID')
    args = parser.parse_args()
    if args.build:
        write(args.volume, members(args.build))
    review = Review(args.volume)
    if args.get:
        print(compact(review.get(args.get)).decode())
    else:
        print(dict(review.verify()), len(review.ids('proofs')), args.volume.stat().st_size)
