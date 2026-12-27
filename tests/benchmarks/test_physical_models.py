# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0

import copy
import json
import unittest
from math import gcd
from random import Random
from pathlib import Path
from tempfile import TemporaryDirectory
from collections import Counter

from compare_physical import compare, paired, topology
from execution_orders import execution_order

from physical_models import (ARITY, MODES, Genome, Node, bill, certify, construct, dump,
                             fingerprint, tree, wire)
from search_physical import archive_hashes, complexity, fitness, mutations, population, reductions, result


class PhysicalModelsTest(unittest.TestCase):
    def test_stranded_stock(self):
        witnessed = 0
        for base, rescaled in zip(population(291491, 40, 3, "circuits"),
                                  population(291491, 40, 3, "residue")):
            self.assertEqual(rescaled, construct(Genome.decode(rescaled["genome"])))
            self.assertEqual(base["proof"]["turn"], rescaled["proof"]["turn"])
            self.assertEqual(base["proof"]["prices"], rescaled["proof"]["prices"])
            certify(json.loads(dump(rescaled)))
            for mode in MODES:
                self.assertEqual(bill(base, mode), bill(rescaled, mode))
            p = rescaled["problem"]
            for k, held in p["stock"].items():
                if any(rescaled["proof"]["prices"][k]):
                    continue
                unit = gcd(*(q[k] for rule in p["rules"] for q in rule if k in q))
                if unit and held % unit:
                    witnessed += 1
        self.assertGreater(witnessed, 0)

    def test_global_circulation(self):
        mixed = 0
        for model in population(4736712, 48, 3, "circuits"):
            self.assertEqual(model, construct(Genome.decode(model["genome"])))
            # Re-read as JSON so aliases in the constructor cannot help the check.
            hidden = json.loads(dump(model))
            del hidden["genome"]
            certify(hidden)
            p = hidden["problem"]
            raw = set(hidden["proof"]["raw"])
            recurring = {k for out, *_ in p["rules"] for k in out} & set(p["stock"])
            for key in sorted(recurring - raw):
                if any(hidden["proof"]["prices"][key]):
                    continue
                broken = copy.deepcopy(hidden)
                broken["problem"]["stock"].pop(key)
                try:
                    certify(broken)
                except ValueError as error:
                    self.assertIn("negative physical prefix", str(error))
                    mixed += 1
                    break
        self.assertGreater(mixed, 30)

    def test_private_witness_and_raw_bounds(self):
        rng = Random(770311)
        for op in ARITY:
            for _ in range(10):
                g = Genome(tree(rng, 3, op), rng.randint(1, 5), rng.choice([1, 11, 1 << 32]), rng.getrandbits(32))
                model = construct(g)
                self.assertEqual(model, construct(Genome.decode(g.encode())))
                # A certificate stands independently of the generating code.
                hidden = json.loads(dump(model))
                del hidden["genome"]
                certify(hidden)
                self.assertEqual(fingerprint(model), fingerprint(hidden))
                sent = [wire(hidden, mode, 50000).split("\t") for mode in MODES]
                for i, fields in enumerate(sent):
                    self.assertEqual(fields[:2], ["50000", str(g.units * g.copies)])
                    self.assertEqual(fields[3:], sent[0][3:])
                    self.assertEqual(len(fields), 3 + len(model["problem"]["rules"]))
                    self.assertEqual(len(bill(model, MODES[i])), i)
                    for x in fields[2:]:
                        self.assertNotIn("proof", x)
                    stock = {k: int(v) for k, v in (f.split("=") for f in fields[2].split(",") if f)}
                    for k, value in model["problem"]["stock"].items():
                        self.assertEqual(stock.get(k, 0) + bill(model, MODES[i]).get(k, 0), value)

    def test_diverse_stock_and_surplus(self):
        for model in population(18173723, 60, 3, "varied"):
            self.assertEqual(construct(Genome.decode(model["genome"])), model)
            certify(model)
            for smaller in reductions(model):
                certify(smaller)
                self.assertLess(complexity(smaller), complexity(model))

    def test_scaled_deficits(self):
        saw_full = saw_partial = saw_wide = False
        for model in population(1731239, 72, 4, "scaled"):
            self.assertEqual(construct(Genome.decode(model["genome"])), model)
            certify(model)
            for index, mode in enumerate(MODES):
                record = wire(model, mode, 10_000).split("\t")
                stock = dict(p.split("=") for p in record[2].split(",") if p)
                missing = bill(model, mode)
                self.assertEqual(len(missing), index)
                for k, original in model["problem"]["stock"].items():
                    self.assertEqual(int(stock.get(k, 0)) + missing.get(k, 0), original)
                    if k in missing:
                        saw_full |= missing[k] == original
                        saw_partial |= 1 < missing[k] < original
                        saw_wide |= missing[k] > (1 << 31)
            broken = copy.deepcopy(model)
            broken["proof"]["gaps"][1] = 0
            with self.assertRaises(ValueError):
                certify(broken)
        self.assertTrue(saw_full and saw_partial and saw_wide)

    def test_corrupted_certificate(self):
        core = Node("make", 1)
        model = construct(Genome(Node("exchange", 2, (core, core)), 2, 101, 21))
        def bad(mutate):
            record = copy.deepcopy(model)
            mutate(record)
            with self.assertRaises(ValueError):
                certify(record)
        bad(lambda r: r["proof"]["turn"].reverse())
        bad(lambda r: r["proof"]["turn"][0][1].append("T"))
        bad(lambda r: r["proof"]["prices"].update(T=[0, 1]))
        bad(lambda r: r["proof"].update(copies=102))
        bad(lambda r: r["problem"].update(n=200))
        bad(lambda r: r["problem"]["stock"].update(T=1))
        # An unexecuted route that mints value invalidates the lower bound.
        bad(lambda r: r["problem"]["rules"].append([{"T": 100}, {r["proof"]["raw"][0]: 1}]))

    def test_evolution_and_shrinking(self):
        pool = list(population(504589, 18, 2))
        rng = Random(451778)
        for a, b in zip(pool, reversed(pool)):
            g = mutations(Genome.decode(a["genome"]), Genome.decode(b["genome"]), rng, 4)
            record = construct(g)
            for reduced in reductions(record):
                certify(reduced)
                self.assertLessEqual(complexity(reduced), complexity(record))
        self.assertEqual(pool, list(population(504589, 18, 2)))
        self.assertFalse({fingerprint(x) for x in pool} &
                         {fingerprint(x) for x in population(87311, 18, 2)})

    def test_dual_bound_on_mixed_bills_and_metrics(self):
        instance = next(population(1764, 1, 2))
        red, blue = instance["proof"]["raw"]
        product = next(k for k in instance["proof"]["prices"] if k not in (red, blue, "T"))
        instance["proof"]["gaps"] = [5, 4]
        certify(instance)

        def point(bill="", status="preview", proof="false", ns=100):
            return result(instance, "two", 1000,
                          f"{status}\t{bill}\t10\t3\t500\t{ns}\t1000\t-\t{proof}\t")

        self.assertEqual(point(f"{red}=1,{blue}=2,{product}=1")["category"], "other")
        for short in (f"{red}=1,{blue}=1,{product}=1", f"{blue}=4,{product}=1"):
            with self.assertRaises(AssertionError):
                point(short)
        for malformed in (f"{red}=1,{red}=4", f"{red}=0", "absent=1"):
            with self.assertRaises(ValueError):
                point(malformed)
        with self.assertRaises(ValueError):
            point(f"{red}=5,{blue}=4", "ok")
        with self.assertRaises(ValueError):
            point(proof="maybe")
        with self.assertRaises(ValueError):
            point(ns=-1)
        with self.assertRaisesRegex(ValueError, fingerprint(instance)):
            result(instance, "funded", 1000, "warning from JVM")
        instance["proof"]["raw"].pop()
        with self.assertRaises(ValueError):
            certify(instance)

    def test_execution_export(self):
        def amounts(s):
            return {k: int(n) for token in s.split(",") if token for k, n in [token.split("=")]}

        for model in population(3179, 24, 2, "circuits"):
            key, n, start, end, copies, seq, *binding = execution_order(model).split("\t")
            self.assertEqual(key, fingerprint(model))
            self.assertEqual(int(copies), model["proof"]["copies"])
            counts, delta = Counter(amounts(start)), Counter()
            self.assertEqual(len(seq.split(",")), len(model["proof"]["turn"]))
            for ref, (i, chosen) in zip(map(int, seq.split(",")), model["proof"]["turn"]):
                origin, out, *slots = binding[ref].split(";")
                original, *inputs = model["problem"]["rules"][i]
                self.assertEqual(int(origin), i)
                self.assertEqual(amounts(out), original)
                self.assertEqual(len(inputs), len(slots))
                for name, port, field in zip(chosen, inputs, slots):
                    self.assertEqual(amounts(field), {name: port[name]})
                    counts.subtract(amounts(field))
                    delta.subtract(amounts(field))
                    self.assertGreaterEqual(counts[name], 0)
                counts.update(original)
                delta.update(original)
            counts.update({k: (int(copies) - 1) * v for k, v in delta.items()})
            counts["T"] -= int(n)
            self.assertEqual({k: v for k, v in counts.items() if v}, amounts(end))
        model["proof"]["turn"] = []
        with self.assertRaises(ValueError):
            execution_order(model)

    def test_topology_and_pairing(self):
        model = next(population(1764, 1, 2))
        permuted = copy.deepcopy(model)
        rules = permuted["problem"]["rules"]
        rules.reverse()
        proof = permuted["proof"]
        proof["turn"] = [[len(rules) - 1 - i, chosen] for i, chosen in proof["turn"]]
        certify(permuted)
        self.assertNotEqual(fingerprint(permuted), fingerprint(model))
        self.assertEqual(topology(model), topology(permuted))
        changed = json.loads(dump(permuted).replace("m0", "newkey"))
        changed["problem"]["rules"][0][1]["newkey"] = 500
        self.assertEqual(topology(changed), topology(model))
        changed["problem"]["rules"][0].pop()
        self.assertNotEqual(topology(changed), topology(model))
        with TemporaryDirectory() as root:
            left, right = Path(root) / "a", Path(root) / "b"
            left.mkdir()
            right.mkdir()

            def archive(folder, instance, repeat=2):
                row = dict(id=fingerprint(instance), phase="round0", mode="funded", limit=100,
                           category="exact", over=False, work=15, compile=11, peak=333, allocated=600, ns=42)
                cfg = dict(modes=["funded"], limits=[100], repeat=2, archive_version=2)
                (folder / "config.json").write_text(dump(cfg))
                (folder / "models.jsonl").write_text(dump(instance) + "\n")
                (folder / "fitness.jsonl").write_text(dump(dict(id=row["id"])))
                (folder / "sent.tsv").write_text((wire(instance, "funded", 100) + "\n") * repeat)
                (folder / "results.jsonl").write_text((dump(row) + "\n") * repeat)
                receipt = dict(models=1, measurements=repeat, invalid=0, files=archive_hashes(folder))
                (folder / "complete.json").write_text(dump(receipt))

            archive(left, model)
            archive(right, model)
            data = compare(paired(left, right))
            self.assertEqual(data["exact_overlap"]["both"], 2)
            self.assertEqual(data["left"]["search"], 30)
            self.assertEqual(data["right"]["peak"], 333)
            (right / "complete.json").unlink()
            with self.assertRaisesRegex(ValueError, "incomplete run"):
                paired(left, right)
            archive(right, permuted)
            with self.assertRaisesRegex(ValueError, "different physical"):
                paired(left, right)
            for count in (1, 3):
                archive(left, model, count)
                archive(right, model, count)
                with self.assertRaisesRegex(ValueError, "incomplete or duplicate"):
                    paired(left, right)
            archive(left, model)
            (left / "sent.tsv").write_text("")
            with self.assertRaisesRegex(ValueError, "changed experiment"):
                paired(left, right)

    def test_wrong_preview_does_not_count_as_success(self):
        instance = next(population(1764, 1, 2))
        def measure(mode, status, credit, work=1200, ns=1234, stop="-", compile_work=810):
            return result(instance, mode, 10000, "\t".join(
                map(str, [status, credit, work, compile_work, 123, ns, 80000, stop, "false", ""])))
        raw = instance["proof"]["raw"][0]
        accepted = measure("funded", "ok", "")
        # The request has two separate ceilings. An explicit stop can
        # coexist with a retained result even at an exact boundary.
        self.assertFalse(measure("funded", "ok", "", work=10000, compile_work=10000)["over"])
        self.assertTrue(measure("funded", "ok", "", work=10001)["over"])
        self.assertTrue(measure("funded", "ok", "", compile_work=10001)["over"])
        limited = measure("funded", "ok", "", work=10000, stop="SEARCH_LIMIT")
        self.assertTrue(limited["over"])
        self.assertEqual("exact", limited["category"])
        wrong = measure("funded", "preview", raw + "=1")
        self.assertEqual(wrong["category"], "false_gap")
        self.assertGreater(fitness([wrong]), fitness([accepted]))
        self.assertGreater(fitness([measure("funded", "ok", "", work=9000)]), fitness([accepted]))
        self.assertGreater(fitness([measure("funded", "ok", "", ns=1000000)]), fitness([accepted]))
        self.assertEqual(measure("one", "MISSING_INPUT", raw + "=1")["category"], "exact")
        self.assertEqual(measure("one", "MISSING_INPUT", raw + "=2")["category"], "other")
        with self.assertRaises(AssertionError):
            measure("two", "ok", "")


if __name__ == "__main__":
    unittest.main()
