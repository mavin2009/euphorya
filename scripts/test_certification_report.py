#!/usr/bin/env python3
"""Adversarial checks for false-green evidence; only temporary fixtures are modified."""
import json
from pathlib import Path
import shutil
import tempfile
import unittest
import certification_report as gate

class EvidenceGateTest(unittest.TestCase):
    def setUp(self):
        self.original = gate.ROOT, gate.UPSTREAM, gate.SCOPE
        self.temporary = tempfile.TemporaryDirectory(prefix='euphorya-evidence-gate-')
        gate.ROOT = Path(self.temporary.name)
        gate.UPSTREAM = gate.ROOT / 'euphorya-conformance/src/test/resources/upstream'
        shutil.copytree(self.original[1], gate.UPSTREAM)
        gate.SCOPE = gate.ROOT / 'certification/scope.json'
        gate.SCOPE.parent.mkdir(); shutil.copyfile(self.original[2], gate.SCOPE)
        self.scope = json.loads(gate.SCOPE.read_text())
        directory = gate.ROOT / 'euphorya-conformance/target/conformance'; directory.mkdir(parents=True)
        for suite, selection in self.scope['suites'].items():
            (directory / (suite + '.tsv')).write_text(''.join(case + '\t' + ('unsupported' if case in selection.get('expected_unsupported', {}) else 'passed') + '\n' for case in selection['cases']))
    def tearDown(self):
        gate.ROOT, gate.UPSTREAM, gate.SCOPE = self.original
        self.temporary.cleanup()
    def test_changed_fixture_rejected(self):
        (gate.UPSTREAM / 'w3c/term-1.rq').write_text('SELECT * WHERE {}')
        with self.assertRaisesRegex(ValueError, 'Changed upstream'): gate.verify_inputs()
    def test_untracked_fixture_rejected(self):
        (gate.UPSTREAM / 'w3c/untracked.rq').write_text('SELECT * WHERE {}')
        with self.assertRaisesRegex(ValueError, 'inventory changed'): gate.verify_inputs()
    def test_missing_case_rejected(self):
        path = gate.ROOT / 'euphorya-conformance/target/conformance/w3c-basic.tsv'
        path.write_text('\n'.join(path.read_text().splitlines()[1:]) + '\n')
        with self.assertRaisesRegex(ValueError, 'Missing or unexpected cases'): gate.report(gate.fingerprint())
    def test_changed_source_rejected(self):
        before = gate.fingerprint(); gate.SCOPE.write_text(gate.SCOPE.read_text() + '\n')
        with self.assertRaisesRegex(ValueError, 'Sources changed'): gate.report(before)
    def test_no_junit_reports_rejected(self):
        with self.assertRaisesRegex(ValueError, 'Missing module test reports'): gate.report(gate.fingerprint())

if __name__ == '__main__': unittest.main()
