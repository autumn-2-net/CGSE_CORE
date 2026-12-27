"""Summarize serial same-JVM MAX_FAST / Graph stress measurements, preserving failures."""
import argparse
import json
import math
from pathlib import Path
from collections import Counter
import statistics

METRICS = ('old_wall_ms', 'old_setup_ms', 'old_run_ms', 'graph_wall_ms', 'graph_entry_ms',
           'graph_solver_ms', 'graph_snapshot_ms')


def timings(rows, keys):
    measured = {}
    for key in keys:
        values = sorted(row[key] for row in rows)
        if values:
            measured[key] = {'median': statistics.median(values),
                             'p95_nearest_rank': values[math.ceil(.95 * len(values)) - 1],
                             'min': values[0], 'max': values[-1]}
    return measured


def outcome(row, arm):
    failure = row[arm + '_failure']
    if arm == 'old' and failure == 'NOT_RUN_VARIANT_CAPTURE_FIXTURE':
        if row.get('old_valid') or row.get('old_bytes', -1) != -1 or row['old_wall_ms'] != 0:
            raise ValueError('Skipped control has a reported result')
        return 'not_run'
    if failure:
        if row.get(arm + '_valid'):
            raise ValueError('Failed sample also marked valid')
        return 'timeout' if failure == 'TIMEOUT_30S' else 'failed'
    valid = row.get(arm + '_valid')
    if valid is None:
        return 'unchecked'
    return 'valid' if valid else 'invalid'


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('log', type=Path)
parser.add_argument('output', type=Path)
parser.add_argument('--require-valid', action='store_true',
                    help='also require a finished suite and positive fixture checks on every attempted arm')
args = parser.parse_args()
raw = args.log.read_bytes()
encoding = 'utf-16' if raw.startswith((b'\xff\xfe', b'\xfe\xff')) else 'utf-8-sig'
groups = {}
complete = False
for line in raw.decode(encoding, errors='replace').splitlines():
    if '[Graph Stress] CASE ' in line:
        complete = False
    if '[Graph Stress] SUITE COMPLETE' in line:
        complete = True
    if '[Graph Stress] FAILED' in line:
        raise ValueError('Probe failed while recording stress samples')
    if '[Graph Stress] label=' not in line:
        continue
    complete = False
    data = line.split('[Graph Stress] ', 1)[1]
    header, failures = data.split(' old_failure=', 1)
    fields = [entry.split('=', 1) for entry in header.split()]
    row = dict(fields)
    if len(row) != len(fields):
        raise ValueError('Duplicate sample counter')
    row['old_failure'], row['graph_failure'] = failures.split(' graph_failure=', 1)
    for key in ('sample', 'amount', 'old_bytes', 'graph_bytes', 'old_raw', 'graph_raw'):
        if key in row:
            row[key] = int(row[key])
    for key in METRICS:
        value = float(row[key])
        if not math.isfinite(value) or value < 0:
            raise ValueError(f'Invalid {key}')
        row[key] = value
    for key in ('materials_equal', 'recipes_equal', 'bytes_equal', 'old_valid', 'graph_valid'):
        if key in row:
            if row[key] not in ('true', 'false'):
                raise ValueError(f'Invalid {key}')
            row[key] = row[key] == 'true'
    for arm in ('old', 'graph'):
        row[arm + '_status'] = outcome(row, arm)
    groups.setdefault((row['label'], row['amount']), []).append(row)
if not groups:
    raise ValueError('No completed stress samples')
report = {}
for (label, amount), rows in groups.items():
    warm = [row for row in rows if row['sample'] > 0]
    if [r['sample'] for r in rows] != list(range(len(rows))):
        raise ValueError(f'{label}: repeated or incomplete sample series')
    # Never compare different survivors. Report successful one-sided samples
    # and actual elapsed time, including failures, in separate columns.
    paired = [r for r in warm if r['old_status'] == r['graph_status'] == 'valid']
    measured = timings(paired, METRICS)
    counts, by_arm, elapsed = {}, {}, {}
    for arm in ('old', 'graph'):
        status = arm + '_status'
        counts[arm] = dict(Counter(r[status] for r in warm))
        valid = [r for r in warm if r[status] == 'valid']
        by_arm.update(timings(valid, [k for k in METRICS if k.startswith(arm + '_')]))
        elapsed.update(timings([r for r in warm if r[status] != 'not_run'], [arm + '_wall_ms']))
    name = label if len({key[1] for key in groups}) == 1 else f'{label}@{amount}'
    report[name] = {'samples': len(rows), 'first': rows[0], 'warm_samples': len(warm),
                     'suite_complete': complete, 'warm_status': counts, 'paired_samples': len(paired),
                     'warm_by_arm': by_arm, 'observed_warm_elapsed': elapsed,
                     'all_equivalent': all(row['materials_equal'] and row['recipes_equal'] and row['bytes_equal'] for row in rows),
                     'all_interpreted_valid': all(row['old_status'] == row['graph_status'] == 'valid' for row in rows),
                     'all_graph_valid': all(row['graph_status'] == 'valid' for row in rows),
                     'warm': measured, 'rows': rows}
args.output.parent.mkdir(parents=True, exist_ok=True)
args.output.write_text(json.dumps(report, indent=2), encoding='utf-8')
for label, data in report.items():
    print(label, 'samples=', data['samples'], 'equivalent=', data['all_equivalent'])
    print('  warm valid pairs=', data['paired_samples'], 'of', data['warm_samples'], data['warm_status'])
    if data['warm']:
        for key in ('old_wall_ms', 'graph_wall_ms', 'graph_solver_ms', 'graph_snapshot_ms'):
            if key in data['warm']:
                print(' ', key, data['warm'][key])
    else:
        print(' ', data['first'])

if args.require_valid and (not complete or any(r['graph_status'] != 'valid' or
        r['old_status'] not in ('valid', 'not_run') for rows in groups.values() for r in rows)):
    raise SystemExit('Probe incomplete or attempted plan lacked an independent validity check')
