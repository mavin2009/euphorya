#!/usr/bin/env python3
"""Prove package guard failures without mutating the checkout under test."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ArchitectureGuardTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        files = [ROOT / 'pom.xml', ROOT / 'scripts/check_architecture.py']
        files += list(ROOT.glob('euphorya-*/pom.xml'))
        files += list(ROOT.glob('modules/*/pom.xml'))
        files += list(ROOT.glob('euphorya-cypher/src/main/antlr4/**/*.g4'))
        for source in files:
            destination = self.root / source.relative_to(ROOT)
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, destination)

    def check(self):
        return subprocess.run(['python3', str(self.root / 'scripts/check_architecture.py')],
                              text=True, capture_output=True)

    def write_java(self, module, kind, package, content):
        path = self.root / f'euphorya-{module}/src/{kind}/java' / package.replace('.', '/') / 'Example.java'
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)

    def test_valid_inventory(self):
        result = self.check()
        self.assertEqual(0, result.returncode, result.stderr)

    def test_directory_must_match_package(self):
        self.write_java('engine', 'main', 'io.euphorya.engine', 'package io.euphorya.wrong;\nclass Example {}')
        result = self.check()
        self.assertNotEqual(0, result.returncode)
        self.assertIn('package must match source directory', result.stderr)

    def test_internal_import_cannot_cross_module_boundary(self):
        for kind in ('main', 'test'):
            with self.subTest(kind=kind):
                self.write_java('engine', kind, 'io.euphorya.engine',
                                'package io.euphorya.engine;\nimport io.euphorya.runtime.internal.rdf.RdfOperators;\nclass Example {}')
                result = self.check()
                self.assertNotEqual(0, result.returncode)
                self.assertIn('internal implementation import crosses module boundary', result.stderr)
                shutil.rmtree(self.root / f'euphorya-engine/src/{kind}')

    def test_own_internal_and_shared_support_are_allowed(self):
        self.write_java('engine', 'main', 'io.euphorya.engine',
                        'package io.euphorya.engine;\nimport io.euphorya.engine.internal.compile.SelectCompiler;\n'
                        'import io.euphorya.source.support.SourceCursor;\nclass Example {}')
        result = self.check()
        self.assertEqual(0, result.returncode, result.stderr)


if __name__ == '__main__':
    unittest.main()
