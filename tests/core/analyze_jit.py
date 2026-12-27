# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Compare physical simulation traces from two builds, including the Graph control.

python tests/core/analyze_jit.py baseline.log candidate.log --csv machines.csv
"""
import argparse
import csv
import sys
from pathlib import Path

SUITES = {
    "RING ": "JitFeedbackPipelineTest",
    "OPEN ": "JitOpenRingTest",
    "QUEUE ": "JitResourceScheduleTest",
    "SCALE ": "JitScaleTest",
    "CONTENTION ": "JitMachineContentionTest",
    "POOLS ": "JitSharedPoolSweepTest",
}


def fields(path, line):
    pairs = [field.split("=", 1) for field in line.split()[1:]]
    values = dict(pairs)
    if len(values) != len(pairs):
        raise ValueError(f"{path}: duplicate counter")
    return values


def counters(path, data):
    result = {k: int(v) for k, v in data.items()}
    # First-start offsets and restore points can use -1 for an absent stage.
    for key in ("ticks", "pushes", "checks", "probes", "peak", "partial", "reordered", "busy", "idle",
                "workerTasks", "workerNanos", "ownerNanos", "receipts", "nodes", "overlap", "overtakes"):
        if result.get(key, 0) < 0:
            raise ValueError(f"{path}: negative {key}")
    return result


def complete(lines, name, path):
    # Report-only historical runs still check every transfer. A killed run
    # can end on a perfectly valid pair of rows, even in both log files.
    for line in reversed(lines):
        if line.startswith(("INPUT ", "SIM ", "SUMMARY ", "CLOCK ", "POLICY ", "POOL ", "IMMEDIATE ", *SUITES)):
            break
        if line == name + " PASS" or (line.startswith(name + " timing ") and line.endswith("]")):
            return line
    raise ValueError(f"{path}: missing end of {name}")


def traces(path):
    result = {}
    lines = path.read_text(encoding="utf-8").splitlines()
    complete(lines, "JitPipelineTest", path)
    for line in lines:
        if not line.startswith("SIM "):
            continue
        row = fields(path, line)
        pair = row["case"], row["backend"]
        if pair in result:
            raise ValueError(f"{path}: duplicate {pair}")
        series = ("first", "finish", "idle", "busy", "probes")
        machines = {key: tuple(map(int, row[key].split(","))) for key in series}
        if len({len(series) for series in machines.values()}) != 1:
            raise ValueError(f"{path}: incomplete machine series for {pair}")
        metrics = counters(path, {key: value for key, value in row.items() if key not in (*series, "case", "backend")})
        if not {"ticks", "checks", "pushes", "peak"} <= metrics.keys() or min(machines["probes"]) < 0:
            raise ValueError(f"{path}: missing or invalid service counters for {pair}")
        if any(start < 0 or start > end or end > metrics["ticks"] or idle < 0 or busy <= 0
               for start, end, idle, busy in zip(*(machines[k] for k in series[:4]))):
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
        if graph.keys() != old.keys() or graph.keys() != new.keys():
            raise ValueError(f"{case}: inconsistent counters")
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


def verify_clock(path, clock, row):
    if not clock:
        if "ownerNanos" in row:
            raise ValueError(f"{path}: missing CLOCK header")
        return
    tick, check, probe, push, receipt, worker = map(int, clock["costs"].split(","))
    if clock["events"] not in ("true", "false") or min(tick, check, probe, push, receipt, worker) < 0:
        raise ValueError(f"{path}: invalid CLOCK tariff")
    owner = (row["ticks"] + 1) * tick + row["checks"] * check + row["probes"] * probe
    owner += row["pushes"] * push + row["receipts"] * receipt
    if (row["executed"] + row["skipped"] != row["ticks"] + 1 or row["skipped"] < 0 or
            row["executed"] <= 0 or (clock["events"] == "false" and row["skipped"]) or
            row["ownerNanos"] != owner or row["workerNanos"] != worker * row["workerTasks"]):
        raise ValueError(f"{path}: inconsistent clock or cost counters")


def workloads(path, clocks=None):
    """Retain scenario seeds because a shape name alone is not unique."""
    records = {}
    lines = path.read_text(encoding="utf-8").splitlines()
    suites = [tag for tag in SUITES if any(line.startswith(tag) for line in lines)]
    if len(suites) != 1:
        raise ValueError(f"{path}: expected one workload suite, got {suites}")
    tag = suites[0]
    scale = tag == "SCALE "
    end = complete(lines, SUITES[tag], path)
    pools = {}
    clock = None
    scenario, summary = None, None
    seed = provider_seed = ""
    for line in lines:
        if not line.startswith(("CLOCK ", "INPUT ", "POOL ", tag, "SUMMARY ")):
            continue
        data = fields(path, line)
        if summary is not None:
            raise ValueError(f"{path}: extra records after summary")
        if line.startswith("CLOCK "):
            if not scale or clock is not None or scenario is not None or records:
                raise ValueError(f"{path}: unexpected clock header")
            clock = data
            continue
        if line.startswith("SUMMARY "):
            summary = data
            continue
        if line.startswith("INPUT "):
            if not scale or scenario is not None:
                raise ValueError(f"{path}: unexpected input")
            seed, provider_seed = data["seed"], data["providerSeed"]
            scenario = data["case"]
            continue
        label = data.pop("case")
        if line.startswith("QUEUE "):
            label += "/" + data.pop("order")
        key = (seed, provider_seed, label, data.pop("backend"))
        if line.startswith("POOL "):
            pool = data.pop("pool")
            group = pools.setdefault(key, {})
            if tag != "CONTENTION " or pool in group:
                raise ValueError(f"{path}: unexpected or duplicate pool {key} {pool}")
            group[pool] = counters(path, data)
            continue
        if scale and label != scenario:
            raise ValueError(f"{path}: workload does not match input {key}")
        if key in records:
            raise ValueError(f"{path}: duplicate workload {key}")
        records[key] = counters(path, data)
        if scale:
            verify_clock(path, clock, records[key])
        if scale and key[3] == "JIT_GRAPH":
            scenario = None
    if tag == "CONTENTION ":
        if pools.keys() != records.keys():
            raise ValueError(f"{path}: missing pool details")
        for key, row in records.items():
            group = pools[key]
            if (row["pools"] != len(group) or
                    any(sum(p[k] for p in group.values()) != row[k]
                        for k in ("pushes", "probes", "busy", "idle", "overlap", "overtakes")) or
                    any(p[k] != row[k] for p in group.values() for k in ("ticks", "partial", "reordered"))):
                raise ValueError(f"{path}: inconsistent pool detail {key}")
            row["per_pool"] = group
    if clocks is not None:
        clocks.append((tag, clock))
    if scale:
        graph = [row for key, row in records.items() if key[3] == "GRAPH"]
        jit = [row for key, row in records.items() if key[3] == "JIT_GRAPH"]
        totals = dict(cases=len(graph), nodes=sum(r["nodes"] for r in graph),
                      graphPushes=sum(r["pushes"] for r in graph), jitPushes=sum(r["pushes"] for r in jit))
        pairs = {key[:3] for key in records}
        if set(records) != {(*key, backend) for key in pairs for backend in ("GRAPH", "JIT_GRAPH")}:
            raise ValueError(f"{path}: incomplete SCALE pair")
        changes = [records[(*key, "JIT_GRAPH")]["ticks"] - records[(*key, "GRAPH")]["ticks"] for key in pairs]
        totals.update(faster=sum(d < 0 for d in changes), equal=changes.count(0), slower=sum(d > 0 for d in changes))
        if scenario is not None or not summary or any(str(n) != summary.get(k) for k, n in totals.items()):
            raise ValueError(f"{path}: incomplete or inconsistent SCALE summary")
        if ("violations" in summary and
                (int(summary["violations"]) < 0 or (int(summary["violations"]) == 0) != end.endswith(" PASS"))):
            raise ValueError(f"{path}: inconsistent SCALE termination")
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
        for field in ("nodes", "width", "depth", "lanes", "runs", "ideal", "pools",
                      "slots", "budget", "restore", "workerDelay"):
            if old.get(field) != graph.get(field) or new.get(field) != graph.get(field):
                raise ValueError(f"{case}: mismatched {field}")
        if new["ticks"] > old["ticks"]:
            regressions.append("/".join(case))
        changes.append((old["ticks"] - graph["ticks"], new["ticks"] - graph["ticks"], new["ticks"] - old["ticks"]))
        row = dict(zip(("seed", "provider_seed", "case"), case))
        for build, metrics in (("graph", graph), ("baseline", old), ("candidate", new)):
            row.update({build + "_" + key: value for key, value in metrics.items() if key != "per_pool"})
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
    parser.add_argument("--workloads", action="store_true", help="compare scale, resource, contention or ring traces")
    parser.add_argument("--report-only", action="store_true", help="report slower JIT cases without failing the command")
    args = parser.parse_args()
    if args.workloads:
        clocks = []
        baseline, candidate = workloads(args.baseline, clocks), workloads(args.candidate, clocks)
        if clocks[0] != clocks[1]:
            raise ValueError("different clocks, dispatch budgets, worker policies or service costs")
        slower = compare_workloads(baseline, candidate, args.csv)
    else:
        slower = compare(traces(args.baseline), traces(args.candidate), args.csv)
    if slower:
        print(f"JIT slower than baseline on {len(slower)} cases, first is {slower[0]}", file=sys.stderr)
        if not args.report_only:
            raise SystemExit(1)
