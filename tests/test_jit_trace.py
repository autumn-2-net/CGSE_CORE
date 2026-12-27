"""Independent checks for malformed traces and genuine policy regressions."""
import contextlib
import importlib.util
import io
from pathlib import Path
import unittest
from unittest.mock import Mock

spec = importlib.util.spec_from_file_location("jit_traces", Path(__file__).parent / "core" / "analyze_jit.py")
trace = importlib.util.module_from_spec(spec)
spec.loader.exec_module(trace)


def data(*rows):
    return Mock(read_text=Mock(return_value="\n".join(rows)))


def pair(row):
    return (row.replace("ENGINE", "GRAPH"), row.replace("ENGINE", "JIT_GRAPH"))


class TestJitTraces(unittest.TestCase):
    sim = "SIM case=x backend=ENGINE ticks=2 checks=2 pushes=2 first=0 idle=0 finish=2 busy=2 probes=2 peak=1 partial=1 reordered=0"
    sim_end = "JitPipelineTest PASS"
    scale = "SCALE case=x backend=ENGINE nodes=1 ticks=0 pushes=2"
    start = "INPUT seed=3 providerSeed=8 case=x"
    total = "SUMMARY cases=1 nodes=1 graphPushes=2 jitPushes=2 faster=0 equal=1 slower=0 violations=0"
    pool = "case=x backend=ENGINE ticks=9 pushes=2 probes=3 peak=1 busy=5 idle=4 overlap=0 overtakes=0 partial=1 reordered=0"

    def test_valid_and_slower(self):
        first, second = pair(self.sim)
        baseline = trace.traces(data(first, second, self.sim_end))
        changed = trace.traces(data(first, second.replace("ticks=2", "ticks=3"), self.sim_end))
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(["x"], trace.compare(baseline, changed, None))

    def test_graph_control(self):
        first, second = pair(self.sim)
        baseline = trace.traces(data(first, second, self.sim_end))
        with contextlib.redirect_stdout(io.StringIO()):
            for key in ("partial=1", "reordered=0"):
                changed = trace.traces(data(first.replace(key, key[:-1] + "2"), second, self.sim_end))
                with self.assertRaises(ValueError):
                    trace.compare(baseline, changed, None)

    def test_invalid_counter(self):
        for bad in (self.sim + " ticks=2", self.sim.replace("probes=2", "probes=-1")):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                trace.traces(data(*pair(bad), self.sim_end))

    def test_scale_summary(self):
        rows = self.start, *pair(self.scale)
        self.assertEqual(2, len(trace.workloads(data(*rows, self.total, "JitScaleTest PASS"))))
        for summary in (self.total.replace("equal=1", "equal=0"), self.total.replace("violations=0", "violations=2")):
            with self.subTest(summary=summary), self.assertRaises(ValueError):
                trace.workloads(data(*rows, summary, "JitScaleTest PASS"))

    def test_pool_accounting(self):
        rows = list(pair("POOL pool=A " + self.pool)) + list(pair("CONTENTION pools=1 " + self.pool))
        end = "JitMachineContentionTest PASS"
        self.assertEqual(2, len(trace.workloads(data(*rows, end))))
        for malformed in (rows[1:], [rows[0].replace("busy=5", "busy=6"), *rows[1:]]):
            with self.assertRaises(ValueError):
                trace.workloads(data(*malformed, end))
