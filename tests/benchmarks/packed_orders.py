# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Run explicitly selected v2 IDs, passing only original ordered models to Java."""
import argparse
import csv
import io
from pathlib import Path
import struct
import subprocess
import sys
import tempfile

TESTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TESTS))
from question_volume import BASE, Catalogs, volumes


def feed(stream, base, ids):
    def put(fmt, n):
        stream.write(struct.pack('>' + fmt, n))

    def text(value):
        data = str(value).encode()
        put('i', len(data))
        stream.write(data)

    requested = set(ids)
    by_id = {}
    for _, table in volumes(base):
        keys = requested.intersection(table.ids())
        if keys:
            by_id.update(zip(keys, table.select(keys), strict=True))
    if requested != by_id.keys():
        raise ValueError('Unknown IDs ' + str(requested.difference(by_id)))
    catalogs = Catalogs(base / 'catalogs.cgpk')
    put('i', len(ids))
    for key in ids:
        order = by_id[key]
        rows, stock, external = catalogs.expand(order)
        text(key)
        text(order['t'])
        put('q', int(order['q']))
        put('i', len(stock))
        for material, n in stock.items():
            text(material)
            text(n)
        put('i', len(external))
        for material in sorted(external):
            text(material)
        put('i', len(rows))
        for pair in rows:
            for side in pair:
                put('i', len(side))
                for material, n in side.items():
                    text(material)
                    put('q', n)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('ids', nargs='+')
    parser.add_argument('--base', type=Path, default=BASE)
    parser.add_argument('--cp', help='Compiled planner and PackedOrders classes')
    parser.add_argument('--java', default='java')
    parser.add_argument('--work', type=int, default=1_000_000)
    parser.add_argument('--mib', type=int, default=256)
    parser.add_argument('--workers', type=int, default=0, help='0 steps synchronously, positive uses the scheduler')
    parser.add_argument('--judge', action='store_true', help='After Java exits, reject contradictory decisions')
    args = parser.parse_args()
    if args.work <= 0 or args.mib <= 0 or args.workers < 0:
        parser.error('Positive work/memory and a nonnegative worker count are required')
    if not args.cp:
        parser.error('Provide --cp containing the Java test driver and planner')
    command = [args.java, '-ea', f'-XX:ActiveProcessorCount={max(1, args.workers)}',
               '-cp', args.cp, 'org.cgse.core.PackedOrders', str(args.work), str(args.mib << 20), str(args.workers)]
    with tempfile.TemporaryFile() as stream:
        feed(stream, args.base, args.ids)
        stream.seek(0)
        result = subprocess.run(command, stdin=stream, stdout=subprocess.PIPE, check=True, text=True)
    rows = list(csv.DictReader(io.StringIO(result.stdout), delimiter='\t'))
    if [r['id'] for r in rows] != args.ids:
        raise ValueError('Incomplete or reordered results')
    sys.stdout.write(result.stdout)
    if args.judge:
        from review_volume import Review
        judge = Review(args.base / 'references.cgpk')
        for row in rows:
            truth = judge.get(row['id'])['truth']
            decision = row['decision']
            if 'UNKNOWN' not in (decision, truth) and decision != truth:
                raise ValueError(f"{row['id']}: {decision} contradicts {truth}")


if __name__ == '__main__':
    main()
