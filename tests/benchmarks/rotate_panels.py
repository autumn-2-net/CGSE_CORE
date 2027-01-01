# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Draw two disjoint size-biased V2 panels using question data alone."""
import argparse
from collections import Counter
from pathlib import Path
import random

from packed_orders import BASE, Catalogs, volumes

PANELS = Path(__file__).with_name('panels')


def draw(tables, catalogs, used, seed, per_family, pool_size, per_network):
    rng = random.Random(seed)
    panels = []
    counts = Counter()
    for name, table in tables:
        if table.info['prefix'] not in ('E', 'H', 'K'):
            continue
        available = [key for key in table.ids() if key not in used]
        sample = rng.sample(available, min(pool_size, len(available)))
        entries = []
        for order in table.select(sample):
            recipes = order['r'] if order['r'] is not None else catalogs.expand(order)[0]
            entries.append((order['id'], len(recipes), order.get('m')))
        entries.sort(key=lambda row: -row[1])
        # Bias the first part towards large networks. Thin the remainder
        # uniformly to include smaller orders with the same family label.
        picked = []
        reserve = []
        for row in entries:
            key, _, model = row
            if model and counts[model] >= per_network:
                continue
            if len(picked) >= per_family * 3 // 5 and rng.randrange(4):
                reserve.append(row)
                continue
            picked.append(key)
            counts[model] += 1
            if len(picked) == per_family:
                break
        for key, _, model in reserve:
            if len(picked) == per_family:
                break
            if not model or counts[model] < per_network:
                picked.append(key)
                counts[model] += 1
        if len(picked) != per_family:
            raise ValueError(f'{name} has too few eligible orders. Increase --pool or use a smaller panel.')
        panels.extend(picked)
        used.update(picked)
    if len(panels) != 3 * per_family or len(set(panels)) != len(panels):
        raise ValueError('Expected three distinct V2 question families')
    rng.shuffle(panels)
    return panels


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('destination', type=Path, help='New .txt panels go here. Prior panels are excluded.')
    parser.add_argument('--seed', required=True, help='New round identifier')
    parser.add_argument('--exclude', type=Path, action='append', default=[], help='Prior ID file or directory of .ids/.txt files')
    parser.add_argument('--base', type=Path, default=BASE)
    parser.add_argument('--size', type=int, default=24, help='Orders per family and panel')
    parser.add_argument('--pool', type=int, default=160, help='Sampled models per family')
    parser.add_argument('--per-network', type=int, default=6, help='Maximum uses of the same tagged network per panel')
    args = parser.parse_args()
    if min(args.size, args.pool, args.per_network) < 1 or args.size > args.pool:
        parser.error('Use positive sizes and a pool at least as large as --size')
    if Path(args.seed).name != args.seed or not args.seed:
        parser.error('Use a filename component for the seed')
    used = set()
    for path in [PANELS, args.destination, *args.exclude]:
        if path == args.destination and not path.exists():
            continue
        files = (p for p in path.iterdir() if p.suffix in ('.txt', '.ids')) if path.is_dir() else [path]
        for file in files:
            used.update(file.read_text(encoding='utf-8-sig').split())
    args.destination.mkdir(parents=True, exist_ok=True)
    tables = list(volumes(args.base))
    catalogs = Catalogs(args.base / 'catalogs.cgpk')
    results = {}
    for role in ('tune', 'blind'):
        seed = f'{args.seed}-{role}'
        path = args.destination / f'{seed}.txt'
        if path.exists():
            parser.error(f'{path} already exists. Use a new round identifier.')
        results[path] = draw(tables, catalogs, used, seed, args.size, args.pool, args.per_network)
    for path, keys in results.items():
        with path.open('x', encoding='utf-8', newline='\n') as out:
            out.write('\n'.join(keys) + '\n')
        print(path, len(keys))


if __name__ == '__main__':
    main()
