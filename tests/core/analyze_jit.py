# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Compare JitPipelineTest traces from two builds, including the Graph control.

python tests/core/analyze_jit.py baseline.log candidate.log --csv machines.csv
"""
import argparse
import csv
import sys
from pathlib import Path


def complete(lines, name, path):
    # Report-only historical runs still check every transfer. A killed run
    # can end on a perfectly valid pair of rows, even in both log files.
    for line in reversed(lines):
        if line.startswith(("INPUT ", "SIM ", "RING ", "SCALE ", "SUMMARY ")):
            break
        if line == name + " PASS" or (line.startswith(name + " timing ") and line.endswith("]")):
            return
    raise ValueError(f"{path}: missing end of {name}")


def traces(path):
    result = {}
    lines = path.read_text(encoding="utf-8").splitlines()
    complete(lines, "JitPipelineTest", path)
    for line in lines:
        if not line.startswith("SIM "):
            continue
        row = dict(field.split("=", 1) for field in line.split()[1:])
        pair = row["case"], row["backend"]
        if pair in result:
            raise ValueError(f"{path}: duplicate {pair}")
        fields = ("first", "finish", "idle", "busy", "probes")
        machines = {key: tuple(map(int, row[key].split(","))) for key in fields}
        if len({len(series) for series in machines.values()}) != 1:
            raise ValueError(f"{path}: incomplete machine series for {pair}")
        metrics = {key: int(row[key]) for key in ("ticks", "checks", "pushes", "peak")}
        if any(start < 0 or start > end or end > metrics["ticks"] or idle < 0 or busy <= 0
               for start, end, idle, busy in zip(*(machines[k] for k in fields[:4]))):
            raise ValueError(f"{path}: inconsistent time range for {pair}")
        result[pair] = metrics | machines
    if not result:
        raise ValueError(f"{path}: no SIM records")
    return result


def compare(base, candidate, csv_path):
    cases = sorted({key[0] for key in base})
    expected = {(case, backend) for case in cases for backend in ("GRAPH", "JIT_GRAPH")}
    if base.keys() != expected or candidate.keys() != expected:
        raise ValueError("scenario or backend mismatch")
    details = []
    regressions = []
    print("case,graph_ticks,old_ticks,new_ticks,old_idle,new_idle,old_peak,new_peak,old_checks,new_checks")
    for case in cases:
        control = case, "GRAPH"
        if base[control] != candidate[control]:
            raise ValueError(f"{case}: Graph control changed")
        graph = base[control]
        old, new = base[case, "JIT_GRAPH"], candidate[case, "JIT_GRAPH"]
        if len({len(m["first"]) for m in (graph, old, new)}) != 1:
            raise ValueError(f"{case}: machine count changed")
        print(case, graph["ticks"], old["ticks"], new["ticks"], sum(old["idle"]), sum(new["idle"]),
              old["peak"], new["peak"], old["checks"], new["checks"], sep=",")
        if new["ticks"] > old["ticks"]:
            regressions.append(case)
        for backend, m in (("graph", graph), ("baseline", old), ("candidate", new)):
            for index, first in enumerate(m["first"]):
                details.append((case, backend, index, first, m["finish"][index], m["idle"][index],
                                m["busy"][index], m["probes"][index], m["ticks"], m["pushes"], m["checks"]))
    if csv_path:
        with csv_path.open("w", newline="", encoding="utf-8") as stream:
            writer = csv.writer(stream)
            writer.writerow("case,build,machine,first,finish,idle_slots,busy_slots,probes,ticks,pushes,checks".split(","))
            writer.writerows(details)
    return regressions


def workloads(path):
    """Retain scenario seeds because a shape name alone is not unique."""
    records = {}
    lines = path.read_text(encoding="utf-8").splitlines()
    scale = any(line.startswith("SCALE ") for line in lines)
    complete(lines, "JitScaleTest" if scale else "JitFeedbackPipelineTest", path)
    scenario, summary = None, None
    seed = provider_seed = ""
    for line in lines:
        if not line.startswith(("INPUT ", "SCALE ", "RING ", "SUMMARY ")):
            continue
        data = dict(item.split("=", 1) for item in line.split()[1:])
        if summary is not None:
            raise ValueError(f"{path}: extra records after summary")
        if line.startswith("SUMMARY "):
            summary = data
            continue
        if line.startswith("INPUT "):
            if not scale or scenario is not None:
                raise ValueError(f"{path}: unexpected input")
            seed, provider_seed = data["seed"], data["providerSeed"]
            scenario = data["case"]
            continue
        key = (seed, provider_seed, data.pop("case"), data.pop("backend"))
        if scale != line.startswith("SCALE ") or (scale and key[2] != scenario):
            raise ValueError(f"{path}: workload does not match input {key}")
        if key in records:
            raise ValueError(f"{path}: duplicate workload {key}")
        records[key] = {k: int(v) for k, v in data.items()}
        if scale and key[3] == "JIT_GRAPH":
            scenario = None
    if not records:
        raise ValueError(f"{path}: no SCALE or RING records")
    if scale:
        graph = [row for key, row in records.items() if key[3] == "GRAPH"]
        jit = [row for key, row in records.items() if key[3] == "JIT_GRAPH"]
        totals = dict(cases=len(graph), nodes=sum(r["nodes"] for r in graph),
                      graphPushes=sum(r["pushes"] for r in graph), jitPushes=sum(r["pushes"] for r in jit))
        if scenario is not None or not summary or any(str(n) != summary.get(k) for k, n in totals.items()):
            raise ValueError(f"{path}: incomplete or inconsistent SCALE summary")
    return records


def compare_workloads(base, candidate, csv_path):
    cases = sorted({key[:-1] for key in base})
    expected = {(*case, backend) for case in cases for backend in ("GRAPH", "JIT_GRAPH")}
    if base.keys() != expected or candidate.keys() != expected:
        raise ValueError("workload or backend mismatch")
    changes, records, regressions = [], [], []
    for case in cases:
        graph = base[(*case, "GRAPH")]
        old, new = base[(*case, "JIT_GRAPH")], candidate[(*case, "JIT_GRAPH")]
        if graph != candidate[(*case, "GRAPH")]:
            raise ValueError(f"{case}: Graph control changed")
        for field in ("nodes", "width", "depth", "lanes", "runs", "ideal"):
            if old.get(field) != graph.get(field) or new.get(field) != graph.get(field):
                raise ValueError(f"{case}: mismatched {field}")
        if new["ticks"] > old["ticks"]:
            regressions.append("/".join(case))
        changes.append((old["ticks"] - graph["ticks"], new["ticks"] - graph["ticks"], new["ticks"] - old["ticks"]))
        row = dict(zip(("seed", "provider_seed", "case"), case))
        for build, metrics in (("graph", graph), ("baseline", old), ("candidate", new)):
            row.update({build + "_" + key: value for key, value in metrics.items()})
        row.update(delta_graph=changes[-1][1], delta_baseline=changes[-1][2])
        records.append(row)
    records.sort(key=lambda r: r["delta_graph"], reverse=True)
    if csv_path:
        with csv_path.open("w", encoding="utf-8", newline="") as f:
            writer = csv.DictWriter(f, fieldnames=records[0].keys())
            writer.writeheader()
            writer.writerows(records)
    print("comparison,cases,faster,equal,slower,worst_extra_ticks")
    for label, values in zip(("baseline-graph", "candidate-graph", "candidate-baseline"), zip(*changes)):
        print(label, len(values), sum(d < 0 for d in values), values.count(0), sum(d > 0 for d in values),
              max(0, max(values)), sep=",")
    return regressions


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--csv", type=Path)
    parser.add_argument("--workloads", action="store_true", help="compare JitScaleTest or JitFeedbackPipelineTest")
    parser.add_argument("--report-only", action="store_true", help="report slower JIT cases without failing the command")
    args = parser.parse_args()
    read, analyze = (workloads, compare_workloads) if args.workloads else (traces, compare)
    slower = analyze(read(args.baseline), read(args.candidate), args.csv)
    if slower:
        print(f"JIT slower than baseline on {len(slower)} cases, first is {slower[0]}", file=sys.stderr)
        if not args.report_only:
            raise SystemExit(1)
