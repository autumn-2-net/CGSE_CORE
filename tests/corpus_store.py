"""Logical test paths over CGPK. A loose tree remains importable for new data."""
import functools
import hashlib
import json
from pathlib import Path

from cgpack import Cursor, Pack, uint

LABELS = ('UNKNOWN', 'SAT', 'UNSAT')
SCHEMA = 'cgse-cases-1'


def compact(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode('utf-8')


def original_json(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + '\n').encode('utf-8')


def graph_bytes(model):
    """Number keys locally. Dict iteration order is part of the archived model."""
    names = set(model['stock']) | {model['target']}
    for recipe in model['recipes']:
        if 'slots' in recipe:
            return None
        names.update(recipe['inputs'])
        names.update(recipe['outputs'])
    ids = {name: i for i, name in enumerate(sorted(names))}
    buf = bytearray()

    def string(name):
        raw = name.encode('utf-8')
        uint(buf, len(raw))
        buf.extend(raw)

    def amounts(items):
        uint(buf, len(items))
        for key, count in items.items():
            uint(buf, ids[key])
            uint(buf, count)

    uint(buf, len(ids))
    for name in ids:
        string(name)
    uint(buf, ids[model['target']])
    uint(buf, model['amount'])
    amounts(model['stock'])
    uint(buf, len(model['recipes']))
    for recipe in model['recipes']:
        string(recipe['id'])
        amounts(recipe['inputs'])
        amounts(recipe['outputs'])
    return buf


def graph_model(src):
    def string():
        return src.take(src.uint()).decode('utf-8')

    def amounts():
        return {names[src.uint()]: src.uint() for _ in range(src.uint())}

    names = [string() for _ in range(src.uint())]
    return dict(target=names[src.uint()], amount=src.uint(), stock=amounts(),
                recipes=[dict(id=string(), inputs=amounts(), outputs=amounts()) for _ in range(src.uint())])


def entry_bytes(case):
    # Tag the label separately from the index so a bad reference cannot
    # silently turn an unresolved question into an assertion of infeasibility.
    label = LABELS.index(case['expected'])
    model = case['model']
    data = graph_bytes(model) if case['kind'] == 'graph' else None
    if data is None:
        # Preserve arbitrary precision numeric strings, nullable bounds and
        # slot semantics in their canonical representation.
        return bytes([label]) + compact([model, case['origins']])
    return bytes([label | 4]) + data + compact([model.get('external'), case['origins']])


def decode_case(entry, data):
    src = Cursor(data)
    flag = src.uint()
    if flag not in (0, 1, 2, 4, 5, 6) or LABELS[flag & 3] != entry['expected']:
        raise ValueError('Invalid packed label for ' + entry['id'])
    if flag & 4:
        model = graph_model(src)
        external, origins = json.loads(data[src.pos:])
        if external is not None:
            model['external'] = external
    else:
        model, origins = json.loads(data[src.pos:])
    if len(origins) != entry['origins']:
        raise ValueError('Missing source for ' + entry['id'])
    return dict(id=entry['id'], kind=entry['kind'], model=model, names=entry['names'],
                expected=entry['expected'], origins=origins, seed=entry['seed'],
                budget=entry['budget'], expectation_conflict=entry['expectation_conflict'])


def case_path(kind, identifier):
    return f'cases/{kind}/{identifier[:2]}/{identifier}.json'


def index_bytes(data):
    # The manifest is used even for --list. Keep its frequently accessed
    # fields apart from the high-entropy 32 byte digests.
    ids = bytearray()
    records = []
    for e in data['cases']:
        ids.extend(bytes.fromhex(e['id']))
        records.append([e[k] for k in ('kind', 'names', 'expected', 'expectation_conflict',
                                       'seed', 'budget', 'origins')])
    meta = compact([data['schema'], data['source_revision'], data['counts'], records])
    return bytes(ids) + meta


def read_index(data, size):
    if len(data) < 32 * size:
        raise ValueError('Truncated case index')
    schema, source_revision, counts, rows = json.loads(data[32 * size:])
    if len(rows) != size:
        raise ValueError('Case index length mismatch')
    entries = []
    for i, (kind, names, label, conflict, seed, budget, origins) in enumerate(rows):
        if kind not in ('graph', 'count-model') or label not in LABELS:
            raise ValueError('Invalid kind or reference')
        identifier = data[i * 32:i * 32 + 32].hex()
        entries.append(dict(id=identifier, kind=kind, names=names, expected=label,
                            expectation_conflict=conflict, seed=seed, budget=budget,
                            path=case_path(kind, identifier), origins=origins))
    return dict(schema=schema, source_revision=source_revision, cases=entries, counts=counts)


class CaseVolume:
    def __init__(self, path):
        self.pack = Pack(path)
        members = list(self.pack)
        if not members or members[0] != SCHEMA or members[1:] != [str(i) for i in range(len(members)-1)]:
            raise ValueError('Missing or out-of-order corpus members')
        self._index = self.pack.read(SCHEMA)
        index = self.manifest()
        self.locations = {v['path']: (str(i), v) for i, v in enumerate(index['cases'])}
        if len(self.locations) != len(members) - 1:
            raise ValueError('Duplicate case identifier')

    def manifest(self):
        return read_index(self._index, sum(1 for _ in self.pack) - 1)

    def load(self, name):
        number, entry = self.locations[name]
        return decode_case(entry, self.pack.read(number))


@functools.lru_cache(maxsize=1)
def volume(base):
    path = Path(base) / 'packed/cases.cgpk'
    return CaseVolume(path) if path.is_file() else None


def manifest(base):
    store = volume(base)
    return store.manifest() if store else json.loads((base / 'cases/manifest.json').read_bytes())


def load(base, name):
    store = volume(base)
    return store.load(name) if store else json.loads((base / name).read_bytes())


def raw(base, name):
    store = volume(base)
    if store and name.startswith(('cases/graph/', 'cases/count-model/')):
        return original_json(store.load(name))
    return (base / name).read_bytes().replace(b'\r\n', b'\n')


def fingerprint(entries):
    """Order-sensitive digest over every original logical filename and byte."""
    value = hashlib.sha256()
    for name, data in entries:
        value.update(name.encode('utf-8') + b'\0')
        value.update(hashlib.sha256(data).digest())
    return value.hexdigest()
