# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Evolve hidden physical workloads, replay a sealed corpus or minimize a failure."""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import math
import os
import statistics
import subprocess
from collections import Counter
from dataclasses import replace
from pathlib import Path
from random import Random

from physical_models import (ARITY, BRANCHES, CIRCULATION, DEEP_GAPS, LEAVES, MODES, RESIDUE,
                             Genome, Node, bill, certify, construct, dump, fingerprint, tree, wire)


def population(seed, size, depth, distribution="normal"):
    """Fixed cohorts can be generated offline with no solver on the classpath."""
    rng = Random(seed)
    for i in range(size):
        if distribution == "interleaved":
            # Out-of-distribution challenge: force two distinct top-level
            # interactions, heavily asymmetric, with a larger repeated body.
            outer = ("exchange", "cross", "share", "either")[i % 4]
            left = tree(rng, depth, "feedback" if i % 3 == 0 else "either")
            right = tree(rng, 0, ("make", "weave", "batch")[i % 3])
            root = Node(outer, rng.getrandbits(32), (left, right))
            copies = (17, 65537, 1_000_000_007)[i % 3]
        else:
            root = tree(rng, depth, list(ARITY)[i % len(ARITY)])
            copies = rng.choice((1, 1, 1, 5, 37)) if distribution == "normal" else 1
        variation = 1 + i % 15 if distribution in ("varied", "scaled") else 0
        if distribution == "scaled":
            copies = rng.choice((17, 257, 65537, 1_000_000_007))
            variation |= DEEP_GAPS
        if distribution in ("circuits", "residue"):
            variation = CIRCULATION | (i % 16) | (DEEP_GAPS if i % 2 else 0)
            if distribution == "residue":
                variation |= RESIDUE
            copies = rng.choice((1, 3, 31, 65537))
        yield construct(Genome(root, rng.randint(2, 6), copies, rng.getrandbits(32), variation))


def mutations(a: Genome, b: Genome, rng, max_depth):
    """Subtree mutation, homologous crossover, new compositions and reorders."""
    node = a.root
    path, current = rng.choice(list(node.walk()))
    what = rng.randrange(8 if a.variation else 7)
    if what == 7:
        return replace(a, variation=(a.variation & (DEEP_GAPS | CIRCULATION | RESIDUE)) | rng.randint(1, 15))
    if what == 0:
        return replace(a, order=rng.getrandbits(32))
    if what == 1:
        return replace(a, units=rng.randint(1, 9), copies=rng.choice((1, 2, 5, 21, 127)))
    if what == 2:
        sub = Node(current.op, rng.getrandbits(32), current.children)
    elif what == 3:
        sub = tree(rng, min(2, max_depth - len(path)))
    elif what == 4:
        sub = rng.choice(list(b.root.walk()))[1]
    elif what == 5:
        op = rng.choice([k for k in BRANCHES if ARITY[k] == 2])
        sub = Node(op, rng.getrandbits(32), (current, rng.choice(list(b.root.walk()))[1]))
    else:
        sub = Node("feedback", rng.getrandbits(32), (current,))
    if any(len(path) + len(p) > max_depth for p, _ in sub.walk()):
        sub = tree(rng, 0)
    return replace(a, root=node.replace(path, sub))


def reductions(record):
    boundary = complexity(record)
    yield from (s for s in candidates(record) if complexity(s) < boundary)


def candidates(record):
    """Replant smaller trees, then delete unused rules and unused choices.

    Shape-preserving deletions retain the complete sequence and its prices.
    All candidates are replayed before being allowed anywhere near the JVM.
    """
    if not record.get("pruned"):
        genome = Genome.decode(record["genome"])
        for bit in (1, 2, 4, 8, DEEP_GAPS, CIRCULATION, RESIDUE):
            if bit & genome.variation:
                yield construct(replace(genome, variation=genome.variation ^ bit))
        for k in sorted({1, genome.copies // 2}):
            if 0 < k < genome.copies:
                yield construct(replace(genome, copies=k))
        for k in sorted({1, genome.units // 2, genome.units - 1}):
            if 0 < k < genome.units:
                yield construct(replace(genome, units=k))
        for path, node in genome.root.walk():
            for sub in (*node.children, Node("make", node.seed)):
                if sub != node:
                    yield construct(replace(genome, root=genome.root.replace(path, sub)))
    used = {}
    for idx, choices in record["proof"]["turn"]:
        for j, key in enumerate(choices):
            used.setdefault((idx, j), set()).add(key)
    active = {idx for idx, _ in record["proof"]["turn"]}
    for idx, rule in enumerate(record["problem"]["rules"]):
        if idx not in active:
            sub = copy.deepcopy(record)
            sub["pruned"] = True
            del sub["problem"]["rules"][idx]
            # Deepcopy can preserve shared move objects in a repeated body.
            sub["proof"]["turn"] = [[k - (k > idx), picks] for k, picks in record["proof"]["turn"]]
            live = {key for r in sub["problem"]["rules"] for port in r for key in port}
            sub["proof"]["prices"] = {k: v for k, v in sub["proof"]["prices"].items() if k in live}
            # Deleting the sole producer of a priced unused intermediate
            # would create a new priced raw key and invalidate the dual.
            try:
                certify(sub)
            except ValueError:
                continue
            yield sub
            continue
        for j, slot in enumerate(rule[1:]):
            for k in sorted(slot.keys() - used[(idx, j)]):
                sub = copy.deepcopy(record)
                sub["pruned"] = True
                del sub["problem"]["rules"][idx][j + 1][k]
                yield sub


def complexity(record):
    p = record["problem"]
    return (len(p["rules"]), sum(len(port) for rule in p["rules"] for port in rule),
            p["n"], len(record["proof"]["turn"]))


def result(record, mode, limit, line):
    parts = line.rstrip("\r\n").split("\t")
    if len(parts) != 10:
        raise ValueError(f"unexpected probe output for {fingerprint(record)}: {line[:512]!r}")
    status, text, work, compile_work, peak, ns, allocated, stopped, proof, diag = parts
    if (proof not in ("true", "false") or not status or not stopped
            or min(map(int, (work, compile_work, peak, ns, allocated))) < 0):
        raise ValueError(f"bad probe metrics for {fingerprint(record)}: {line[:512]!r}")
    if status == "ok" and text:
        raise ValueError("funded response included a shortage")
    gap = {}
    for pair in (text.split(",") if text else ()):
        k, n = pair.split("=")
        if status != "INVALID" and (k in gap or int(n) <= 0 or k not in record["proof"]["prices"]):
            raise ValueError(f"invalid bill: {text!r}")
        gap[k] = int(n)
    found = status == "ok"
    # A false preview on a planted feasible instance is a miss. A different
    # funded bill in the gap cohort can be legal without matching its raw optimum.
    if status == "INVALID":
        category = "invalid"
    elif mode == "funded":
        if proof == "true":
            raise AssertionError("infeasibility proof contradicts planted trace")
        category = "exact" if found else "false_gap" if gap else "miss"
    else:
        if found:
            raise AssertionError("funded solution contradicts dual lower bound")
        expected = bill(record, mode)
        # The same lower bounds apply even when the proposed bill
        # contains intermediates. Charge each at its certified potential.
        if gap:
            prices = record["proof"]["prices"]
            for axis, key in enumerate(record["proof"]["raw"]):
                if sum(prices[k][axis] * n for k, n in gap.items()) < expected.get(key, 0):
                    raise AssertionError("bill contradicts dual lower bound")
        category = "exact" if gap == expected else "other" if gap else "miss"
    # A nested arm may retain an incumbent on exhaustion, without propagating
    # its limit exception to the outer caller.
    over = (stopped in ("SEARCH_LIMIT", "GRAPH_LIMIT", "MEMORY_LIMIT", "TIMEOUT", "QUEUE_LIMIT") or
            status in ("SEARCH_LIMIT", "GRAPH_LIMIT", "MEMORY_LIMIT", "TIMEOUT", "QUEUE_LIMIT") or
            int(work) >= limit or int(compile_work) >= limit)
    return dict(mode=mode, limit=limit, status=status, gap=gap, category=category, over=over,
                work=int(work), compile=int(compile_work), peak=int(peak), ns=int(ns),
                allocated=int(allocated), stopped=stopped, proof=proof == "true", diagnostics=diag)


def fitness(results):
    """Maximize failure and exhaustion rates, then work and elapsed cost.

    Time is a small continuous term, so the selected population may vary
    with the machine. The archive, not the seed, replays the measured set.
    """
    per_point = []
    for r in results:
        pressure = min(2, (r["work"] + r["compile"]) / r["limit"])
        wall = math.log1p(r["ns"] / 1e6)
        weight = dict(exact=0, other=1, miss=2, false_gap=3, invalid=4)[r["category"]]
        per_point.append(4 * weight + 2 * r["over"] + pressure + .04 * wall)
    return statistics.mean(per_point)


def retain(r, reference):
    """Do not minimize away the measured failure mode or budget regime."""
    if reference["over"] and not r["over"]:
        return False
    if reference["category"] != r["category"]:
        return False
    if reference["category"] == "exact" and not reference["over"]:
        return r["work"] >= .9 * reference["work"] and r["ns"] >= .5 * reference["ns"]
    return True


def read_corpus(file):
    with file.open(encoding="utf-8") as f:
        for line in f:
            record = json.loads(line)
            certify(record)
            yield record


def archive_hashes(folder):
    """Detect truncation of either side of a paired experiment."""
    hashes = {}
    for name in ("config.json", "models.jsonl", "sent.tsv", "results.jsonl", "fitness.jsonl"):
        h = hashlib.sha256()
        with (folder / name).open("rb") as f:
            for block in iter(lambda: f.read(1 << 18), b""):
                h.update(block)
        hashes[name] = h.hexdigest()
    return hashes


class Probe:
    def __init__(self, options):
        self.options = options
        self.folder = options.output
        self.process = None

    def __enter__(self):
        opts = self.options
        vm = opts.vm.split()
        if opts.collect_errors:
            vm.append("-DcollectValidationErrors=true")
        cmd = [opts.java, *vm, "-cp", opts.classpath, "org.cgse.core.PhysicalModelProbe"]
        (self.folder / "command.json").write_text(dump(cmd), encoding="utf-8")
        self.process = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        encoding="utf-8", bufsize=1)
        self.log = (self.folder / "results.jsonl").open("x", encoding="utf-8", buffering=1)
        self.sent = (self.folder / "sent.tsv").open("x", encoding="utf-8", buffering=1)
        self.cases = (self.folder / "models.jsonl").open("x", encoding="utf-8", buffering=1)
        self.seen = {}
        self.totals = Counter()
        self.invalid = 0
        return self

    def __exit__(self, kind, *_):
        self.log.close()
        self.sent.close()
        self.cases.close()
        try:
            self.process.stdin.close()
        finally:
            rc = self.process.wait()
            self.process.stdout.close()
        if kind is not None:
            return
        if rc and not (self.options.collect_errors and self.invalid):
            raise RuntimeError(f"probe failed with code {rc}")
        # Record a completed collection even when the reference returned
        # invalid plans. Preserve those rows and fail the command below.
        report = dict(measurements=sum(self.totals.values()), models=len(self.seen),
                      invalid=self.invalid, exit_code=rc, files=archive_hashes(self.folder))
        with (self.folder / "complete.json").open("x", encoding="utf-8") as f:
            print(dump(report), file=f)
        if self.invalid or rc:
            raise RuntimeError(f"probe validation failures: {self.invalid}, exit {rc}")

    def point(self, record, mode, limit, phase):
        line = wire(record, mode, limit)
        print(line, file=self.sent)
        print(line, file=self.process.stdin, flush=True)
        response = self.process.stdout.readline()
        if not response:
            raise RuntimeError("probe stopped on " + line)
        r = result(record, mode, limit, response)
        r.update(id=fingerprint(record), phase=phase)
        self.invalid += r["category"] == "invalid"
        print(dump(r), file=self.log)
        if phase.startswith("round"):
            self.totals[(mode, limit, r["category"])] += 1
        return r

    def add(self, record):
        key = fingerprint(record)
        if key not in self.seen:
            certify(record)
            print(dump(record), file=self.cases)
            self.seen[key] = record
        elif self.seen[key] is not record and any(
                wire(record, m, 0) != wire(self.seen[key], m, 0) for m in MODES):
            raise ValueError(f"ambiguous order for {key}")
        return key

    def measure(self, record, generation):
        self.add(record)
        return [self.point(record, m, b, f"round{generation}") for _ in range(self.options.repeat)
                for b in self.options.limits for m in self.options.modes]


def minimize(probe, start, observed, attempts):
    reference = max(observed, key=lambda r: (fitness([r]), r["limit"]))
    current = start
    tried = {fingerprint(start)}
    with (probe.folder / ("shrink-" + fingerprint(start) + ".jsonl")).open("x", encoding="utf-8") as log:
        print(dump({"start": fingerprint(start), "retain": reference}), file=log)
        while len(tried) <= attempts:
            for sub in reductions(current):
                key = fingerprint(sub)
                if key in tried:
                    continue
                tried.add(key)
                probe.add(sub)
                row = probe.point(sub, reference["mode"], reference["limit"], "reduce")
                keep = retain(row, reference)
                print(dump({"from": fingerprint(current), "to": key, "keep": keep}), file=log)
                if keep:
                    current = sub
                    break
                if len(tried) > attempts:
                    break
            else:
                break
        print(dump({"final": fingerprint(current), "before": complexity(start), "after": complexity(current)}), file=log)
    return current


def run(opts):
    opts.output.mkdir(parents=True, exist_ok=False)
    (opts.output / "config.json").write_text(json.dumps(dict(vars(opts), archive_version=2), default=str, indent=2), encoding="utf-8")
    corpus = opts.replay or opts.parents
    group = list(read_corpus(corpus) if corpus else
                 population(opts.seed, opts.size, opts.depth, opts.distribution))
    if not group:
        raise ValueError("empty corpus")
    if len({fingerprint(r) for r in group}) != len(group):
        raise ValueError("duplicate model in corpus, use --repeat for repeated measurements")
    if opts.generate:
        with (opts.output / "models.jsonl").open("x", encoding="utf-8") as f:
            for r in group:
                print(dump(r), file=f)
        return
    if not opts.classpath:
        raise ValueError("provide a compiled PhysicalModelProbe and CGSE on --classpath")
    rng = Random(opts.seed ^ 0x2D39CC1)
    scores = {}
    with Probe(opts) as probe, (opts.output / "fitness.jsonl").open("x", encoding="utf-8") as log:
        # Disjoint warmup stream, not drawn from the held-out or adaptive set.
        for i, r in enumerate(population(6973211, opts.warm, 2, "small")):
            probe.point(r, opts.modes[i % len(opts.modes)], opts.limits[0], "warm")
        for i in range(opts.rounds):
            for record in group:
                rows = probe.measure(record, i)
                key = fingerprint(record)
                scores[key] = (fitness(rows), rows)
                print(dump(dict(id=key, score=scores[key][0], generation=i)), file=log)
            ranked = sorted(scores, key=lambda k: scores[k][0], reverse=True)
            print("round", i, "population", len(group), "unique", len(scores),
                  "maximum", round(scores[ranked[0]][0], 3), flush=True)
            if i + 1 < opts.rounds:
                # A mix of elite and fresh parents helps avoid collapsing
                # the search into a single class of expensive witnesses.
                parents = [Genome.decode(probe.seen[k]["genome"])
                           for k in ranked[:max(2, opts.size // 3)]]
                children = {}
                while len(children) < opts.size:
                    if rng.randrange(6) != 0:
                        g = mutations(rng.choice(parents), rng.choice(parents), rng, opts.depth + 2)
                    elif opts.distribution == "residue":
                        g = Genome(tree(rng, opts.depth), rng.randint(1, 6),
                                   rng.choice((1, 3, 31, 65537)), rng.getrandbits(32),
                                   RESIDUE | rng.randint(0, 63))
                    elif opts.distribution == "scaled":
                        g = Genome(tree(rng, opts.depth), rng.randint(1, 6),
                                   rng.choice((17, 257, 65537, 1_000_000_007)), rng.getrandbits(32),
                                   DEEP_GAPS | rng.randint(1, 15))
                    else:
                        g = Genome(tree(rng, opts.depth), rng.randint(1, 6), 1, rng.getrandbits(32),
                                   rng.randint(1, 15) if opts.distribution == "varied" else 0)
                    record = construct(g)
                    k = fingerprint(record)
                    if k not in scores:
                        children[k] = record
                group = list(children.values())
        with (opts.output / "hard.jsonl").open("x", encoding="utf-8") as f:
            top = ranked[:max(1, opts.shrink, opts.size // 5)]
            for k in top:
                print(dump(probe.seen[k]), file=f)
        with (opts.output / "reduced.jsonl").open("x", encoding="utf-8") as f:
            for k in ranked[:opts.shrink]:
                reduced = minimize(probe, probe.seen[k], scores[k][1], opts.attempts)
                print(dump(reduced), file=f)
                for b in opts.limits:
                    for m in opts.modes:
                        probe.point(reduced, m, b, "final")
        print("measurements", dict(probe.totals))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--classpath", default=os.getenv("CLASSPATH"))
    parser.add_argument("--java", default="java")
    parser.add_argument("--vm", default="-XX:ActiveProcessorCount=1 -Xmx1g")
    parser.add_argument("--seed", type=int, default=971173)
    parser.add_argument("--size", type=int, default=24)
    parser.add_argument("--depth", type=int, default=2)
    parser.add_argument("--distribution", choices=["small", "normal", "interleaved", "varied", "scaled", "circuits", "residue"], default="normal")
    parser.add_argument("--rounds", type=int, default=1)
    parser.add_argument("--shrink", type=int, default=0)
    parser.add_argument("--attempts", type=int, default=48)
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--limits", type=lambda a: tuple(map(int, a.split(","))), default=(40000, 150000))
    parser.add_argument("--modes", type=lambda a: tuple(a.split(",")), default=MODES)
    parser.add_argument("--warm", type=int, default=12)
    parser.add_argument("--generate", action="store_true")
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--replay", type=Path, help="measure a fixed corpus, without evolutionary feedback")
    source.add_argument("--parents", type=Path, help="evolve or shrink a development corpus")
    parser.add_argument("--collect-errors", action="store_true",
                        help="complete a historical replay before failing on invalid physical plans")
    args = parser.parse_args()
    if not set(args.modes) <= set(MODES) or min(*args.limits, args.rounds, args.size, args.repeat) <= 0:
        parser.error("use positive budgets, population and rounds, and modes funded,one,two")
    if min(args.depth, args.shrink, args.attempts, args.warm) < 0:
        parser.error("negative generation parameter")
    if args.replay and (args.rounds > 1 or args.shrink):
        parser.error("replay is read-only; use --parents on a development corpus for evolution or shrinking")
    if len(set(args.modes)) != len(args.modes) or len(set(args.limits)) != len(args.limits):
        parser.error("use --repeat to remeasure a mode or limit")
    if args.collect_errors and not args.replay:
        parser.error("--collect-errors is for historical replay only")
    run(args)


if __name__ == "__main__":
    main()
