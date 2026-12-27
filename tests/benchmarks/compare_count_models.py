#!/usr/bin/env python3
# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0
"""Compare the main count stage on identical canonical inputs, harness and request limits."""
import argparse
from collections import Counter
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import re
import subprocess
import tarfile

from compare_planning import fingerprint

ROOT = Path(__file__).resolve().parents[2]


COLUMNS = ('work', 'search', 'compile', 'peak', 'retained', 'wall_ns', 'cpu_ns', 'allocated_bytes')


def samples(lines, campaign, inputs, memory):
    """Keep every outcome. A duplicate cannot stand in for a missing or misordered input."""
    if campaign not in ('parity', 'models'):
        raise ValueError('Unknown campaign: ' + campaign)
    model = campaign == 'models'
    if model:
        expected = [c['id'] for c in inputs]
    else:
        # The complete odd cycles contradict the bound. Removing one
        # designated edge admits the alternating assignment.
        parity = {f'{n}/{g}/{o}/{m}': 'SAT' if m == 'true' else 'UNSAT'
                  for n in (5, 9, 17, 25, 33, 41) for g in (3, 5) for o in range(3) for m in ('false', 'true')}
        expected = list(parity)
    observations, costs = {}, {}
    for line in lines:
        if line.startswith('COST '):
            _, key, *fields = line.split()
            if not model or key in costs or len(fields) != len(COLUMNS):
                raise ValueError('Unexpected cost record: ' + line)
            row = dict(zip(COLUMNS, map(int, fields)))
            if any(v < (-1 if k in ('cpu_ns', 'allocated_bytes') else 0) for k, v in row.items()):
                raise ValueError('Invalid counters: ' + key)
            if row['retained'] or row['peak'] > memory or row['search'] + row['compile'] - row['work'] not in (0, 1):
                raise ValueError('Accounting violation: ' + key)
            costs[key] = row
        if '\t' not in line:
            continue
        key, status, *fields = line.split('\t')
        if key in observations:
            raise ValueError('Duplicate verdict: ' + key)
        if model:
            if status == 'PASS':
                if not fields or fields[0] not in ('SAT', 'UNSAT'):
                    raise ValueError('Missing conclusion: ' + key)
            elif status not in ('UNRESOLVED', 'UNSUPPORTED'):
                raise ValueError('Invalid verdict: ' + line)
            if status != 'UNSUPPORTED':
                work = [f[5:] for f in fields if f.startswith('work=')]
                if key not in costs or work != [str(costs[key]['work'])]:
                    raise ValueError('Work mismatch: ' + key)
        elif (key not in parity or status not in (parity[key], 'UNKNOWN') or
              len(fields) != 1 or not fields[0].isdecimal()):
            raise ValueError('Invalid parity result: ' + line)
        observations[key] = [status, *fields]
    if list(observations) != expected or model and list(costs) != expected:
        raise ValueError('Input/output order or count mismatch')
    return observations, costs


def compare(campaign):
    before, after = campaign['baseline'], campaign['candidate']
    if list(before) != list(after):
        raise ValueError('The two runs covered different inputs')
    conclusions = {'PASS', 'SAT', 'UNSAT'}

    def conclusion(value):
        return value[1] if value[0] == 'PASS' else value[0]

    campaign['gained'] = [k for k in before if before[k][0] not in conclusions and after[k][0] in conclusions]
    campaign['lost'] = [k for k in before if before[k][0] in conclusions and after[k][0] not in conclusions]
    campaign['contradictions'] = [k for k in before if {conclusion(before[k]), conclusion(after[k])} == {'SAT', 'UNSAT'}]
    campaign['outcomes'] = {name: dict(Counter(map(conclusion, rows.values())))
                            for name, rows in [('baseline', before), ('candidate', after)]}
    if 'costs' not in campaign:
        return
    paired = [k for k in before if before[k][0] in conclusions and conclusion(before[k]) == conclusion(after[k])]

    def stats(field, values):
        # -1 means this JVM has no counter. Never average it as a zero.
        if not values or min(values) < 0:
            return None
        ordered = sorted(values)
        result = {'p50': ordered[(len(values) - 1) // 2],
                  'p95': ordered[(95 * len(values) - 1) // 100], 'max': ordered[-1]}
        if field not in ('peak', 'retained'):
            result['total'] = sum(values)
        return result

    for group, ids in [('all', list(before)), ('same_conclusion', paired)]:
        campaign[group] = {'count': len(ids)}
        for name, rows in campaign['costs'].items():
            campaign[group][name] = {field: stats(field, [rows[k][field] for k in ids]) for field in COLUMNS}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java-home', required=True)
    parser.add_argument('--baseline', required=True)
    parser.add_argument('--case', default='.*')
    parser.add_argument('--parity', action='store_true', help='Also compare the 72 deterministic odd-cycle/neighbor cases')
    parser.add_argument('--permutations', type=int, default=1, help='Original input plus deterministic row/column/term shuffles')
    parser.add_argument('--memory-mib', type=int, default=256, help='Matched planning-account limit for count models')
    parser.add_argument('--work', type=int, default=20_000_000, help='Same count-model request cap for baseline and candidate')
    parser.add_argument('--complete-corpus-order', action='store_true', help='Shuffle the full manifest before filtering --case')
    parser.add_argument('--timeout', type=int, default=600)
    parser.add_argument('--output', type=Path, default=ROOT / 'build/count-comparison')
    args = parser.parse_args()
    if args.permutations < 1 or args.work <= 0:
        parser.error('Require positive permutations and work')
    if not 0 < args.memory_mib <= (2**63 - 1) >> 20:
        parser.error('Require a positive logical memory budget')
    if args.parity and (args.work != 20_000_000 or args.memory_mib != 256):
        parser.error('The parity harness has fixed limits; run nondefault count caps separately')
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    baseline = subprocess.check_output(['git', 'rev-parse', '--verify', args.baseline + '^{commit}'], cwd=ROOT, text=True).strip()
    baseline_source = output / ('source-' + baseline)
    archive = subprocess.check_output(['git', 'archive', baseline, 'src/main/java'], cwd=ROOT)
    with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
        for member in tar:
            if not member.isfile() or not member.name.endswith('.java'):
                continue
            dest = (baseline_source / member.name).resolve()
            if not dest.is_relative_to(baseline_source.resolve()):
                raise ValueError('Unsafe source archive member')
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(tar.extractfile(member).read())

    spec = importlib.util.spec_from_file_location('count_inputs', ROOT / 'tests/cases/run.py')
    helper = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(helper)
    manifest = json.loads((ROOT / 'tests/cases/manifest.json').read_text(encoding='utf-8'))
    records = [c for c in manifest['cases'] if c['kind'] == 'count-model']
    selected = [c for c in records if re.search(args.case, c['id'] + ' ' + ' '.join(c['names']))]
    if not selected:
        parser.error('No count models selected')
    inputs = []
    selected_ids = {c['id'] for c in selected}
    for order in range(args.permutations):
        stream = helper.count_model_order(records if args.complete_corpus_order else selected, order)
        inputs.extend(c for c in stream if c['id'].partition('/order=')[0] in selected_ids)
    helper.write_models(output / 'models.bin', inputs)
    harness = [ROOT / path for path in ['tests/shared/java/org/cgse/core/PrimitivePlanOracle.java',
               'tests/corpus/java/CountModelRegression.java', 'tests/corpus/java/CountModelReplay.java',
               'tests/regression/java/ParityPipelineReview.java']]
    java_dir = Path(args.java_home) / 'bin'
    extension = '.exe' if (java_dir / 'java.exe').exists() else ''
    summary = {'baseline': baseline, 'candidate_source_sha256': fingerprint((ROOT / 'src/main/java').rglob('*.java')),
               'harness_sha256': fingerprint(harness + [Path(__file__), ROOT / 'tests/cases/run.py']),
               'request_work': args.work, 'milliseconds': 0, 'memory_bytes': args.memory_mib << 20, 'workers': 1,
               'permutation_population': 'complete corpus' if args.complete_corpus_order else 'selected models',
               'corpus_ids': [c['id'] for c in selected], 'permutations': args.permutations, 'models': {}, 'parity': {},
               'input_sha256': hashlib.sha256((output / 'models.bin').read_bytes()).hexdigest(),
               'note': 'Main integer-count stage, not GraphPlanner. UNKNOWN and unsupported conversions are not proofs. Per-attempt single-thread time and allocations include failed searches. No process heap or latency claim.'}
    for name, source in [('baseline', baseline_source), ('candidate', ROOT)]:
        if name == 'candidate':
            summary['candidate_source_sha256'] = fingerprint((ROOT / 'src/main/java').rglob('*.java'))
        classes = output / name / 'classes'
        classes.mkdir(parents=True, exist_ok=True)
        paths = sorted((source / 'src/main/java').rglob('*.java')) + harness
        argfile = output / name / 'sources.args'
        argfile.write_text('\n'.join('"' + p.as_posix() + '"' for p in paths), encoding='utf-8')
        subprocess.run([str(java_dir / ('javac' + extension)), '--release', '17', '-encoding', 'UTF-8', '-d', str(classes), '@' + str(argfile)], check=True)
        command = [str(java_dir / ('java' + extension)), '-ea', '-Xmx2g', '-Dfile.encoding=UTF-8', '-cp', str(classes)]
        command[1:1] = ['-Dcgse.test.reportClocks=true', '-Dcgse.test.memoryBytes=' + str(summary['memory_bytes'])]
        for campaign in ['models'] + (['parity'] if args.parity else []):
            log = output / f'{name}-{campaign}.log'
            arguments = ['org.cgse.core.CountModelRegression', str(output / 'models.bin'), '0', str(args.work), 'main-counts'] if campaign == 'models' else ['org.cgse.core.ParityPipelineReview', 'measure']
            with log.open('w', encoding='utf-8') as stream:
                result = subprocess.run(command + arguments, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT, timeout=args.timeout)
            if result.returncode not in ((0, 2) if campaign == 'models' else (0,)):
                raise RuntimeError(f'{name} {campaign} failed: {log}')
            rows, costs = samples(log.read_text(encoding='utf-8').splitlines(), campaign, inputs, summary['memory_bytes'])
            summary[campaign][name] = rows
            if costs:
                summary[campaign].setdefault('costs', {})[name] = costs
            print(f'{name} {campaign}: {len(rows)} checked', flush=True)
        if name == 'candidate' and summary['candidate_source_sha256'] != fingerprint((ROOT / 'src/main/java').rglob('*.java')):
            raise AssertionError('Production sources changed during candidate compilation/replay')
    for campaign in ['models'] + (['parity'] if args.parity else []):
        compare(summary[campaign])
        item = summary[campaign]
        print(f"{campaign}: {len(item['gained'])} gained, {len(item['lost'])} lost, "
              f"{len(item['contradictions'])} contradictory")
    if (summary['input_sha256'] != hashlib.sha256((output / 'models.bin').read_bytes()).hexdigest() or
            summary['harness_sha256'] != fingerprint(harness + [Path(__file__), ROOT / 'tests/cases/run.py'])):
        raise AssertionError('Inputs or validation harness changed during comparison')
    (output / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n', encoding='utf-8')
    if any(summary[c].get('contradictions') for c in ('models', 'parity')):
        raise SystemExit('Contradictory conclusions; inspect summary.json')
    if any(summary[c].get('lost') for c in ('models', 'parity')):
        raise SystemExit('Coverage trade-off; inspect all gains and losses in summary.json')


if __name__ == '__main__':
    main()
