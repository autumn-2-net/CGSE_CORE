"""Indexed binary order tables for CGSE. Only input data is reachable from this reader."""
import argparse
import array
import collections
import gzip
import hashlib
import json
from pathlib import Path
import re
import sys
import tempfile

from cgpack import Cursor, Pack, uint, write
from corpus_store import compact

BASE = Path(__file__).resolve().parent / 'packed/v2'
SCHEMA = 'cgse-questions-1'
CATALOG = 'cgse-networks-1'
GROUP = 256
LONG_MAX = (1 << 63) - 1


def positive(value):
    """Inventory and witness repetitions may be wider than Java long."""
    if isinstance(value, str) and value.isascii() and value.isdecimal():
        value = int(value)
    if type(value) is not int or value < 1:
        raise ValueError('Expected a positive integer')
    return value


def check_rows(rows):
    for a, b in rows:
        for side in (a, b):
            if not side or any(type(n) is not int or not 0 < n <= LONG_MAX for n in side.values()):
                raise ValueError('Expected nonempty recipe sides with positive long coefficients')


def key_id(key, namespace):
    if not key.startswith(namespace):
        raise ValueError('Wrong material namespace ' + key)
    n = int(key[1:])
    if key != namespace + str(n):
        raise ValueError('Non-canonical material identifier ' + key)
    return n


def number_parts(n):
    # Real inventory quantities have widely varying powers of two and five.
    # A nibble holds each exponent. Higher factors stay in the quotient.
    a = min(15, (n & -n).bit_length() - 1) if n else 0
    n >>= a
    b = 0
    while b < 15 and n and n % 5 == 0:
        n //= 5
        b += 1
    return (a | b << 4), n


def encode_group(lines, schemas, network):
    header, materials, units, powers, arity, rows, quantities = data = [bytearray() for _ in range(7)]
    namespace = 'k' if network else 'x'
    for line in lines:
        order = json.loads(line)
        fields = tuple(order)
        if not set(fields) <= {'id', 'f', 'm', 't', 'q', 's', 'r', 'e'}:
            raise ValueError('Unknown question fields')
        schema = (fields, order['f'], order.get('m'))
        uint(header, schemas.setdefault(schema, len(schemas)))
        uint(header, key_id(order['t'], namespace))
        uint(header, int(order['q']))
        if 'e' in order:
            uint(header, len(order['e']))
            for key in order['e']:
                uint(header, key_id(key, namespace))
        stock, recipes = order['s'], order['r']
        # Null means use the snapshot. Empty is an explicit override.
        uint(header, 0 if stock is None else len(stock) + 1)
        uint(header, 0 if recipes is None else len(recipes) + 1)
        if stock is not None:
            for key, text in stock.items():
                uint(materials, key_id(key, namespace))
                value = int(text)
                if value < 0:
                    raise ValueError('Negative inventory')
                if network:
                    code, value = number_parts(value)
                    powers.append(code)
                uint(units, value)
        if recipes is None:
            continue
        if network:
            previous = 0
            for ordinal in recipes:
                uint(rows, ordinal - previous)
                previous = ordinal
        else:
            for a, b in recipes:
                # Preserve side boundaries, order within each map and multiple
                # outputs. Coefficients use a different stream from variable IDs.
                for side in (a, b):
                    uint(arity, len(side))
                    for key, count in side.items():
                        uint(rows, key_id(key, namespace))
                        uint(quantities, count)
    buf = bytearray()
    for part in data:
        uint(buf, len(part))
        buf.extend(part)
    return buf


def decode_group(data, info, ordinals):
    src = Cursor(data)
    header, materials, units, powers, arity, rows, quantities = columns = [
        Cursor(src.take(src.uint())) for _ in range(7)]
    src.finish()
    network = info['network']
    namespace = 'k' if network else 'x'

    def vector():
        return {'x' + str(rows.uint()): quantities.uint() for _ in range(arity.uint())}

    def stock():
        n = units.uint()
        if network:
            scale = powers.take(1)[0]
            n *= (1 << (scale & 15)) * (5 ** (scale >> 4))
        return str(n)

    for i in ordinals:
        fields, family, graph = info['schemas'][header.uint()]
        obj = dict.fromkeys(fields)
        obj['id'] = info['prefix'] + str(i + 1).zfill(info['digits'])
        obj['f'] = family
        if network:
            obj['m'] = graph
        obj['t'] = namespace + str(header.uint())
        obj['q'] = str(header.uint())
        if 'e' in obj:
            obj['e'] = [namespace + str(header.uint()) for _ in range(header.uint())]
        n, m = header.uint(), header.uint()
        if n:
            obj['s'] = {namespace + str(materials.uint()): stock() for _ in range(n - 1)}
        if m and network:
            values = []
            ordinal = 0
            for _ in range(m - 1):
                ordinal += rows.uint()
                values.append(ordinal)
            obj['r'] = values
        elif m:
            obj['r'] = [[vector(), vector()] for _ in range(m - 1)]
        yield obj
    for column in columns:
        column.finish()


def permutation(n):
    return array.array('H' if n <= 65536 else 'I')


def shard_members(source, stargate=None):
    # Sorting affects locality on disk only. Record a bijection to the original
    # ordinals, and check every regenerated line against the source as we go.
    inputs = []
    digest = hashlib.sha256()
    info = {'group': GROUP}
    with gzip.open(source, 'rb') as stream:
        for i, line in enumerate(stream):
            order = json.loads(line)
            if stargate is not None and order['f'] == 'stargate':
                stargate.append(order['id'])
            if not i:
                m = re.fullmatch(r'(\D+)([0-9]+)', order['id'])
                if not m:
                    raise ValueError('Expected numbered source IDs')
                info.update(prefix=m[1], digits=len(m[2]), network='m' in order)
            if (order['id'] != info['prefix'] + str(i + 1).zfill(info['digits'])
                    or ('m' in order) != info['network']):
                raise ValueError('Invalid question sequence ' + order['id'])
            digest.update(line)
            key = ((order['m'], order['f'], order['t']) if info['network'] else
                   (order['f'], len(order['r']), len(order['s'] or ())))
            inputs.append((key, i, line))
    if not inputs:
        raise ValueError('Empty source')
    inputs.sort()
    info.update(count=len(inputs), sha256=digest.hexdigest())
    sequence = permutation(len(inputs))
    sequence.extend(i for _, i, _ in inputs)
    if sys.byteorder != 'little':
        sequence.byteswap()
    yield 'ordinals', sequence.tobytes()
    schemas = {}
    for start in range(0, len(inputs), GROUP):
        group = inputs[start:start + GROUP]
        data = encode_group((s for _, _, s in group), schemas, info['network'])
        info['schemas'] = list(schemas)
        decoded = decode_group(data, info, [i for _, i, _ in group])
        for (_, _, line), row in zip(group, decoded, strict=True):
            if compact(row) + b'\n' != line:
                raise ValueError('Round-trip changed ' + row['id'])
        yield str(start // GROUP), data
    yield SCHEMA, compact(info)


class QuestionVolume:
    """Load one complete order group at a time. No graph is pre-trimmed."""
    def __init__(self, path):
        pack = self.pack = Pack(path)
        info = self.info = json.loads(pack.read(SCHEMA))
        n = info['count']
        self.order = permutation(n)
        self.order.frombytes(pack.read('ordinals'))
        if sys.byteorder != 'little':
            self.order.byteswap()
        if len(self.order) != n or sorted(self.order) != list(range(n)):
            raise ValueError('Order map is not a bijection')
        self.positions = permutation(n)
        self.positions.extend([0] * n)
        for pos, ordinal in enumerate(self.order):
            self.positions[ordinal] = pos
        size = info['group']
        if size < 1 or list(pack) != ['ordinals', *(str(i // size) for i in range(0, n, size)), SCHEMA]:
            raise ValueError('Question table does not match the directory')

    def __len__(self):
        return self.info['count']

    def ids(self):
        for i in range(1, len(self) + 1):
            yield self.info['prefix'] + str(i).zfill(self.info['digits'])

    def _group(self, pos):
        width = self.info['group']
        start = (pos // width) * width
        return decode_group(self.pack.read(str(pos // width)), self.info, self.order[start:start+width])

    def get(self, identifier):
        return self.select([identifier])[0]

    def select(self, identifiers):
        """Read groups once in disk order, and return the selected rows in caller order."""
        batch = collections.defaultdict(list)
        prefix, digits = self.info['prefix'], self.info['digits']
        for dest, key in enumerate(identifiers):
            suffix = key[len(prefix):]
            if not key.startswith(prefix) or not suffix.isascii() or not suffix.isdecimal():
                raise KeyError(key)
            i = int(suffix) - 1
            if i < 0 or i >= len(self) or key != prefix + str(i+1).zfill(digits):
                raise KeyError(key)
            group, off = divmod(self.positions[i], self.info['group'])
            batch[group].append((dest, off))
        result = [None] * sum(map(len, batch.values()))
        for number, wanted in sorted(batch.items()):
            rows = list(self._group(number * self.info['group']))
            for dest, off in wanted:
                result[dest] = rows[off]
        return result

    def lines(self):
        """Restore JSONL in exact source order with bounded working memory."""
        offsets = [None] * len(self)
        with tempfile.TemporaryFile() as stream:
            for start in range(0, len(self), self.info['group']):
                for i, obj in enumerate(self._group(start), start):
                    line = compact(obj) + b'\n'
                    offsets[self.order[i]] = stream.tell(), len(line)
                    stream.write(line)
            for offset, size in offsets:
                stream.seek(offset)
                yield stream.read(size)

    def verify(self):
        sha = hashlib.sha256()
        for line in self.lines():
            sha.update(line)
        if sha.hexdigest() != self.info['sha256']:
            raise ValueError('Question digest mismatch ' + str(self.pack.path))


def catalog_members(source, networks):
    hashes = {}
    for name in sorted(networks):
        if not re.fullmatch(r'[A-Za-z0-9_-]+', name):
            raise ValueError('Bad catalog key')
        data = gzip.decompress((source / 'graphs' / (name + '.json.gz')).read_bytes())
        hashes[name] = hashlib.sha256(data).hexdigest()
        yield name, data
    yield CATALOG, compact(hashes)


class Catalogs:
    def __init__(self, path):
        self.pack = Pack(path)
        self.hashes = json.loads(self.pack.read(CATALOG))
        # Orders interleave graph names. Share each decoded model for the
        # lifetime of this reader, never key a global cache by an order.
        self.models = {}
        if set(self.pack) != set(self.hashes) | {CATALOG}:
            raise ValueError('Catalog index mismatch')

    def raw(self, name):
        data = self.pack.read(name)
        if hashlib.sha256(data).hexdigest() != self.hashes[name]:
            raise ValueError('Catalog digest mismatch ' + name)
        return data

    def expand(self, order):
        """Expand the supplied model in its original coordinates. Treat rows as read-only."""
        stock = order['s']
        rows = order['r']
        if positive(order['q']) > LONG_MAX:
            raise ValueError('Order amount exceeds Java long')
        if stock is None and (rows is None or 'm' not in order):
            raise ValueError('Only snapshot subsets can omit stock')
        if 'm' not in order:
            if rows is None:
                raise ValueError('Missing synthetic recipes')
            check_rows(rows)
            external = set(order.get('e', ()))
        else:
            name = order['m']
            if name not in self.models:
                graph = json.loads(self.raw(name))

                def aggregate(entries):
                    counts = {}
                    for key, amount in entries:
                        counts[key] = counts.get(key, 0) + amount
                    return counts

                # Validate each full network once, including aggregated slot
                # amounts. The judge and the Java adapter use this same view.
                recipes = [(aggregate(a), aggregate(b)) for _, a, b in graph['recipes']]
                check_rows(recipes)
                self.models[name] = recipes, {k: int(n) for k, n in graph['stock']}, set(graph['external'])
            recipes, snapshot, external = self.models[name]
            if rows is None:
                rows = recipes
            else:
                if (len(set(rows)) != len(rows) or
                        any(type(i) is not int or not 0 <= i < len(recipes) for i in rows)):
                    raise ValueError('Duplicate or invalid network recipe ordinal')
                rows = [recipes[i] for i in rows]
                keys = {key for pair in rows for side in pair for key in side}
                external = external & keys
                if stock is None:
                    stock = {k: snapshot[k] for k in sorted(keys) if snapshot.get(k, 0) > 0}
        if order['t'] in external or (order['s'] is not None and not external.isdisjoint(stock)):
            raise ValueError('External resource used as target or explicit stock')
        return rows, {k: positive(v) for k, v in stock.items()}, external


def build(source, output):
    graphs = {p.name.removesuffix('.json.gz') for p in (source / 'graphs').glob('*.json.gz')}
    paths = sorted((source / 'inputs').glob('*.jsonl.gz'))
    if not paths:
        raise ValueError('Missing inputs')
    stargate = []
    prefixes = set()
    for path in paths:
        name = path.name.removesuffix('.jsonl.gz')
        dest = output / (name + '.cgpk')
        if name in ('catalogs', 'references'):
            raise ValueError('Reserved volume name ' + name)
        write(dest, shard_members(path, stargate), 2 << 20)
        table = QuestionVolume(dest)
        if table.info['prefix'] in prefixes:
            raise ValueError('Duplicate question IDs')
        prefixes.add(table.info['prefix'])
        graphs.update(m for _, _, m in table.info['schemas'] if m is not None)
        print(name, len(table), dest.stat().st_size, table.info['sha256'], flush=True)
    subset = source / 'stargate.txt'
    if subset.exists() and stargate != subset.read_text(encoding='utf-8').split():
        raise ValueError('Stargate IDs or order differ from the input flags')
    if graphs:
        path = output / 'catalogs.cgpk'
        write(path, catalog_members(source, graphs), 16 << 20)
        catalogs = Catalogs(path)
        for name in catalogs.hashes:
            catalogs.raw(name)
        print('catalogs', len(graphs), path.stat().st_size, flush=True)


def volumes(base=BASE):
    for path in sorted(base.glob('*.cgpk')):
        if path.stem not in ('catalogs', 'references'):
            yield path.stem, QuestionVolume(path)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base', type=Path, default=BASE)
    parser.add_argument('--build', type=Path, help='Source tree containing inputs/ and graphs/')
    parser.add_argument('--get', help='Read an order by ID')
    args = parser.parse_args()
    if args.build:
        build(args.build, args.base)
    else:
        for name, volume in volumes(args.base):
            if args.get:
                if args.get.startswith(volume.info['prefix']):
                    print(compact(volume.get(args.get)).decode())
                    break
            else:
                volume.verify()
                print(name, len(volume), volume.info['sha256'], flush=True)
        else:
            if args.get:
                raise SystemExit('Unknown question ID')
            catalog = Catalogs(args.base / 'catalogs.cgpk')
            for key in catalog.hashes:
                catalog.raw(key)
            print('catalogs', len(catalog.hashes))
