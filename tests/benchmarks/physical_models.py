# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Witness-first physical networks for differential planning benchmarks.

There are three separate representations. A genome constructs a sequence
of concrete firings. Erasing the choices yields a scrambled solver input.
Replay checks the private certificate against *that input*, independently
of all construction functions. Nothing from the certificate goes on stdin.
"""
from __future__ import annotations

import hashlib
import json
from collections import Counter
from dataclasses import dataclass
from math import lcm
from random import Random
from typing import Iterator

ARITY = dict(make=0, batch=0, weave=0, chain=2, parallel=2, share=2,
             feedback=1, either=2, cross=2, exchange=2)
LEAVES = [op for op in ARITY if ARITY[op] == 0]
BRANCHES = [op for op in ARITY if ARITY[op] != 0]
MAX = (1 << 63) - 1
ZERO = (0, 0)
PREPAID, EXCESS, RESCALE, SUBSTITUTE, DEEP_GAPS = 1, 2, 4, 8, 16
CIRCULATION, RESIDUE = 32, 64


@dataclass(frozen=True)
class Node:
    op: str
    seed: int
    children: tuple[Node, ...] = ()

    def __post_init__(self):
        if ARITY[self.op] != len(self.children):
            raise ValueError("operator arity")

    def walk(self, path=()) -> Iterator[tuple[tuple[int, ...], Node]]:
        yield path, self
        for i, child in enumerate(self.children):
            yield from child.walk(path + (i,))

    def replace(self, path, sub):
        if not path:
            return sub
        children = list(self.children)
        children[path[0]] = children[path[0]].replace(path[1:], sub)
        return Node(self.op, self.seed, tuple(children))

    def encode(self):
        return [self.op, self.seed, *(c.encode() for c in self.children)]

    @staticmethod
    def decode(data):
        return Node(data[0], data[1], tuple(map(Node.decode, data[2:])))


def tree(rng, depth, op=None):
    """Depth bounds the generated workload, never the solver."""
    if op is None:
        op = rng.choice(LEAVES if not depth or rng.random() < .28 else BRANCHES)
    return Node(op, rng.getrandbits(32),
                tuple(tree(rng, max(0, depth - 1)) for _ in range(ARITY[op])))


@dataclass(frozen=True)
class Genome:
    root: Node
    units: int
    copies: int
    order: int
    variation: int = 0

    def encode(self):
        base = [self.root.encode(), self.units, self.copies, self.order]
        return base + ([self.variation] if self.variation else [])

    @staticmethod
    def decode(data):
        return Genome(Node.decode(data[0]), *data[1:])


@dataclass(frozen=True)
class Rule:
    # The first entry of a slot is the concrete choice in the planted run.
    inputs: tuple[tuple[tuple[str, int], ...], ...]
    outputs: tuple[tuple[str, int], ...]


@dataclass(frozen=True)
class Trace:
    result: str
    steps: tuple[Rule, ...]
    unused: tuple[Rule, ...] = ()


def plus(*values):
    return tuple(map(sum, zip(*values)))


def fees(amounts):
    return tuple(((k, n),) for k, n in zip(("R", "B"), amounts) if n)


def take(*keys):
    return tuple(((k, 1),) for k in keys)


def route(key, *others):
    return (tuple((k, 1) for k in (key, *others)),)


def fire(inputs, *keys):
    return Rule(inputs, tuple((k, 1) for k in keys))


class Plant:
    """Each subtrace transforms q tokens at its entry into q at its exit.

    Additional ports are shared pools, returned catalysts and independently
    priced raw materials. A branch can consume feed at different points in
    time. Initial quantities are recovered only after assembling the trace.
    """
    def __init__(self):
        self.prices = {"R": (1, 0), "B": (0, 1)}
        self.sources = set(self.prices)

    def key(self, price=ZERO, source=False):
        result = "v" + str(len(self.prices))
        self.prices[result] = price
        if source:
            self.sources.add(result)
        return result

    def emit(self, node: Node, feed: str, q: int) -> Trace:
        op, children, rng = node.op, node.children, Random(node.seed)
        incoming = self.prices[feed]
        if op == "chain":
            a = self.emit(children[0], feed, q)
            b = self.emit(children[1], a.result, q)
            return Trace(b.result, a.steps + b.steps, a.unused + b.unused)
        if op == "feedback":
            # Feeding all q entries first would borrow q catalysts. Plant
            # one complete turn and close the marking before the next one.
            open_key, busy, x = self.key(source=True), self.key(), self.key(incoming)
            n = rng.randint(1, 4)
            opening = fire(take(feed) + (((open_key, n),),), busy, x)
            body = self.emit(children[0], x, 1)
            out = self.key(self.prices[body.result])
            closing = Rule(take(body.result, busy), ((out, 1), (open_key, n)))
            return Trace(out, ((opening,) + body.steps + (closing,)) * q, body.unused)
        if op == "either":
            # The two suppliers have the same potential but different
            # physical prerequisites. Finite private ports can force a mix.
            k = rng.randint(1, max(1, q - 1))
            a = self.emit(children[0], feed, k)
            b = self.emit(children[1], feed, max(1, q - k))
            left, right = self.prices[a.result], self.prices[b.result]
            common = tuple(map(max, zip(left, right)))
            out = self.key(common)
            limited = rng.choice((True, False))
            def finish(trace, price):
                gate = take(self.key(source=True)) if limited else ()
                extra = tuple(x - y for x, y in zip(common, price))
                return fire(take(trace.result) + fees(extra) + gate, out)
            r1, r2 = finish(a, left), finish(b, right)
            active = a.steps + (r1,) * k
            unused = a.unused + b.unused
            if k == q:
                unused += b.steps + (r2,)
            else:
                active += b.steps + (r2,) * (q - k)
            return Trace(out, active, unused)
        if op in ("parallel", "share", "cross", "exchange"):
            x, y = self.key(incoming), self.key()
            a = self.emit(children[0], x, q)
            b = self.emit(children[1], y, q)
            left, right = a.result, b.result
            out = self.key(plus(self.prices[left], self.prices[right]))
            prefix = (fire(take(feed), x, y),) * q
            mid = a.steps + b.steps
            if op == "share":
                # A flexible consumer competes with a dedicated channel.
                # The raw pool is shared across nested instances too.
                u, v = "U", "V"
                self.prices[u] = self.prices[v] = ZERO
                self.sources.update((u, v))
                if rng.getrandbits(1):
                    u, v = v, u
                l, r = self.key(self.prices[left]), self.key(self.prices[right])
                mid += (fire(take(left) + route(u, v), l),) * q
                mid += (fire(take(right, v), r),) * q
                left, right = l, r
            if op == "cross":
                # Opposite arms exchange co-products through two independent
                # joins. No recipe can complete the diamond on its own.
                l, r, i, j = self.key(self.prices[left]), self.key(self.prices[right]), self.key(), self.key()
                mid += (fire(take(left), l, i),) * q + (fire(take(right), r, j),) * q
                left, right = self.key(self.prices[left]), self.key(self.prices[right])
                mid += (fire(take(l, j), left),) * q + (fire(take(r, i), right),) * q
            if op == "exchange":
                # Coupled feedback. A flexible first dispatch must leave the
                # second seed available until both branches have been paid.
                a0, b0 = self.key(source=True), self.key(source=True)
                a1, b1 = self.key(self.prices[left]), self.key(self.prices[right])
                l, r = self.key(), self.key()
                turn = (fire(take(left) + route(a0, b0), a1, l),
                        fire(take(right, b0, l), b1, r),
                        fire(take(a1, b1, r), out, a0, b0))
                return Trace(out, prefix + mid + turn * q, a.unused + b.unused)
            tail = (fire(take(left, right), out),) * q
            return Trace(out, prefix + mid + tail, a.unused + b.unused)

        charge = rng.randrange(4), rng.randrange(4)
        out = self.key(plus(incoming, charge))
        if op == "make":
            return Trace(out, (fire(take(feed) + fees(charge), out),) * q)

        if op == "batch":
            # Coin change with no fractional firing. Require both consuming
            # and returning m units. Colourless waste cannot meet the join.
            columns = [[rng.randint(3, 19)] for _ in range(rng.randint(2, 4))]
        elif op == "weave":
            # Correlated integer equalities. All coordinates must balance
            # simultaneously, including those with sparse support.
            n = rng.randint(3, 8)
            columns = [[rng.randint(1, 9) if i == j or rng.random() < .45 else 0
                        for i in range(n)] for j in range(n)]
        else:
            raise ValueError(op)
        runs = [rng.randint(1, 4) for _ in columns]
        totals = [sum(k * v for k, v in zip(runs, row)) for row in zip(*columns)]
        take_keys = [self.key() for _ in totals]
        paid_keys = [self.key() for _ in totals]
        marker = self.key(self.prices[out])
        def ports(keys, vector):
            return tuple((k, n) for k, n in zip(keys, vector) if n)
        def required(keys, vector):
            return tuple((p,) for p in ports(keys, vector))
        start = Rule(take(feed) + fees(charge), ((marker, 1),) + ports(take_keys, totals))
        body = tuple(Rule(required(take_keys, col), ports(paid_keys, col))
                     for col, k in zip(columns, runs) for _ in range(k))
        end = fire(take(marker) + required(paid_keys, totals), out)
        return Trace(out, ((start,) + body + (end,)) * q)


def construct(genome: Genome):
    """Build the physical trace, invert the prefix minima, then hide the trace."""
    if genome.units <= 0 or genome.copies <= 0:
        raise ValueError("positive order required")
    plant = Plant()
    trace = plant.emit(genome.root, "R", genome.units)
    plant.prices["T"] = plus(plant.prices[trace.result], (0, 1))
    steps = trace.steps + (fire(take(trace.result, "B"), "T"),) * genome.units

    # Prefix inversion: for a body with net change d, the most expensive
    # run of each key is the first or last copy according to the sign of d.
    balance, need = Counter(), Counter()
    for r in steps:
        for slot in r.inputs:
            key, n = slot[0]
            balance[key] -= n
            need[key] = max(need[key], -balance[key])
        for key, n in r.outputs:
            balance[key] += n
    stock = {k: n + max(0, -(genome.copies - 1) * balance[k])
             for k, n in need.items() if n > 0 or balance[k] < 0}
    if set(stock) - plant.sources or balance["T"] != genome.units:
        raise ValueError("borrowed intermediate")

    rng = Random(genome.order)
    anonymous = ["m" + str(i) for i in range(len(plant.prices) - 1)]
    rng.shuffle(anonymous)
    names = dict(zip(sorted(set(plant.prices) - {"T"}), anonymous))
    names["T"] = "T"

    def shuffled(pairs):
        pairs = list(pairs)
        rng.shuffle(pairs)
        return {names[k]: n for k, n in pairs}

    catalog = list(dict.fromkeys(steps + trace.unused))
    rng.shuffle(catalog)
    lookup, rules = {}, []
    for r in catalog:
        ports = list(r.inputs)
        rng.shuffle(ports)
        lookup[r] = [len(rules), [names[p[0][0]] for p in ports]]
        rules.append([shuffled(r.outputs)] + [shuffled(p) for p in ports])

    record = {
        "genome": genome.encode(),
        "problem": {"n": genome.units * genome.copies, "stock": shuffled(stock.items()), "rules": rules},
        "proof": {
            "raw": [names["R"], names["B"]],
            "prices": {names[k]: list(v) for k, v in plant.prices.items()},
            "turn": [lookup[r] for r in steps], "copies": genome.copies,
        },
    }
    if genome.variation:
        perturb(record, genome.variation, Random(genome.order ^ 0xF04AE25))
    certify(record)
    return record


def perturb(record, flags, rng):
    """Vary an already planted order without weakening its certificate."""
    problem, proof = record["problem"], record["proof"]
    rules, stock = problem["rules"], problem["stock"]
    prices, turn, copies = proof["prices"], proof["turn"], proof["copies"]
    produced = {k for out, *_ in rules for k in out}
    if flags & PREPAID:
        # Manufacture a real prefix before the order. Copies can be split
        # this way when the prefix has no negative net internal resources.
        # All later prefixes still have at least their old opening balance
        # for internal keys. Source inputs only decrease over time.
        delta = Counter()
        cut, balance, eligible = 0, None, 0
        for i, (step, chosen) in enumerate(turn):
            out, *slots = rules[step]
            if "T" in out:
                break
            for slot, key in zip(slots, chosen):
                delta[key] -= slot[key]
            delta.update(out)
            if copies > 1 and any(v < 0 and k in produced for k, v in delta.items()):
                continue
            if any(stock[k] + delta[k] * copies < 1 for k in proof["raw"]):
                continue
            eligible += 1
            if rng.randrange(eligible) == 0:
                cut, balance = i + 1, delta.copy()
        if cut:
            for k, v in balance.items():
                n = stock.get(k, 0) + v * copies
                if n:
                    stock[k] = n
                else:
                    stock.pop(k, None)
            proof["turn"] = turn = turn[cut:]
    if flags & EXCESS:
        # Additional unpriced output makes zero internal surplus a
        # potentially impossible target. Leave every consumer unchanged.
        consumed = {k for _, *ports in rules for slot in ports for k in slot}
        active = sorted({i for i, _ in turn})
        choices = [(i, k) for i in active for k in rules[i][0]
                   if k in consumed and not any(prices[k])]
        if choices:
            rng.shuffle(choices)
            for i, k in choices[:rng.randint(1, min(4, len(choices)))]:
                rules[i][0][k] += rng.randint(1, 5)
    if flags & RESCALE:
        # Change measuring units on an arbitrary subset of the zero price
        # coordinates, including the two sides of a flexible slot.
        factors = {k: rng.choice([1, 1, 2, 7, 64, 1000]) for k, p in prices.items() if not any(p)}
        for quantities in [stock, *(port for rule in rules for port in rule)]:
            for k in quantities:
                quantities[k] *= factors.get(k, 1)
    if flags & SUBSTITUTE:
        # A short but more expensive supplier for a priced intermediate
        # or the requested item. Include it in the dual check and conceal
        # its position among the other recipes.
        keys = sorted(k for k in produced if any(prices[k]))
        rng.shuffle(keys)
        for k in keys[:rng.randint(1, min(len(keys), 3))]:
            rate = rng.randint(1, 5)
            cost = [rate * p for p in prices[k]]
            cost[rng.randrange(2)] += rng.randint(1, 4)
            extra = [{k: rate}] + [{raw: n} for raw, n in zip(proof["raw"], cost) if n]
            at = rng.randrange(len(rules) + 1)
            rules.insert(at, extra)
            proof["turn"] = turn = [[i + (i >= at), picks] for i, picks in turn]

    if flags & CIRCULATION:
        circulate(rules, stock, prices, proof, rng)

    if flags & DEEP_GAPS:
        # Still only one or two missing types, but vary each amount
        # independently, up to the entire available stock of the raw.
        proof["gaps"] = [rng.choice((1, n, (n + 1) // 2, rng.randint(1, n)))
                         for n in (stock[k] for k in proof["raw"])]

    if flags & RESIDUE:
        # Change units on internal goods and leave a positive fraction of
        # a lot in storage. No move can spend the residue. Work on unpriced
        # goods only so the same two independent lower bounds remain tight.
        # Edit each port once, even for a good common to several slots.
        keys = sorted({k for out, *_ in rules for k in out if not any(prices[k])})
        units = {k: rng.choice((3, 5, 9, 16, 72, 1000)) for k in keys if rng.randrange(4)}
        for rule in rules:
            for port in rule:
                for k in port:
                    if k in units:
                        port[k] *= units[k]
        for k, unit in units.items():
            stock[k] = stock.get(k, 0) * unit + rng.randrange(1, unit)


def circulate(rules, stock, prices, proof, rng):
    """Couple distant branches with one or two closed material flows.

    Assign the same total flow to both ends of an arc even when the
    incident recipes have different run counts. Distinct arcs may carry
    the same material, making it possible to spend a later input early.
    Recover the minimal initial balances for the chosen order by replay.
    """
    counts = Counter(i for i, _ in proof["turn"])
    if len(counts) < 2:
        return
    required, produced = {}, {}
    for _ in range(rng.randint(1, 2)):
        vertices = rng.sample(sorted(counts), rng.randint(2, len(counts)))
        labels = []
        for j in range(rng.randint(2, len(vertices))):
            key = "m" + str(len(prices) - 1)
            prices[key] = [0, 0]
            labels.append(key)
        for j, v in enumerate(vertices):
            u = vertices[j - 1]
            key = labels[j] if j < len(labels) else rng.choice(labels)
            amount = rng.randint(1, 3) * lcm(counts[u], counts[v])
            required.setdefault(v, Counter())[key] += amount // counts[v]
            produced.setdefault(u, Counter())[key] += amount // counts[u]
    for i, extra in produced.items():
        rules[i][0].update(extra)
        rules[i].extend({k: v} for k, v in required[i].items())
    steps, held, need = [], Counter(), Counter()
    for i, choices in proof["turn"]:
        steps.append([i, choices + list(required.get(i, {}))])
        for k, v in required.get(i, {}).items():
            held[k] -= v
            need[k] = max(need[k], -held[k])
        held.update(produced.get(i, {}))
    if any(held.values()):
        raise ValueError("unbalanced added flow")
    stock.update({k: v for k, v in need.items() if v > 0})
    proof["turn"] = steps


def certify(record):
    """Independent replay. Does not call the generator or CGSE.

    Affine stock at every prefix proves all iterations between the two
    endpoints. Conservation potentials are checked even on unused routes,
    against the least payment over *each* slot, avoiding a Cartesian product.
    Two unit raw directions and no other priced raw material certify the
    componentwise optimum among bills restricted to raw materials.
    """
    problem, proof = record["problem"], record["proof"]
    rules, stock, target = problem["rules"], problem["stock"], problem["n"]
    prices, copies = proof["prices"], proof["copies"]
    if not proof["turn"] or type(copies) != int or not 0 < copies <= MAX:
        raise ValueError("invalid sequence")
    if any(len(p) != 2 or any(type(v) != int or v < 0 for v in p) for p in prices.values()):
        raise ValueError("nonnegative integer prices required")
    def validate(d):
        if not d or any(k not in prices or not k.isalnum() or type(v) != int or not 0 < v <= MAX
                        for k, v in d.items()):
            raise ValueError("invalid material or count")
    validate(stock)
    validate({"T": target})
    if stock.get("T", 0) > 0:
        raise ValueError("target initially available")
    produced = set()
    for outputs, *slots in rules:
        validate(outputs)
        produced.update(outputs)
        if not slots:
            raise ValueError("missing slots")
        for slot in slots:
            validate(slot)
            if "T" in slot:
                raise ValueError("target is not a sink")
        for axis in (0, 1):
            cost = sum(min(prices[k][axis] * v for k, v in slot.items()) for slot in slots)
            gain = sum(prices[k][axis] * v for k, v in outputs.items())
            if cost < gain:
                raise ValueError("invalid dual bound")
    if len(proof["raw"]) != 2:
        raise ValueError("expected two raw coordinates")
    for axis, raw in enumerate(proof["raw"]):
        if raw in produced or stock.get(raw, 0) == 0 or tuple(prices[raw]) != ((1, 0), (0, 1))[axis]:
            raise ValueError("not a private raw coordinate")
        total = sum(n * prices[k][axis] for k, n in stock.items())
        if total != target * prices["T"][axis]:
            raise ValueError("loose bound")
    if any(any(p) and k not in produced and k not in proof["raw"] for k, p in prices.items()):
        raise ValueError("unaccounted raw source")

    if "gaps" in proof:
        gaps = proof["gaps"]
        if len(gaps) != 2 or any(type(n) != int or not 1 <= n <= stock[k]
                                 for k, n in zip(proof["raw"], gaps)):
            raise ValueError("invalid requested deficits")

    def replay(initial):
        inv = Counter(initial)
        for step, chosen in proof["turn"]:
            if type(step) != int or not 0 <= step < len(rules):
                raise ValueError("bad binding")
            output, *slots = rules[step]
            if len(chosen) != len(slots):
                raise ValueError("missing binding")
            for slot, key in zip(slots, chosen):
                if key not in slot or inv[key] < slot[key]:
                    raise ValueError("bad slot or negative physical prefix")
                inv[key] -= slot[key]
            inv.update(output)
            if any(inv[key] > MAX for key in output):
                raise ValueError("unrepresentable inventory")
        return inv

    after = replay(stock)
    if copies > 1:
        before_last = {k: stock.get(k, 0) + (copies - 1) * (after[k] - stock.get(k, 0))
                       for k in set(after) | set(stock)}
        if any(v < 0 or v > MAX for v in before_last.values()):
            raise ValueError("bad repetition")
        after = replay(before_last)
    if after["T"] != target:
        raise ValueError("wrong output")


MODES = ("funded", "one", "two")


def bill(record, mode):
    proof = record["proof"]
    return dict(zip(proof["raw"][:MODES.index(mode)], proof.get("gaps", (1, 1))))


def wire(record, mode, budget):
    """Only send a problem instance. The mode and original stock stay private."""
    p = record["problem"]
    gap = bill(record, mode)
    stock = {k: n - gap.get(k, 0) for k, n in p["stock"].items()}
    def field(port):
        return ",".join(f"{k}={n}" for k, n in port.items() if n)
    return "\t".join((str(budget), str(p["n"]), field(stock),
                      *(";".join(map(field, rule)) for rule in p["rules"])))


def fingerprint(record):
    # Includes iteration order, which can affect search and scheduling.
    # Older corpora always remove exactly one unit. Keep those IDs stable.
    key = wire(record, "funded", 0)
    if "gaps" in record["proof"]:
        key += "\n" + dump(bill(record, "two"))
    return hashlib.sha256(key.encode()).hexdigest()


def dump(record):
    # Never sort keys. Preserve insertion order all the way into Java.
    return json.dumps(record, separators=(",", ":"))
