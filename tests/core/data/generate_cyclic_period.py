# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
# Exact appendix generator from CGSE-cyclic-period-scheduling.md (2026-11-16).
import json
from random import Random

CASES = [
    ('ratio-16', 16, 1, 32, 202628),
    ('ratio-64', 64, 1, 32, 202676),
    ('ratio-128', 128, 1, 32, 202740),
    ('ratio-256', 256, 1, 32, 202868),
    ('ratio-tight-16', 16, 80, 32, 202628),
    ('ratio-tight-64', 64, 80, 32, 202676),
    ('ratio-tight-128', 128, 80, 32, 202740),
    ('ratio-tight-256', 256, 80, 32, 202868),
    ('extra-256-a', 256, 1, 32, 792413),
    ('extra-256-b', 256, 1, 32, 514985),
    ('extra-512-a', 512, 1, 32, 792669),
    ('extra-512-b', 512, 80, 32, 515241),
]

for name, n, scale, rounds, seed in CASES:
    rng = Random(seed)
    left = [(i - 1) % n for i in range(n)]
    right = [rng.choice([j for j in range(n) if j not in (i, left[i])]) for i in range(n)]
    a = [rng.randint(1, 7) * scale for _ in range(n)]
    b = [rng.randint(1, 9) * scale for _ in range(n)]
    ratios = [rng.randint(1, 9) for _ in range(n)]
    uniform_consumed, consumed = [0] * n, [0] * n
    for i in range(n):
        uniform_consumed[left[i]] += a[i]
        uniform_consumed[right[i]] += b[i]
        consumed[left[i]] += a[i] * ratios[i]
        consumed[right[i]] += b[i] * ratios[i]
    produced = [
        (consumed[i] + rng.randint(1, 7) + ratios[i] - 1) // ratios[i]
        for i in range(n)
    ]
    one_round = [i for i in range(n) for _ in range(ratios[i])]
    rng.shuffle(one_round)
    word = one_round * rounds

    holdings, stock, witness_counts = [0] * n, [0] * n, [0] * n
    for i in word:
        witness_counts[i] += 1
        for j, required in [(left[i], a[i]), (right[i], b[i])]:
            holdings[j] -= required
            stock[j] = max(stock[j], -holdings[j])
        holdings[i] += produced[i]
    final = [stock[i] + holdings[i] for i in range(n)]
    # Independent primitive execution of the supplied witness, including the final target.
    replay = list(stock)
    for i in word:
        assert replay[left[i]] >= a[i] and replay[right[i]] >= b[i]
        replay[left[i]] -= a[i]
        replay[right[i]] -= b[i]
        replay[i] += produced[i]
    assert replay == final and min(final) >= 0 and sum(final) > 0
    uniform_losses = sum(produced[i] < uniform_consumed[i] for i in range(n))
    assert uniform_losses and len(set(witness_counts)) > 1
    assert all(final[i] > stock[i] for i in range(n))
    assert any(produced[i] > uniform_consumed[i] for i in range(n))
    recipes = [
        {
            "id": f"r{i}",
            "inputs": {left[i]: a[i], right[i]: b[i]},
            "outputs": {i: produced[i]},
        }
        for i in range(n)
    ]
    recipes.append({
        "id": "finish",
        "inputs": {i: final[i] for i in range(n)},
        "outputs": {n: 1},
    })
    counts = {f"r{i}": witness_counts[i] for i in range(n)}
    counts["finish"] = 1
    print(json.dumps({
        "name": name,
        "recipes": recipes,
        "stock": dict(enumerate(stock)),
        "target": n,
        "amount": 1,
        "counts": counts,
        "period_length": sum(ratios),
        "repeats": rounds,
    }, separators=(",", ":")))
