"""Rollback checks use synthetic directories and never touch a real server."""
from pathlib import Path
import importlib.util
import json
import tempfile
import zipfile
import unittest

spec = importlib.util.spec_from_file_location('migration_live_runner', Path(__file__).with_name('run.py'))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class RollbackTest(unittest.TestCase):
    def test_preserve_options_section(self):
        for header, indent in [('', ''), ('ae:\n', '  ')]:
            key = 'ae2GraphPlannerMaxSteps'
            self.assertEqual(runner.set_option(header + indent + key + ': 1\n', key, 2),
                             header + indent + key + ': 2\n')
        for before in ['', 'key: 1\nae:\n  key: 1']:
            with self.assertRaises(RuntimeError):
                runner.set_option(before, 'key', 2)

    def test_replacement_deletion_and_new_file_restore(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            server, output = root / 'server', root / 'output'
            server.mkdir()
            output.mkdir()
            old = server / 'previous.jar'
            old.write_bytes(b'old jar bytes')
            config = server / 'config.txt'
            config.write_bytes(b'original config\r\n')
            changes = runner.Changes(server.resolve(), output.resolve())
            changes.remove(old)
            changes.write(config, b'changed')
            changes.write(config, b'changed again')
            changes.write(server / 'new.jar', b'new jar bytes')
            manifest = json.loads((output / 'restore.json').read_text(encoding='utf-8'))
            recovered = runner.Changes(server.resolve(), output.resolve())
            recovered.entries = manifest['files']
            recovered.restore()
            self.assertEqual(b'old jar bytes', old.read_bytes())
            self.assertEqual(b'original config\r\n', config.read_bytes())
            self.assertFalse((server / 'new.jar').exists())

    def test_escape_rejected_before_mutation(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            server, output = root / 'server', root / 'output'
            server.mkdir()
            output.mkdir()
            outside = root / 'player-install.jar'
            outside.write_bytes(b'untouched')
            changes = runner.Changes(server.resolve(), output.resolve())
            with self.assertRaisesRegex(RuntimeError, 'outside the selected server'):
                changes.write(server / '..' / outside.name, b'changed')
            self.assertEqual(b'untouched', outside.read_bytes())
            self.assertFalse((output / 'restore.json').exists())

class MigrationArchiveTest(unittest.TestCase):
    capture = '[AEDUMP Migration] CAPTURE PASS id=7 result=FEASIBLE_NOT_PROVEN_OPTIMAL recipes=2'
    limit = '[AEDUMP Migration] AUTO PASS id=9 file=example.zip'

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.manual = self.archive('7', '100', 'manual', 'FEASIBLE_NOT_PROVEN_OPTIMAL')
        self.auto = self.archive('9', '1000000000000', 'automatic', 'ERROR', 'wrapped SEARCH_LIMIT')

    def archive(self, order, amount, trigger, status, error=None):
        path = self.root / (order + '.zip')
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('request.json', json.dumps({'id': order, 'engine': 'CGSE', 'amount': amount,
                             'strategy': 'REPORT_MISSING_ITEMS', 'replan': False,
                             'target_registry_id': 'minecraft:netherite_upgrade_smithing_template'}))
            archive.writestr('result.json', json.dumps({'status': status, 'trigger': trigger, 'exception': error}))
        return path

    def test_both_fixture_archive_ids(self):
        unrelated = self.archive('8', '1', 'automatic', 'ERROR')
        rows = runner.migration_archives([unrelated, self.manual, self.auto], self.capture, self.limit)
        self.assertEqual(rows, ['automatic', 'manual', 'automatic'])
        with self.assertRaisesRegex(RuntimeError, 'Missing archive'):
            runner.migration_archives([unrelated, self.manual], self.capture, self.limit)

    def test_wrong_request_and_wrong_limit_do_not_pass(self):
        self.archive('9', '42', 'automatic', 'ERROR', 'SEARCH_LIMIT')
        with self.assertRaisesRegex(RuntimeError, 'differs'):
            runner.migration_archives([self.manual, self.auto], self.capture, self.limit)
        self.archive('9', '1000000000000', 'automatic', 'ERROR', 'MEMORY_LIMIT')
        with self.assertRaisesRegex(RuntimeError, 'budget-failure'):
            runner.migration_archives([self.manual, self.auto], self.capture, self.limit)

    def test_integral_js_number(self):
        self.assertEqual(['manual', 'automatic'], runner.migration_archives(
            [self.manual, self.auto], self.capture.replace('7 ', '7.0 '), self.limit.replace('9 ', '9.0 ')))
        with self.assertRaises(RuntimeError):
            runner.migration_archives([self.manual, self.auto], self.capture.replace('7 ', '7.1 '), self.limit)

    def test_failed_template_plan(self):
        self.archive('7', '100', 'manual', 'MISSING_INPUT')
        with self.assertRaisesRegex(RuntimeError, 'template order'):
            runner.migration_archives([self.manual, self.auto], self.capture, self.limit)


if __name__ == '__main__':
    unittest.main()
