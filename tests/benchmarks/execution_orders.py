# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Export fixed physical witnesses for execution tests only. Never send these to a planner."""
import argparse
from collections import Counter
from pathlib import Path

from physical_models import certify, fingerprint
from search_physical import read_corpus


def amounts(port):
    return ",".join(f"{k}={n}" for k, n in port.items() if n)


def execution_order(record):
    """Compile the certified word, including original source identity and each chosen binding."""
    certify(record)
    problem, proof = record["problem"], record["proof"]
    copies = proof["copies"]
    stock = Counter(problem["stock"])
    bindings, steps = {}, []
    for i, choices in proof["turn"]:
        output, *slots = problem["rules"][i]
        args = [f"{k}={slot[k]}" for slot, k in zip(slots, choices)]
        recipe = ";".join([str(i), amounts(output), *args])
        steps.append(str(bindings.setdefault(recipe, len(bindings))))
        for slot, k in zip(slots, choices):
            stock[k] -= copies * slot[k]
        for k, count in output.items():
            stock[k] += copies * count
    stock["T"] -= problem["n"]
    if any(n < 0 for n in stock.values()):
        raise ValueError("negative final inventory")
    return "\t".join((fingerprint(record), str(problem["n"]), amounts(problem["stock"]),
                      amounts(stock), str(copies), ",".join(steps), *bindings))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("models", type=Path)
    parser.add_argument("orders", type=Path)
    args = parser.parse_args()
    with args.orders.open("x", encoding="utf-8", newline="\n") as stream:
        for record in read_corpus(args.models):
            print(execution_order(record), file=stream)


if __name__ == "__main__":
    main()
