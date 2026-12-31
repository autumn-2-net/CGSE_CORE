"""Build and verify repository corpus volumes without running the solver."""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
import shutil

from cgpack import Pack, write
import corpus_store as cases

BASE = Path(__file__).resolve().parent
PACKED = BASE / 'packed'


def file_hash(path):
    with path.open('rb') as stream:
        value = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1 << 20), b''):
            value.update(chunk)
        return value.hexdigest()


def check_chunks(name, chunks, digest, size=None):
    value = hashlib.sha256()
    n = 0
    for chunk in chunks:
        n += len(chunk)
        value.update(chunk)
        yield chunk
    if (size is not None and size != n) or value.hexdigest() != digest:
        raise ValueError(f'Content mismatch at {name}')


def source_files(base, volume):
    if volume == 'captures':
        info = json.loads((base / 'datasets/index.json').read_bytes())
        for entry in info['files']:
            yield entry['path'], entry
    else:
        info = json.loads((base / 'oracles/provenance.json').read_bytes())
        for entry in info['items']:
            if entry.get('destination', '').startswith('oracles/inputs/'):
                yield entry['destination'], entry


def sources(base, volume):
    files = {}
    for name, entry in source_files(base, volume):
        previous = files.setdefault(name, entry)
        for key in ('sha256', 'bytes', 'gzip_bytes', 'gzip_sha256'):
            if previous.get(key) != entry.get(key):
                raise ValueError(f'Conflicting source manifest for {name}')
    return dict(sorted(files.items()))


def original(path, entry):
    if 'gzip_bytes' in entry:
        if path.stat().st_size != entry['gzip_bytes'] or file_hash(path) != entry['gzip_sha256']:
            raise ValueError(f'Gzip mismatch at {path}')
        stream = gzip.open(path, 'rb')
    else:
        stream = path.open('rb')
    with stream:
        yield from check_chunks(path, iter(lambda: stream.read(1 << 20), b''),
                                entry['sha256'], entry.get('bytes'))


def case_inputs(base):
    path = 'cases/manifest.json'
    raw = (base / path).read_bytes()
    manifest = json.loads(raw)
    expected = {x['path'] for x in manifest['cases']}
    actual = {x.relative_to(base).as_posix() for d in ['graph', 'count-model']
              for x in (base / 'cases' / d).rglob('*.json')}
    if expected != actual or len(expected) != len(manifest['cases']):
        raise ValueError('Missing, duplicate or unregistered cases')
    yield path, raw
    for e in manifest['cases']:
        if e['path'] != cases.case_path(e['kind'], e['id']):
            raise ValueError('Invalid source name')
        yield e['path'], (base / e['path']).read_bytes()


def encode_cases(base):
    source = case_inputs(base)
    name, raw = next(source)
    meta = json.loads(raw)
    encoded = cases.index_bytes(meta)
    if cases.original_json(cases.read_index(encoded, len(meta['cases']))) != raw:
        raise ValueError('Index round trip failed')
    yield cases.SCHEMA, encoded
    for i, (name, data) in enumerate(source):
        packed = cases.entry_bytes(json.loads(data))
        if cases.original_json(cases.decode_case(meta['cases'][i], packed)) != data:
            raise ValueError('Case round trip failed at ' + name)
        yield str(i), packed


def decoded_cases(store):
    yield 'cases/manifest.json', cases.original_json(store.manifest())
    for name in store.locations:
        yield name, cases.original_json(store.load(name))


def build(base, output, volume):
    if volume == 'cases':
        digest = cases.fingerprint(case_inputs(base))
        write(output / 'cases.cgpk', encode_cases(base), 2 << 20)
        if cases.fingerprint(decoded_cases(cases.CaseVolume(output / 'cases.cgpk'))) != digest:
            raise ValueError('Old and new corpus fingerprints disagree')
        (output / 'cases.sha256').write_bytes((digest + '\n').encode('ascii'))
        return
    files = sources(base, volume)
    root = base / 'datasets' if volume == 'captures' else base
    pattern = 'captures/**/*' if volume == 'captures' else 'oracles/inputs/**/*'
    if {p.relative_to(root).as_posix() for p in root.glob(pattern) if p.is_file()} != files.keys():
        raise ValueError(f'Unregistered or missing {volume}')
    members = ((name, original(root / name, entry)) for name, entry in files.items())
    write(output / (volume + '.cgpk'), members, (16 if volume == 'captures' else 8) << 20)


def verify(base, output, volume):
    path = output / (volume + '.cgpk')
    if volume == 'cases':
        store = cases.CaseVolume(path)
        digest = cases.fingerprint(decoded_cases(store))
        if digest != (output / 'cases.sha256').read_text('ascii').strip():
            raise ValueError('Case contents differ from the original dataset')
        print(volume, len(store.locations), store.pack.length, path.stat().st_size, digest, flush=True)
        return
    pack = Pack(path)
    files = sources(base, volume)
    if list(pack) != list(files):
        raise ValueError(f'Invalid directory for {volume}')
    for name, entry in files.items():
        for _ in check_chunks(name, pack.chunks(name), entry['sha256'], entry.get('bytes')):
            pass
    print(volume, len(files), pack.length, path.stat().st_size, file_hash(path), flush=True)


def export(base, output, volume, dest):
    """Recreate the old layout in a new tree for third-party consumers."""
    def target(name):
        path = dest / name
        if not path.resolve().is_relative_to(dest.resolve()):
            raise ValueError('Archive path leaves the destination')
        path.parent.mkdir(parents=True, exist_ok=True)
        return path

    path = output / (volume + '.cgpk')
    if volume == 'cases':
        for name, data in decoded_cases(cases.CaseVolume(path)):
            with target(name).open('xb') as stream:
                stream.write(data)
        return
    pack = Pack(path)
    captures = volume == 'captures'
    for index in (['datasets/index.json', 'datasets/scenarios.json'] if captures else ['oracles/provenance.json']):
        with target(index).open('xb') as stream:
            stream.write((base / index).read_bytes())
    for name, entry in sources(base, volume).items():
        file = target('datasets/' + name if captures else name)
        with pack.open(name) as reader, file.open('xb') as writer:
            if captures:
                with gzip.GzipFile(filename='', mode='wb', fileobj=writer, compresslevel=9, mtime=0) as stream:
                    shutil.copyfileobj(reader, stream, 1 << 20)
            else:
                shutil.copyfileobj(reader, writer, 1 << 20)
        if file_hash(file) != entry['gzip_sha256' if captures else 'sha256']:
            raise ValueError(f'Export differs from historical bytes at {name}. Check your zlib version.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['build', 'verify', 'export'])
    parser.add_argument('--base', type=Path, default=BASE)
    parser.add_argument('--packed', type=Path, default=PACKED)
    parser.add_argument('--dest', type=Path, help='New directory for export')
    parser.add_argument('--volume', choices=['captures', 'oracles', 'cases'], action='append')
    args = parser.parse_args()
    if args.action == 'export':
        if args.dest is None:
            parser.error('Supply a new --dest directory for export')
        args.dest.mkdir(parents=True, exist_ok=False)
    for vol in (args.volume or ['oracles', 'captures', 'cases']):
        if args.action == 'build':
            build(args.base, args.packed, vol)
        verify(args.base, args.packed, vol)
        if args.action == 'export':
            export(args.base, args.packed, vol, args.dest)
