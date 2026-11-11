"""End-to-end tests of the packaged CLI, generated JVM classes and stdio LSP.
Run after :aurora-cli:shadowJar :aurora-lsp:shadowJar with Python 3 and JDK 21.
"""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from lsp_client import LspClient

ROOT = Path(__file__).resolve().parents[1]
JAVA = str(Path(os.environ['JAVA_HOME']) / 'bin/java') if os.environ.get('JAVA_HOME') else shutil.which('java')
CLI = ROOT / 'aurora-cli/build/libs/aurora-cli-0.1.0-alpha.jar'
LSP = ROOT / 'aurora-lsp/build/libs/aurora-lsp.jar'


class ToolchainTest(unittest.TestCase):
    def cli(self, *args):
        return subprocess.run([JAVA, '-jar', str(CLI), *map(str, args)], cwd=ROOT,
                              text=True, capture_output=True, timeout=30)

    def test_jvm_execution_and_vm_compatibility(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            source = ROOT / 'examples/jvm-basic.ar'
            result = self.cli('compile', source, '--target', 'jvm', '-o', out)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((out / 'AuroraMain.class').read_bytes()[:4], bytes.fromhex('cafebabe'))
            result = subprocess.run([JAVA, '-cp', str(out), 'AuroraMain'], text=True,
                                    capture_output=True, timeout=15)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['120', '0', '1', '2'])
            result = self.cli('run', source)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['120', '0', '1', '2'])
            result = self.cli('compile', source, '-o', out / 'example.arobj')
            self.assertEqual(result.returncode, 0, result.stderr)
            result = self.cli('run', out / 'example.arobj')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['120', '0', '1', '2'])

    def test_jvm_rejects_invalid_and_unsupported_source(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for code in ['fun broken( {', 'val bad: int = "text"', 'class Foo {}']:
                with self.subTest(code=code):
                    source = root / 'bad.ar'
                    source.write_text(code)
                    result = self.cli('compile', source, '--target', 'jvm', '-o', root / 'classes')
                    self.assertNotEqual(result.returncode, 0)
                    self.assertFalse((root / 'classes/AuroraMain.class').exists())

    def test_jvm_strings_and_identifier_encoding(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'strings.ar'
            source.write_text('''use Aurora.Io
fun switch(synchronized: string) -> bool { return synchronized == "a\\n\\\"b" }
Io::println(switch("a\\n\\\"b"))
''')
            result = self.cli('compile', source, '--target', 'jvm', '-o', root, '--class-name', 'System')
            self.assertEqual(result.returncode, 0, result.stderr)
            result = subprocess.run([JAVA, '-cp', str(root), 'System'], text=True, capture_output=True, timeout=15)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), 'true')

    def test_jvm_if_values_and_source_diagnostics(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'conditional.ar'
            source.write_text('''use Aurora.Io
fun choose(n: int) -> int { return n }
fun run() -> void {
    val result: int = 10 + (if false { 100 } elseif true { choose(2) } else { 9 })
    Io::println(result)
}
run()
''')
            result = self.cli('compile', source, '--target', 'jvm', '-o', root)
            self.assertEqual(result.returncode, 0, result.stderr)
            result = subprocess.run([JAVA, '-cp', str(root), 'AuroraMain'], text=True, capture_output=True, timeout=15)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), '12')
            source.write_text('fun bad() -> int {\n    val answer: int = 1\n}\n')
            result = self.cli('compile', source, '--target', 'jvm', '-o', root / 'failed')
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(str(source) + ':1:', result.stderr)
            self.assertIn('missing return', result.stderr.lower())
            self.assertNotIn('$a', result.stderr)
            self.assertFalse((root / 'failed').exists())

    def test_jvm_arrays_and_iteration(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'arrays.ar'
            source.write_text('''use Aurora.Io
fun empty() -> int[] { return [] }
fun total(values: int[]) -> int {
    var result: int = 0
    for value in values { result += value }
    return result
}
fun run() -> void {
    val inferred = [1, 2, 3]
    inferred[1] = 5
    val nested: int[][] = [[7, 8], []]
    Io::println(total(inferred))
    Io::println(empty().length)
    Io::println(nested[0][1])
    Io::println(total([]))
    Io::println(inferred.length)
}
run()
''')
            result = self.cli('compile', source, '--target', 'jvm', '-o', root)
            self.assertEqual(result.returncode, 0, result.stderr)
            result = subprocess.run([JAVA, '-cp', str(root), 'AuroraMain'], text=True, capture_output=True, timeout=15)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['9', '0', '8', '0', '3'])

    def test_jvm_array_errors_reference_aurora_source(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'bad-array.ar'
            source.write_text('fun bad() -> void {\n    val values: int[] = [1, "bad"]\n}\n')
            result = self.cli('compile', source, '--target', 'jvm', '-o', root / 'failed')
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(str(source) + ':2:', result.stderr)
            self.assertNotIn('$a', result.stderr)
            self.assertFalse((root / 'failed').exists())

    def test_explicit_void_and_inferred_return_types(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'returns.ar'
            source.write_text('''use Aurora.Io
fun inferred(n: int) => n + 1
fun show() -> void => Io::println(inferred(41))
show()
''')
            result = self.cli('compile', source, '--target', 'jvm', '-o', root)
            self.assertEqual(result.returncode, 0, result.stderr)
            result = subprocess.run([JAVA, '-cp', str(root), 'AuroraMain'], text=True, capture_output=True, timeout=15)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), '42')
            result = self.cli('run', source)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), '42')

    def execute_jvm(self, code):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / 'program.ar'
            source.write_text(code)
            result = self.cli('compile', source, '--target', 'jvm', '-o', root)
            self.assertEqual(result.returncode, 0, result.stderr)
            result = subprocess.run([JAVA, '-cp', str(root), 'AuroraMain'], text=True,
                                    capture_output=True, timeout=15)
            self.assertEqual(result.returncode, 0, result.stderr)
            return result.stdout.splitlines()

    def test_jvm_global_variables_and_script_order(self):
        self.assertEqual(self.execute_jvm('''use Aurora.Io
Io::println("start")
val seed = 40
var total: int = seed + 2
fun update(seed: int) -> void { total += seed }
update(1)
Io::println(total)
Io::println(seed)
'''), ['start', '43', '40'])

    def test_jvm_ranges_evaluate_bounds_once_and_terminate(self):
        self.assertEqual(self.execute_jvm('''use Aurora.Io
var calls: int = 0
fun bound() -> int { calls += 1; return 3 }
for i in 1 ..= bound() {
    if i == 2 { continue }
    Io::println(i)
}
Io::println(calls)
for i in 1 .. 3 { Io::println(i) }
for i in 3 ..= 1 { Io::println("unexpected") }
for i in 2147483647 ..= 2147483647 { Io::println(i) }
for i in 0 ..= 10 { if i == 1 { break } Io::println(i) }
'''), ['1', '3', '1', '1', '2', '2147483647', '0'])

    def test_jvm_repeat_until_continue_and_break(self):
        self.assertEqual(self.execute_jvm('''use Aurora.Io
var count: int = 0
repeat {
    count += 1
    if count < 3 { continue }
    Io::println(count)
} until count >= 4
repeat { Io::println("once") } until true
repeat { break } until false
'''), ['3', '4', 'once'])

    def test_jvm_rejects_global_val_mutation_and_duplicates(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for code in ['val value: int = 1\nfun bad() -> void { value = 2 }\nbad()',
                         'val value: int = 1; val value: int = 2',
                         'fun same() -> int { return 1 } fun same() -> int { return 2 }']:
                with self.subTest(code=code):
                    source = root / 'invalid.ar'
                    source.write_text(code)
                    result = self.cli('compile', source, '--target', 'jvm', '-o', root / 'classes')
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(str(source), result.stderr)
                    self.assertFalse((root / 'classes').exists())

    def test_jvm_returned_if_and_embedded_assignment(self):
        self.assertEqual(self.execute_jvm('''use Aurora.Io
var calls: int = 0
fun branch(value: int) -> int { calls += 1; return value }
fun choose(condition: bool) -> int { return if condition { branch(10) } else { branch(20) } }
Io::println(choose(true))
Io::println(choose(false))
Io::println(calls)
var x: int = 0
val result: int = (x = 2) + 3
Io::println(x)
Io::println(result)
var values: int[] = [1]
values = []
Io::println(values.length)
val flag: bool = 1 < 2
val negated: bool = !flag
Io::println(flag)
Io::println(negated)
'''), ['10', '20', '2', '2', '5', '0', 'true', 'false'])

    def compile_modules(self, root, entry):
        return self.cli('compile', entry, '--target', 'jvm', '--project-root', root, '-o', root / 'classes')

    def test_jvm_transitive_modules_keep_their_own_scope(self):
        with tempfile.TemporaryDirectory(prefix='aurora modules ') as directory:
            root = Path(directory)
            sources = {
                'Base': 'local fun helper(n: int) => n + 1\npub fun inc(n: int) -> int => helper(n)',
                'Left': 'use Base\npub fun left(n: int) -> int => inc(n)',
                'Right': 'use Base\npub fun right(n: int) -> int => inc(n)',
            }
            for name, code in sources.items():
                (root / (name + '.ar')).write_text(code)
            entry = root / 'main.ar'
            entry.write_text('''use Aurora.Io
use Left
use Right
fun inc(n: int) -> int => 100
Io::println(left(1))
Io::println(right(2))
Io::println(inc(0))
''')
            result = self.compile_modules(root, entry)
            self.assertEqual(result.returncode, 0, result.stderr)
            classes = root / 'classes'
            self.assertEqual(len(list(classes.glob('*.class'))), 4, 'Diamond imports must compile a module once')
            result = subprocess.run([JAVA, '-cp', str(classes), 'AuroraMain'], text=True, capture_output=True, timeout=15)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.splitlines(), ['2', '3', '100'])

    def test_jvm_module_errors_do_not_emit_classes(self):
        cases = [
            ({}, 'use Missing', 'Module not found'),
            ({'A': 'use B\npub fun a() -> int => 1', 'B': 'use A\npub fun b() -> int => 2'}, 'use A', 'Cyclic'),
            ({'A': 'pub fun same() -> int => 1', 'B': 'pub fun same() -> int => 2'}, 'use A\nuse B', 'Ambiguous'),
            ({'A': 'val state: int = 1'}, 'use A', 'function declarations only'),
            ({'A': 'pub fun same() -> int => 1'}, 'use A\nval same: int = 2\nsame()', 'is a variable'),
            ({'A': 'local fun hidden() -> int => 1'}, 'use A\nhidden()', 'call target'),
            ({'A': 'pub fun leak() -> int => entryOnly()'}, 'use A\nfun entryOnly() -> int => 99\nleak()', 'call target'),
        ]
        for sources, entry_code, message in cases:
            with self.subTest(message=message), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                for name, code in sources.items():
                    (root / (name + '.ar')).write_text(code)
                entry = root / 'main.ar'
                entry.write_text(entry_code)
                result = self.compile_modules(root, entry)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn(message.lower(), result.stderr.lower())
                self.assertFalse((root / 'classes').exists())

    def test_jvm_imported_errors_show_imported_source(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            module = root / 'Broken.ar'
            entry = root / 'main.ar'
            entry.write_text('use Broken')
            for code, message in [('pub fun broken( {', 'Parser'),
                                  ('pub fun broken() -> int { val uniqueMarker: int = 1 }', 'missing return')]:
                with self.subTest(code=code):
                    module.write_text(code)
                    result = self.compile_modules(root, entry)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(module.as_uri(), result.stderr)
                    self.assertIn('pub fun broken', result.stderr)
                    self.assertFalse((root / 'classes').exists())

    def server(self, root):
        client = LspClient([JAVA, '-jar', str(LSP)], ROOT)
        response = client.request('initialize', {'processId': None, 'capabilities': {},
                                  'workspaceFolders': [{'uri': root.as_uri(), 'name': root.name}]})
        self.assertTrue(response['capabilities']['hoverProvider'])
        client.send('initialized', {})
        return client

    def test_standalone_lsp(self):
        with self.server(ROOT) as client:
            uri = (ROOT / 'examples/lsp-smoke.ar').as_uri()
            client.open(uri, 'val x: int = "bad"')
            self.assertTrue(client.diagnostics(uri))
            client.send('textDocument/didChange', {'textDocument': {'uri': uri, 'version': 2},
                        'contentChanges': [{'text': 'val x: int = 1'}]})
            self.assertEqual(client.diagnostics(uri), [])
            result = client.request('textDocument/completion', {'textDocument': {'uri': uri},
                                    'position': {'line': 0, 'character': 3}})
            labels = [item['label'] for item in result]
            self.assertIn('x', labels)
            self.assertIn('use', labels)
            self.assertIn('namespace', labels)
            self.assertNotIn('import', labels)
            self.assertNotIn('inject', labels)
            client.send('textDocument/didChange', {'textDocument': {'uri': uri, 'version': 3},
                        'contentChanges': [{'text': 'val flag: bool = 1 < 2'}]})
            self.assertEqual(client.diagnostics(uri), [])
            client.send('textDocument/didChange', {'textDocument': {'uri': uri, 'version': 4},
                        'contentChanges': [{'text': 'val flag: int = 1 < 2'}]})
            self.assertTrue(client.diagnostics(uri))
            client.send('textDocument/didClose', {'textDocument': {'uri': uri}})
            self.assertEqual(client.diagnostics(uri), [])
            untitled = 'untitled:local.ar'
            client.open(untitled, 'val value: int = 1\nval result: int = value')
            self.assertEqual(client.diagnostics(untitled), [])
            locations = client.request('textDocument/definition', {'textDocument': {'uri': untitled},
                                       'position': {'line': 1, 'character': 20}})
            self.assertEqual(locations[0]['uri'], untitled)

    def test_lsp_cross_file_definitions_and_unsaved_modules(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            module = root / 'src/math/Double.ar'
            module.parent.mkdir(parents=True)
            module.write_text('pub fun twice(n: int) -> int => n * 2')
            uri = (root / 'src/main.ar').as_uri()
            source = 'use math.Double\nval result: int = twice(21)'
            with self.server(root) as client:
                client.open(uri, source)
                self.assertEqual(client.diagnostics(uri), [])
                params = {'textDocument': {'uri': uri}, 'position': {'line': 1, 'character': 20}}
                locations = client.request('textDocument/definition', params)
                self.assertEqual(locations[0]['uri'], module.as_uri())
                self.assertEqual(locations[0]['range']['start']['line'], 0)
                client.open(module.as_uri(), 'pub fun twice(n: int) -> string => "changed"')
                self.assertEqual(client.diagnostics(module.as_uri()), [])
                self.assertTrue(client.diagnostics(uri), 'Unsaved module must affect importing documents')
                client.send('textDocument/didClose', {'textDocument': {'uri': module.as_uri()}})
                self.assertEqual(client.diagnostics(module.as_uri()), [])
                self.assertEqual(client.diagnostics(uri), [], 'Closing the buffer must restore the on-disk module')
                module.write_text('pub fun renamed(n: int) -> int => n * 2')
                client.send('workspace/didChangeWatchedFiles', {'changes': [{'uri': module.as_uri(), 'type': 2}]})
                client.diagnostics(uri)
                self.assertEqual(client.request('textDocument/definition', params), [])

    def test_lsp_utf16_positions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            uri = (root / 'unicode.ar').as_uri()
            lines = ['val prefix: string = "😀"; val target: int = 1',
                     'val emoji: string = "😀"; val result: int = target']
            with self.server(root) as client:
                client.open(uri, '\n'.join(lines))
                self.assertEqual(client.diagnostics(uri), [])
                character = len(lines[1][:lines[1].index('target') + 2].encode('utf-16-le')) // 2
                locations = client.request('textDocument/definition', {'textDocument': {'uri': uri},
                                           'position': {'line': 1, 'character': character}})
                self.assertEqual(locations[0]['uri'], uri)
                expected_column = len(lines[0][:lines[0].index('val target')].encode('utf-16-le')) // 2
                self.assertEqual(locations[0]['range']['start'], {'line': 0, 'character': expected_column})
                data = client.request('textDocument/semanticTokens/full', {'textDocument': {'uri': uri}})['data']
                line, column = 0, 0
                positions = []
                for offset in range(0, len(data), 5):
                    delta_line, delta_column, length, kind, modifiers = data[offset:offset + 5]
                    column = column + delta_column if delta_line == 0 else delta_column
                    line += delta_line
                    positions.append((line, column, length))
                target_column = len(lines[0][:lines[0].index('target')].encode('utf-16-le')) // 2
                self.assertIn((0, target_column, len('target')), positions)



if __name__ == '__main__':
    unittest.main()
