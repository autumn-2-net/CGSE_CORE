import importlib.util
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location('abi', Path(__file__).resolve().parents[2] / 'tools/release/check_abi.py')
abi = importlib.util.module_from_spec(spec)
spec.loader.exec_module(abi)


class ReleaseApiTest(unittest.TestCase):
    def test_preserves_symbols_and_allows_concrete_additions(self):
        old = {'T X 1 java.lang.Object ', 'M X f(long):long 1'}
        self.assertFalse(abi.compare(old, old | {'M X extra():int 1', 'T Y 1 java.lang.Object ', 'M Y f():int 1025'}))

    def test_rejects_removed_changed_or_new_abstract_contracts(self):
        old = {'T X 1 java.lang.Object ', 'M X f(long):long 1'}
        for current in [old - {'M X f(long):long 1'},
                        {'T X 17 java.lang.Object ', 'M X f(long):long 1'},
                        old | {'M X extra():int 1025'}]:
            self.assertTrue(abi.compare(old, current))

    @unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'JDK required')
    def test_final_class_retains_contract_through_inherited_default(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            source = directory / 'Api.java'
            source.write_text("""
public class Api {
    public interface Work { boolean advance(int n); }
    public interface Cursor extends Work {
        default boolean advance(int n) { return n > 0; }
    }
    public final class Job implements Cursor {}
}
""", encoding='utf-8')
            subprocess.run(['javac', '--release', '17', '-proc:none', str(source)], check=True)
            jar = directory / 'api.jar'
            with zipfile.ZipFile(jar, 'w') as archive:
                for entry in directory.glob('*.class'):
                    archive.write(entry, entry.name)
            inventory = directory / 'surface.txt'
            tool = Path(abi.__file__).with_name('ApiSurface.java')
            subprocess.run(['java', str(tool), str(jar), str(inventory)], check=True)
            current = set(inventory.read_text(encoding='utf-8').splitlines())
        contract = 'T Api$Job 17 java.lang.Object Api$Work'
        method = 'M Api$Job advance(int):boolean 1'
        old = {contract, method}
        self.assertFalse(abi.compare(old, current))
        self.assertEqual(abi.compare(old, current - {method}), [method])
        self.assertTrue(abi.compare({contract, 'M Api$Job advance(long):boolean 1'}, current))
        self.assertTrue(abi.compare({contract + ',java.lang.AutoCloseable'}, current))
        self.assertTrue(abi.compare({contract.replace('java.lang.Object', 'Base')}, current))
        self.assertTrue(abi.compare(old, {row for row in current if not row.startswith('T Api$Cursor ')}))


if __name__ == '__main__':
    unittest.main()
