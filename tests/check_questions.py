"""Offline judge for the v2 volumes. No planner calls. Run with Python 3.10+."""
import argparse
import collections
import contextlib
import gzip
import hashlib
import json
from pathlib import Path
import re

from question_volume import BASE, LONG_MAX, Catalogs, positive, volumes
from review_volume import Review


def require(condition, what):
    if not condition:
        raise ValueError(what)


def contradiction(question, answer, recipes, stock, external):
    """Validate the supplied reason original stock is insufficient."""
    target, amount = question['t'], int(question['q'])
    require(len(answer['add']) == 1, 'Expected a single input deficit')
    raw, gap = next(iter(answer['add'].items()))
    require(raw != target and raw not in external and type(gap) is int and gap > 0, 'Invalid deficit')
    if 'cut' in answer:
        weights = answer['cut']

        def value(side):
            return sum(weights.get(k, 0) * v for k, v in side.items())

        require(target in weights and all(type(w) is int and w > 0 for w in weights.values())
                and not external.intersection(weights)
                and value(stock) < weights[target] * amount
                and all(value(a) >= value(b) for a, b in recipes), 'Invalid separating inequality')
    elif answer.get('closure'):
        reachable = set(stock) | external
        while True:
            before = len(reachable)
            for a, b in recipes:
                if a.keys() <= reachable:
                    reachable.update(b)
            if before == len(reachable):
                break
        require(target not in reachable, 'Target is reachable under Boolean relaxation')
    else:
        producers = collections.defaultdict(list)
        for index, (_, products) in enumerate(recipes):
            for k in products:
                producers[k].append(index)
        demand = collections.Counter({target: amount})
        visited = set()
        for index, key in answer.get('chain', []):
            require(type(index) is int and index not in visited and key not in external and producers[key] == [index],
                    'Producer was not forced')
            visited.add(index)
            a, b = recipes[index]
            count = -((stock.get(key, 0) - demand[key]) // b[key])
            require(count > 0, 'Unnecessary producer in lower bound')
            for k, qty in a.items():
                demand[k] += qty * count
        require(not producers[raw] and demand[raw] - stock.get(raw, 0) == gap, 'Invalid terminal bound')


def replay(question, answer, model):
    """Check a submitted word against a model expanded and validated by Catalogs."""
    recipes, stock, external = model
    target, amount = question['t'], positive(question['q'])
    require(question['id'] == answer['id'] and amount <= LONG_MAX and target not in external, 'Scope mismatch')
    require(all(n > 0 for n in stock.values()), 'Nonpositive stock')
    if answer['truth'] == 'UNKNOWN':
        require(not answer.get('w') and not answer.get('add'), 'Unexpected witness for unknown case')
        return
    extra = answer.get('add', {})
    require(answer['truth'] == ('UNSAT' if extra else 'SAT'), 'Missing or contradictory status')
    if extra:
        contradiction(question, answer, recipes, stock, external)
    balance = collections.Counter(stock)
    balance.update(extra)
    produced = 0
    for index, count in answer['w']:
        n = positive(count)
        require(type(index) is int and 0 <= index < len(recipes), 'Bad recipe ordinal')
        a, b = recipes[index]
        for key, cost in a.items():
            if key in external:
                continue
            # A repeated batch is affine. Check funding before both extreme
            # executions. Outputs from the current execution are not available.
            delta = b.get(key, 0) - cost
            require(balance[key] + min(0, (n - 1) * delta) >= cost, 'Unfunded input ' + key)
            balance[key] -= n * cost
        for key, qty in b.items():
            balance[key] += n * qty
        produced += n * b.get(target, 0)
    require(produced >= amount and balance[target] >= amount, 'Short delivery')


@contextlib.contextmanager
def output(dest, name):
    if dest is None:
        yield None
        return
    require(re.fullmatch(r'(inputs|reference|graphs|results)/[A-Za-z0-9_.-]+\.gz', name), 'Bad name')
    path = dest / name
    path.parent.mkdir(exist_ok=True)
    with path.open('xb') as sink, gzip.GzipFile(filename='', mode='wb', fileobj=sink, mtime=0) as file:
        yield file


def check(base, dest=None):
    if dest is not None:
        dest.mkdir(parents=True, exist_ok=False)
    catalogs = Catalogs(base / 'catalogs.cgpk')
    review = Review(base / 'references.cgpk')
    for name in catalogs.hashes:
        with output(dest, f'graphs/{name}.json.gz') as out:
            data = catalogs.raw(name)
            if out:
                out.write(data)
    seen, certified, aliases = set(), set(), []
    stats = collections.Counter()
    for name, table in volumes(base):
        digest = hashlib.sha256()
        expected = review.files[f'reference/{name}.jsonl.gz'][1]
        with output(dest, f'inputs/{name}.jsonl.gz') as out:
            for key, line in zip(expected, table.lines(), strict=True):
                digest.update(line)
                question = json.loads(line)
                require(key == question['id'] and key not in seen, 'Question order or ID collision ' + key)
                seen.add(key)
                answer = review._row(key, 'answers')
                try:
                    replay(question, answer, catalogs.expand(question))
                except ValueError as exc:
                    raise ValueError(f'{key}: {exc}') from exc
                if 'splits' in answer:
                    cert = review._row(key, 'proofs')
                    require(len(cert['forced']) == answer['splits'], 'Wrong certificate association ' + key)
                    certified.add(key)
                if question['f'] == 'stargate':
                    aliases.append(key)
                stats[answer['truth']] += 1
                if out:
                    out.write(line)
        require(digest.hexdigest() == table.info['sha256'], 'Changed questions in ' + name)
        print(name, len(table), 'orders replayed', flush=True)
    require(seen == review.ids() and certified == review.ids('proofs'), 'Orphan references')
    require(aliases == review.files['reference/stargate.jsonl.gz'][1], 'Wrong subset membership')
    for name, (_, _, expected) in review.files.items():
        digest = hashlib.sha256()
        with output(dest, name) as out:
            for line in review.lines(name):
                digest.update(line)
                if out:
                    out.write(line)
        require(digest.hexdigest() == expected, 'Changed references in ' + name)
    if dest:
        (dest / 'stargate.txt').write_bytes(''.join(k + '\n' for k in aliases).encode())
    print(dict(stats), len(certified), 'certificate records,', len(aliases), 'subset links')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base', type=Path, default=BASE)
    parser.add_argument('--export', type=Path, help='Also reconstruct the source tree in a new directory')
    args = parser.parse_args()
    check(args.base, args.export)
