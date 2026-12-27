"""Regression for benchmark reporting. Neither tool launches Minecraft."""
from pathlib import Path
import json
import subprocess
import sys
import tempfile
import unittest


class GraphTimingsTest(unittest.TestCase):
    def run_tool(self, lines, *opts, tool='stress', success=True):
        with tempfile.TemporaryDirectory() as root:
            source, dest = (Path(root) / p for p in ('input.log', 'output.json'))
            source.write_text('\n'.join(lines), encoding='utf8')
            script = Path(__file__).parent / 'adapter/tools' / ('summarize-graph-' + tool + '.py')
            run = subprocess.run([sys.executable, '-B', str(script), str(source), str(dest), *opts],
                                 capture_output=True, text=True, encoding='utf8', timeout=10)
            if not success:
                self.assertEqual(1, run.returncode, run.stderr)
                return
            self.assertEqual(0, run.returncode, run.stderr)
            return json.loads(dest.read_text(encoding='utf8'))

    @staticmethod
    def stress(n, old='true', graph='true', left='', right='', graph_ms=4, old_ms=8):
        return (f'[Graph Stress] label=two sample={n} amount=2 old_wall_ms={old_ms} old_setup_ms=1 '
                f'old_run_ms=2 graph_wall_ms={graph_ms} graph_entry_ms=1 graph_solver_ms=2 graph_snapshot_ms=1 '
                f'old_bytes=22 graph_bytes=22 materials_equal=false recipes_equal=false bytes_equal=true '
                f'old_valid={old} graph_valid={graph} old_failure={left} graph_failure={right}')

    end = '[Graph Stress] SUITE COMPLETE'

    def test_valid_but_different_plans(self):
        data = self.run_tool([self.stress(0), self.stress(1), self.end], '--require-valid')['two']
        self.assertTrue(data['all_interpreted_valid'])
        self.assertFalse(data['all_equivalent'])
        self.assertEqual(1, data['paired_samples'])

    def test_timeout_does_not_delete_successful_control(self):
        lines = [self.stress(0), self.stress(1),
                 self.stress(2, graph='false', right='TIMEOUT_30S', graph_ms=30000, old_ms=12), self.end]
        data = self.run_tool(lines)['two']
        self.assertEqual(8, data['warm']['old_wall_ms']['median'])
        self.assertEqual(10, data['warm_by_arm']['old_wall_ms']['median'])
        self.assertEqual(30000, data['observed_warm_elapsed']['graph_wall_ms']['max'])
        self.assertEqual(1, data['warm_status']['graph']['timeout'])
        self.run_tool(lines, '--require-valid', success=False)

    def test_unbalanced_plan_is_not_a_timing_win(self):
        for which in ['old', 'graph']:
            with self.subTest(arm=which):
                lines = [self.stress(0), self.stress(1), self.stress(2, graph_ms=1, **{which: 'false'}), self.end]
                data = self.run_tool(lines)['two']
                self.assertEqual(4, data['warm']['graph_wall_ms']['median'])
                self.assertEqual(1, data['warm_status'][which]['invalid'])
                self.run_tool(lines, '--require-valid', success=False)

    def test_graph_only_is_not_a_pair(self):
        rows = [self.stress(i, old='false', left='NOT_RUN_VARIANT_CAPTURE_FIXTURE', old_ms=0).replace('old_bytes=22','old_bytes=-1') for i in range(2)]
        data = self.run_tool([*rows, self.end], '--require-valid')['two']
        self.assertFalse(data['warm'])
        self.assertNotIn('old_wall_ms', data['observed_warm_elapsed'])
        self.assertEqual(4, data['warm_by_arm']['graph_wall_ms']['median'])
        self.run_tool(rows, '--require-valid', success=False)

    def test_ab_scientific_and_mismatched_amounts(self):
        raw = ('[Graph A/B] amount=2 baseline_setup_ms=3.0E-4 max_fast_ms=1 graph_wall_ms=1.0 '
               'graph_solver_ms=0.3 baseline_bytes=22 graph_bytes=22 physical_inputs_and_recipe_counts=equal')
        stats = self.run_tool([raw, raw], tool='benchmark')
        self.assertEqual(.0003, stats['planks']['warm']['baseline_setup_ms']['median'])
        self.run_tool([raw, raw.replace('amount=2', 'amount=3')], tool='benchmark', success=False)
