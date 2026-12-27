"""Validate exported AEDUMP archives, including the extracted request coordinator."""
from pathlib import Path
import argparse
import json
import re
import sys
import zipfile


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def validate_program(plan):
    """CaptureRecord emits only reachable objects, retaining shared PlanStep identities."""
    program = plan["program"]
    size = len(program)
    root = plan["program_root"]
    require(type(root) is int and (0 <= root < size if size else root == -1), "Invalid program root")
    recipes = {row["id"] for row in plan["recipes"]}
    require(len(recipes) == len(plan["recipes"]), "Duplicate plan recipe")
    edges = []
    for index, node in enumerate(program):
        require(type(node["id"]) is int and node["id"] == index, "Program index changed")
        kind = node["kind"]
        if kind in ("batch", "repeat"):
            count = node["runs" if kind == "batch" else "times"]
            require(isinstance(count, str) and re.fullmatch(r"[0-9]+", count) and
                    int(count) < 2**63, "Invalid program count")
        if kind == "batch":
            require(node["recipe"] in recipes, "Unknown batch recipe")
            children = ()
        elif kind == "repeat":
            children = (node["body"],)
        elif kind == "sequence":
            children = node["children"]
            require(isinstance(children, list), "Expected sequence children")
        else:
            raise AssertionError("Unknown program node kind")
        require(all(type(child) is int and 0 <= child < size for child in children), "Invalid program child")
        edges.append(children)
    # Iterative DFS, one iterator per active ancestor. Never unroll a repeat.
    seen = bytearray(size)
    if size:
        seen[root] = 1
        stack = [(root, iter(edges[root]))]
        while stack:
            index, children = stack[-1]
            child = next(children, None)
            if child is None:
                seen[index] = 2
                stack.pop()
            elif seen[child] == 0:
                seen[child] = 1
                stack.append((child, iter(edges[child])))
            else:
                require(seen[child] != 1, "Cyclic program")
        require(all(seen), "Unreachable program node")


def validate_archive(path):
    path = Path(path)
    with zipfile.ZipFile(path) as archive:
        require(archive.testzip() is None, "ZIP integrity failure")
        read = lambda name: json.loads(archive.read(name))
        status = read("export-status.json")
        if not status["complete"]:
            return {"file": path.name, "complete": False, "failed_entry": status.get("failed_entry")}
        request = read("request.json")
        result = read("result.json")
        network = read("network.json")
        resources = {row["id"]: row for row in map(json.loads, archive.read("resources.jsonl").splitlines())}
        patterns = {row["id"]: row for row in map(json.loads, archive.read("patterns.jsonl").splitlines())}
        require(len(patterns) == network["pattern_count"], "Pattern count mismatch")
        require(len(archive.read("nodes.jsonl").splitlines()) == network["grid_size"], "Node count mismatch")
        require(not network["capture_errors"], "Network capture errors in a complete archive")

        def key(value):
            require(value is None or value in resources, "Unknown resource key: " + str(value))

        def amount(value):
            require(isinstance(value, str) and re.fullmatch(r"-?[0-9]+", value), "Lossy quantity: " + repr(value))

        def stock(values):
            require(isinstance(values, dict), "Expected an amount map")
            for resource, value in values.items():
                key(resource)
                amount(value)

        def recipe(row):
            stock(row["outputs"])
            for slot in row["slots"]:
                key(slot["key"])
                amount(slot["amount"])

        amount(request["amount"])
        key(request.get("target"))
        for field in ["cached_inventory", "advertised_inventory", "extractable_inventory"]:
            stock(network[field])
        for resource, ids in network["producer_order"].items():
            key(resource)
            require(all(pattern in patterns for pattern in ids), "Unknown producer pattern")
        for pattern in patterns.values():
            key(pattern["definition"])
            for output in pattern["outputs"]:
                key(output["key"])
                amount(output["amount"])
            for slot in pattern["inputs"]:
                amount(slot["multiplier"])
                for candidate in slot["possible"]:
                    key(candidate["key"])
                    amount(candidate["amount"])
                for candidate in slot["candidate_checks"]:
                    key(candidate["key"])
                    key(candidate["remaining"])
        require(all("snbt" in row and "error" not in row for row in resources.values()), "Incomplete resource encoding")
        cgse = read("cgse-input.json")
        if cgse.get("complete"):
            if "target" in cgse:
                require(cgse["target"] == request["target"], "Compiled target differs from request")
            if "amount" in cgse:
                amount(cgse["amount"])
                require(int(cgse["amount"]) == int(request["amount"]), "Compiled amount differs from request")
        for field in ["available", "available_exact", "stock", "stock_exact", "forecast", "required_seeds"]:
            if field in cgse:
                stock(cgse[field])
        recipe_ids = {row["id"] for row in cgse.get("recipes", [])}
        for row in cgse.get("recipes", []):
            recipe(row)
        for resource, ids in cgse.get("producer_order", {}).items():
            key(resource)
            require(set(ids) <= recipe_ids, "Unknown compiled producer")
        plan = read("cgse-plan.json")
        if request["engine"] == "CGSE" and (plan is not None or result["status"].startswith("FEASIBLE")):
            require(cgse.get("complete") is True, "Portable request delegate was not captured")
            require(plan is not None and "available" in cgse, "Missing actual input or selected plan")
            coordinator = result.get("coordinator", {})
            for flag in ["directEmission", "fallbackAttempted", "fallbackMode"]:
                require(isinstance(coordinator.get(flag), bool), "Missing delegated coordinator flag: " + flag)
            require(not coordinator["directEmission"] or cgse.get("force_craft") is False,
                    "Direct emission incorrectly captured as force-craft")
            require(not coordinator["fallbackAttempted"] or result.get("fallback") is True,
                    "Fallback attempt omitted from archive result")
        if plan:
            amount(plan["amount"])
            key(plan["target"])
            require(plan["target"] is not None and plan["target"] == request["target"],
                    "Plan target differs from request")
            selected, requested = int(plan["amount"]), int(request["amount"])
            partial = request.get("strategy") == "CRAFT_LESS" and 0 < selected < requested
            require(selected > 0 and (selected == requested or partial), "Plan amount differs from request")
            for field in ["initial", "missing", "seeds"]:
                stock(plan[field])
            for row in plan["recipes"]:
                recipe(row)
            validate_program(plan)
        return {"file": path.name, "complete": True, "engine": request["engine"],
                "request_id": request.get("id"), "fallback": result.get("fallback"),
                "selected_result": plan.get("result") if plan else None,
                "selected_amount": plan.get("amount") if plan else None,
                "missing_keys": len(plan["missing"]) if plan else None,
                "root_work": (result.get("budget") or {}).get("work"),
                "result": result["status"], "amount": request["amount"], "patterns": len(patterns),
                "nodes": network["grid_size"], "cgse_recipes": len(recipe_ids), "resources": len(resources),
                "capture_ms": int(network["capture_ns"]) / 1e6,
                "timing": request.get("full_network_capture_timing"),
                "stock_above_2pow53": sum(int(value) > 2**53 for value in network["advertised_inventory"].values())}


def main():
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path, help="Archive file or directory containing ZIP archives")
    parser.add_argument("--require-complete", action="store_true")
    args = parser.parse_args()
    paths = [args.path] if args.path.is_file() else sorted(args.path.glob("*.zip"))
    require(bool(paths), "No archives found")
    reports = [validate_archive(path) for path in paths]
    print(json.dumps(reports, ensure_ascii=False, indent=2))
    if args.require_complete:
        require(all(report["complete"] for report in reports), "Incomplete archive encountered")


if __name__ == "__main__":
    main()
