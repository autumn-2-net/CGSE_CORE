# Copyright (c) 2026 autumn
# SPDX-License-Identifier: MPL-2.0

import unittest

from compare_count_models import compare, samples


class CountComparisonTest(unittest.TestCase):
    def setUp(self):
        self.inputs = [{'id': 'm0'}, {'id': 'm1'}]
        self.lines = ['COST m0 5 4 2 32 0 300 220 14', 'm0\tPASS\tSAT\twork=5',
                      'COST m1 7 7 0 16 0 420 -1 -1', 'm1\tUNRESOLVED\twork=7\tnegative=pending']

    def read(self, *lines):
        return samples(lines or self.lines, 'models', self.inputs, 32)

    def test_costs_include_failed_search_but_pair_matching_conclusions_separately(self):
        rows, costs = self.read()
        arm = {'baseline': rows, 'candidate': rows, 'costs': {'baseline': costs, 'candidate': costs}}
        compare(arm)
        self.assertEqual({'SAT': 1, 'UNRESOLVED': 1}, arm['outcomes']['baseline'])
        self.assertEqual(12, arm['all']['baseline']['work']['total'])
        self.assertEqual(32, arm['all']['baseline']['peak']['max'])
        self.assertNotIn('total', arm['all']['baseline']['peak'])
        self.assertIsNone(arm['all']['baseline']['cpu_ns'])
        self.assertIsNone(arm['all']['baseline']['allocated_bytes'])
        self.assertEqual(14, arm['same_conclusion']['candidate']['allocated_bytes']['total'])
        self.assertEqual(5, arm['same_conclusion']['candidate']['work']['total'])

    def test_cost_records_must_be_complete_ordered_and_balance(self):
        a, b, c, d = self.lines
        for lines in ((a, b, a, b), (a, b, c, b), (c, d, a, b), (a, b, d),
                      (a, b, c, d, c), (a, b.replace('=5', '=4'), c, d),
                      (a, 'm0\tPASS\twork=5', c, d), (a, 'm0\tPASS\tUNKNOWN\twork=5', c, d),
                      (a, b, c, d.replace('UNRESOLVED', 'FAIL'))):
            with self.subTest(lines=lines), self.assertRaises(ValueError):
                self.read(*lines)
        for bad in ('4 0 32 0', '4 3 32 0', '5 0 33 0', '5 0 32 1', '5 0 32 -1'):
            with self.subTest(row=bad), self.assertRaises(ValueError):
                self.read(a.replace('4 2 32 0', bad), b, c, d)
        with self.assertRaises(ValueError):
            self.read(a.replace('220', '-2'), b, c, d)

    def test_contradictions_are_distinct_from_coverage_moves(self):
        a = {'u': ['UNSUPPORTED'], 'v': ['PASS', 'SAT'], 'w': ['PASS', 'UNSAT']}
        b = {'u': ['PASS', 'SAT'], 'v': ['UNRESOLVED'], 'w': ['PASS', 'SAT']}
        item = {'baseline': a, 'candidate': b}
        compare(item)
        self.assertEqual(['u'], item['gained'])
        self.assertEqual(['v'], item['lost'])
        self.assertEqual(['w'], item['contradictions'])
        with self.assertRaises(ValueError):
            compare({'baseline': a, 'candidate': dict(reversed(b.items()))})

    def test_parity_checks_identity_and_the_independent_oracle(self):
        lines = [f'{n}/{g}/{o}/{m}\tUNKNOWN\t5' for n in (5, 9, 17, 25, 33, 41)
                 for g in (3, 5) for o in range(3) for m in ('false', 'true')]
        lines[0] = '5/3/0/false\tUNSAT\t0'
        lines[1] = '5/3/0/true\tSAT\t17'
        self.assertEqual(72, len(samples(lines, 'parity', [], 32)[0]))
        for bad in ('5/3/0/false\tSAT\t0', '5/3/0/true\tSAT\t17', '3/3/0/false\tUNSAT\t0'):
            with self.subTest(row=bad), self.assertRaises(ValueError):
                samples([bad, *lines[1:]], 'parity', [], 32)
