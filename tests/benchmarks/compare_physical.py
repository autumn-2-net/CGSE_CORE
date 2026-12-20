# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Paired measurements and topology overlap for the physical model bench."""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import hashlib
import json
import math
from pathlib import Path
import statistics

from physical_models import MODES, fingerprint, wire
from search_physical import archive_hashes, read_corpus


def topology(record):
    """Conservative overlap signal, independent of names, order, stock and rates.

    Refine colors of materials, rules and input slots using signed incidence.
    Include the partition history. Equal digests can also mean that refinement
    cannot distinguish two graphs. Never remove such rows from the main score.
    """
    colors, edges = [], []

    def vertex(color):
        colors.append(color)
        edges.append([])
        return len(edges) - 1

    def arc(i, j):
        edges[i].append((1, j))
        edges[j].append((-1, i))

    materials = {"T": vertex(0)}

    def material(k):
        if k not in materials:
            materials[k] = vertex(1)
        return materials[k]

    for out, *slots in record["problem"]["rules"]:
        rule = vertex(2)
        for k in out:
            arc(rule, material(k))
        for slot in slots:
            port = vertex(3)
            arc(port, rule)
            for k in slot:
                arc(material(k), port)

    history = hashlib.sha256()
    distinct = len(set(colors))
    while True:
        features = [(c, tuple(sorted((s, colors[j]) for s, j in links)))
                    for c, links in zip(colors, edges)]
        counts = Counter(features)
        types = sorted(counts)
        history.update(repr([(key, counts[key]) for key in types]).encode("ascii"))
        if len(types) == distinct:
            return history.hexdigest()
        distinct = len(types)
        rank = {key: i for i, key in enumerate(types)}
        colors = [rank[f] for f in features]


def measured(folder):
    """Validate the archive before comparing. Shrink trials are not scored."""
    config = json.loads((folder / "config.json").read_text(encoding="utf-8"))
    receipt = None
    if config.get("archive_version", 1) >= 2:
        completion = folder / "complete.json"
        if not completion.is_file():
            raise ValueError(f"incomplete run in {folder}")
        receipt = json.loads(completion.read_text(encoding="utf-8"))
        if receipt["files"] != archive_hashes(folder):
            raise ValueError(f"changed experiment files in {folder}")

    groups, public = defaultdict(list), {}
    with (folder / "results.jsonl").open(encoding="utf-8") as f:
        for line in f:
            row = json.loads(line)
            if row["phase"].startswith("round"):
                groups[row["id"], row["mode"], row["limit"]].append(row)
    if not groups:
        raise ValueError(f"no measurements in {folder}")
    ids = {k for k, _, _ in groups}
    archived = set()
    for model in read_corpus(folder / "models.jsonl"):
        key = fingerprint(model)
        if key in archived:
            raise ValueError(f"duplicate model {key} in {folder}")
        archived.add(key)
        if key in ids:
            public[key] = tuple(wire(model, m, 0) for m in MODES)
    if ids - archived:
        raise ValueError(f"missing {len(ids - archived)} archives in {folder}")
    if config.get("shrink", 0):
        with (folder / "fitness.jsonl").open(encoding="utf-8") as f:
            scored = [json.loads(line)["id"] for line in f]
        if set(scored) != ids or len(scored) != len(ids):
            raise ValueError(f"incomplete rounds in {folder}")
    elif archived != ids:
        raise ValueError(f"missing measurements in {folder}")
    expected = {(k, m, b) for k in ids for m in config["modes"] for b in config["limits"]}
    if groups.keys() != expected or any(len(v) != config["repeat"] for v in groups.values()):
        raise ValueError(f"incomplete or duplicate measurements in {folder}")
    if receipt and (receipt["models"] != len(archived)
                    or receipt["measurements"] != len(expected) * config["repeat"]):
        raise ValueError(f"run totals disagree in {folder}")
    return groups, public


def paired(left, right):
    """Keep repeated trials and insist on a match, including the actual wire."""
    a, first = measured(left)
    b, second = measured(right)
    if first != second:
        raise ValueError("different physical orders")
    if a.keys() != b.keys() or any(len(v) != len(b[k]) for k, v in a.items()):
        raise ValueError("different models, modes, limits or repetitions")
    return [pair for k in a for pair in zip(a[k], b[k])]


def summary(rows):
    status = Counter(r["category"] for r in rows)
    times = sorted(r["ns"] for r in rows)
    return dict(cases=len(rows), categories=dict(sorted(status.items())),
                over=sum(r["over"] for r in rows), search=sum(r["work"] for r in rows),
                compile=sum(r["compile"] for r in rows), peak=max(r["peak"] for r in rows),
                allocated=sum(r["allocated"] for r in rows), ns=sum(times),
                median_ns=statistics.median(times), p95_ns=times[math.ceil(.95 * len(times)) - 1])


def compare(pairs):
    left, right = zip(*pairs)
    def label(a, b):
        return ("both" if b else "left") if a else ("right" if b else "neither")
    overlap = Counter(label(a["category"] == "exact", b["category"] == "exact") for a, b in pairs)
    return dict(left=summary(left), right=summary(right),
                exact_overlap={k: overlap[k] for k in ("both", "left", "right", "neither")})


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("left", type=Path)
    p.add_argument("right", type=Path)
    p.add_argument("--seen", type=Path, action="append", default=[], help="development models.jsonl (repeatable)")
    args = p.parse_args()
    pairs = paired(args.left, args.right)
    cohorts = {"all": pairs}
    if args.seen:
        test = {r["id"] for r, _ in pairs}
        shapes = {fingerprint(m): topology(m) for m in read_corpus(args.left / "models.jsonl")
                  if fingerprint(m) in test}
        seen, familiar = set(), set()
        for path in args.seen:
            for model in read_corpus(path):
                key = fingerprint(model)
                if key not in seen:
                    seen.add(key)
                    familiar.add(topology(model))
        repeated = {k for k in test if shapes[k] in familiar}
        print(json.dumps(dict(models=len(test), repeated_id=len(test & seen),
                              repeated_topology=len(repeated), development=len(seen))))
        cohorts["novel_topology"] = [pair for pair in pairs if pair[0]["id"] not in repeated]
    for name, rows in cohorts.items():
        for limit in sorted({r["limit"] for r, _ in rows}):
            for mode in ("all", *MODES):
                sub = [(a, b) for a, b in rows if a["limit"] == limit and mode in ("all", a["mode"])]
                if sub:
                    print(json.dumps(dict(cohort=name, limit=limit, mode=mode, **compare(sub))))
    # Warmup and reduction trials do not enter the score. A validation
    # failure there still invalidates the run.
    if any(r["category"] == "invalid" for pair in pairs for r in pair) or any(
            f.is_file() and json.loads(f.read_text(encoding="utf-8"))["invalid"]
            for f in (args.left / "complete.json", args.right / "complete.json")):
        raise SystemExit("physical validation failure in comparison")


if __name__ == "__main__":
    main()
