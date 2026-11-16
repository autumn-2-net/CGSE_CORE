# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Regenerate all twelve fixtures from the unmodified appendix generator."""
import json
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
output = subprocess.check_output([sys.executable, str(ROOT.parent / 'generate_cyclic_period.py')], text=True)
(ROOT / 'original.jsonl').write_text(output, encoding='utf-8', newline='\n')
for line in output.splitlines():
    case = json.loads(line)
    n = case['target']
    rows = [f"{n} {case['period_length']} {case['repeats']}",
            ' '.join(str(case['stock'][str(i)]) for i in range(n))]
    for recipe in case['recipes'][:-1]:
        inputs = list(recipe['inputs'].items())
        rows.append(' '.join(map(str, [*inputs[0], *inputs[1],
                                      next(iter(recipe['outputs'].values())), case['counts'][recipe['id']]])))
    rows.append(' '.join(str(case['recipes'][-1]['inputs'][str(i)]) for i in range(n)))
    (ROOT / (case['name'] + '.txt')).write_text('\n'.join(rows) + '\n', encoding='utf-8', newline='\n')
