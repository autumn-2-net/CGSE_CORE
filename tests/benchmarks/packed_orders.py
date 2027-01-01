# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Run explicitly selected v2 IDs, passing only original ordered models to Java."""
import argparse
import collections
import io
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile

TESTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TESTS))
from corpus_store import LABELS
from question_volume import BASE, GROUP, Catalogs, volumes


def locate(base, ids):
    """Resolve the whole selection before starting Java, without loading the models."""
    requested = set(ids)
    tables = {}
    for _, table in volumes(base):
        keys = requested.intersection(table.ids())
        if not keys.isdisjoint(tables):
            raise ValueError('Ambiguous question IDs across volumes')
        tables.update(dict.fromkeys(keys, table))
    if requested != tables.keys():
        raise ValueError('Unknown IDs ' + str(sorted(requested.difference(tables))))
    return tables


def select(tables, ids, batch_size):
    for start in range(0, len(ids), batch_size):
        batch = ids[start:start + batch_size]
        requests = collections.defaultdict(dict)
        for key in batch:
            requests[tables[key]][key] = None
        selected = {}
        for table, keys in requests.items():
            selected.update(zip(keys, table.select(keys), strict=True))
        for key in batch:
            yield selected[key]


def text(stream, value):
    data = str(value).encode()
    stream.write(struct.pack('>i', len(data)))
    stream.write(data)


def encoded_rows(rows):
    stream = io.BytesIO()
    stream.write(struct.pack('>i', len(rows)))
    for pair in rows:
        for side in pair:
            stream.write(struct.pack('>i', len(side)))
            for material, n in side.items():
                text(stream, material)
                stream.write(struct.pack('>q', n))
    return stream.getvalue()


def feed(stream, base, ids, batch_size=GROUP, *, tables=None):
    if tables is None:
        tables = locate(base, ids)
    catalogs = Catalogs(base / 'catalogs.cgpk')
    full = {}
    stream.write(struct.pack('>i', len(ids)))
    for order in select(tables, ids, batch_size):
        rows, stock, external = catalogs.expand(order)
        text(stream, order['id'])
        text(stream, order['t'])
        stream.write(struct.pack('>qi', int(order['q']), len(stock)))
        for material, n in stock.items():
            text(stream, material)
            text(stream, n)
        stream.write(struct.pack('>i', len(external)))
        for material in sorted(external):
            text(stream, material)
        # Preserve the existing independent-order wire protocol. Cache only
        # the immutable recipe bytes of shared full catalogs, never inventory.
        if order['r'] is None:
            name = order['m']
            if name not in full:
                full[name] = encoded_rows(rows)
            stream.write(full[name])
        else:
            stream.write(encoded_rows(rows))


def check_results(results, ids, judge):
    columns = results.readline().rstrip('\r\n').split('\t')
    if columns[:2] != ['id', 'decision']:
        raise ValueError('Invalid result header')
    pricing = columns.index('pricing_excludes') if 'pricing_excludes' in columns else None
    for key, line in zip(ids, results, strict=True):
        row = line.rstrip('\r\n').split('\t')
        if len(row) != len(columns) or row[0] != key or row[1] not in LABELS:
            raise ValueError('Incomplete or reordered result for ' + key)
        if pricing is not None and row[pricing] not in ('true', 'false'):
            raise ValueError('Invalid pricing result for ' + key)
        if judge is not None:
            truth = judge.truth(key)
            if truth == 'SAT' and pricing is not None and row[pricing] == 'true':
                raise ValueError(f'{key}: pricing contradicts a known feasible order')
            decision = row[1]
            if 'UNKNOWN' not in (decision, truth) and decision != truth:
                raise ValueError(f'{key}: {decision} contradicts {truth}')


def run(command, base, ids, batch_size, judge, output):
    tables = locate(base, ids)
    # Stream to one JVM under pipe backpressure. Its independent TSV sink
    # avoids a two-pipe deadlock and keeps large bills out of Python's heap.
    with tempfile.TemporaryFile(mode='w+', encoding='utf-8') as results:
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=results) as process:
            try:
                with process.stdin as stream:
                    feed(stream, base, ids, batch_size, tables=tables)
            except BaseException:
                process.kill()
                raise
        if process.returncode:
            raise subprocess.CalledProcessError(process.returncode, command)
        references = None
        if judge:
            from review_volume import Review
            references = Review(base / 'references.cgpk')
        results.seek(0)
        check_results(results, ids, references)
        results.seek(0)
        shutil.copyfileobj(results, output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('ids', nargs='*')
    parser.add_argument('--ids', type=Path, dest='id_file', help='UTF-8 file of whitespace-separated IDs')
    parser.add_argument('--batch-size', type=int, default=GROUP, help='Questions decoded per batch')
    parser.add_argument('--base', type=Path, default=BASE)
    parser.add_argument('--cp', help='Compiled planner and PackedOrders classes')
    parser.add_argument('--java', default='java')
    parser.add_argument('--work', type=int, default=1_000_000, help='Base work allowance per worker')
    parser.add_argument('--fixed-work', action='store_true', help='Use --work as the total allowance at every width')
    parser.add_argument('--time-ms', type=int, default=0, help='Optional wall limit per order, zero disables it')
    parser.add_argument('--mib', type=int, default=256)
    parser.add_argument('--workers', type=int, default=0, help='0 steps synchronously, positive uses the scheduler')
    parser.add_argument('--judge', action='store_true', help='After Java exits, reject contradictory decisions')
    parser.add_argument('--check-pricing', action='store_true',
                        help='Independently run quantity pricing to completion and check for contradictions')
    metrics = parser.add_mutually_exclusive_group()
    metrics.add_argument('--no-metrics', action='store_true', help='Disable optional statistics')
    metrics.add_argument('--profile', type=Path, help='Write per-order service and revision tables to a NEW directory')
    parser.add_argument('--disable', action='append', default=[], metavar='ALGORITHM', help='Disable an optional service (repeatable)')
    args = parser.parse_args()
    if args.time_ms < 0:
        parser.error('Time cannot be negative')
    if args.work <= 0 or args.mib <= 0 or args.workers < 0 or args.batch_size <= 0:
        parser.error('Positive work/memory/batch size and a nonnegative worker count are required')
    if args.id_file is not None:
        if args.ids:
            parser.error('Choose either positional IDs or --ids')
        args.ids = args.id_file.read_text(encoding='utf-8-sig').split()
    if not args.ids:
        parser.error('Select at least one question ID')
    if not args.cp:
        parser.error('Provide --cp containing the Java test driver and planner')
    command = [args.java, '-ea', f'-XX:ActiveProcessorCount={max(1, args.workers)}',
               '-cp', args.cp, 'org.cgse.core.PackedOrders']
    if args.check_pricing:
        command.append('--check-pricing')
    if args.workers > 1 and not args.fixed_work:
        command.append('--scale-work')
    if args.time_ms:
        command.extend(['--time-ms', str(args.time_ms)])
    command.extend([str(args.work), str(args.mib << 20), str(args.workers)])
    if args.no_metrics or args.profile or args.disable:
        command.extend(['false' if args.no_metrics else 'true', str(args.profile or ''), *args.disable])
    run(command, args.base, args.ids, args.batch_size, args.judge, sys.stdout)


if __name__ == '__main__':
    main()
