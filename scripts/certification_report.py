#!/usr/bin/env python3
"""Pinned inputs + exact test inventory + reproducible, deliberately non-certifying evidence."""
from pathlib import Path
import argparse, hashlib, json, platform, subprocess, sys
import xml.etree.ElementTree as ET
from datetime import datetime, timezone

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = ROOT / 'euphorya-conformance/src/test/resources/upstream'
SCOPE = ROOT / 'certification/scope.json'

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def fingerprint():
    paths = []
    for path in ROOT.rglob('*'):
        if not path.is_file(): continue
        relative = path.relative_to(ROOT)
        if any(part in ('.git', '.codemap', '.VSCodeCounter', 'target', '__pycache__') for part in relative.parts): continue
        if relative.parts[0] in ('scripts', 'certification', 'modules', '.github') or relative.parts[0].startswith('euphorya-') or relative.as_posix() == 'pom.xml':
            paths.append(path)
    hasher = hashlib.sha256()
    for path in sorted(paths):
        hasher.update(path.relative_to(ROOT).as_posix().encode() + b'\0' + path.read_bytes() + b'\0')
    return hasher.hexdigest()

def verify_inputs():
    provenance = json.loads((UPSTREAM / 'provenance.json').read_text())
    declared = set()
    for item in provenance['files']:
        path = (UPSTREAM / item['path']).resolve()
        if not path.is_relative_to(UPSTREAM) or item['path'] in declared:
            raise ValueError('Invalid or duplicate upstream path')
        if digest(path) != item['sha256']: raise ValueError('Changed upstream input: ' + item['path'])
        declared.add(item['path'])
    actual = {p.relative_to(UPSTREAM).as_posix() for p in UPSTREAM.rglob('*') if p.is_file() and p.name != 'provenance.json'}
    if actual != declared: raise ValueError('Upstream file inventory changed')
    return provenance

def report(expected_hash):
    provenance = verify_inputs()
    if fingerprint() != expected_hash: raise ValueError('Sources changed during verification; rerun the verification script')
    scope = json.loads(SCOPE.read_text())
    if scope['certification_status'] != 'not_certified': raise ValueError('This harness cannot grant certification')
    evidence = {}
    for suite, selection in scope['suites'].items():
        path = ROOT / 'euphorya-conformance/target/conformance' / (suite + '.tsv')
        rows = [line.split('\t') for line in path.read_text().splitlines()]
        results = dict(rows)
        if len(rows) != len(results) or len(selection['cases']) != len(set(selection['cases'])): raise ValueError('Duplicate test identity: ' + suite)
        if set(results) != set(selection['cases']): raise ValueError('Missing or unexpected cases: ' + suite)
        unsupported = selection.get('expected_unsupported', {})
        if set(unsupported) - set(selection['cases']): raise ValueError('Unknown unsupported case: ' + suite)
        for case, outcome in results.items():
            if outcome != ('unsupported' if case in unsupported else 'passed'): raise ValueError('Unexpected outcome: ' + case)
        evidence[suite] = {'scope': selection['scope'], 'passed': sum(v == 'passed' for v in results.values()),
                           'unsupported': len(unsupported), 'unsupported_reasons': unsupported, 'cases': results}
    totals = {'tests': 0, 'failures': 0, 'errors': 0, 'skipped': 0}
    tested_modules = set()
    junit_hashes = {}
    for path in sorted(ROOT.glob('euphorya-*/target/*-reports/TEST-*.xml')):
        suite = ET.parse(path).getroot()
        tested_modules.add(path.relative_to(ROOT).parts[0])
        for key in totals: totals[key] += int(suite.get(key, '0'))
        junit_hashes[path.relative_to(ROOT).as_posix()] = digest(path)
    if set(scope['required_test_modules']) - tested_modules: raise ValueError('Missing module test reports')
    if not totals['tests'] or any(totals[k] for k in ('failures', 'errors', 'skipped')): raise ValueError('JUnit failures/errors/skips or no tests')
    output = ROOT / 'target/certification'; output.mkdir(parents=True, exist_ok=True)
    java = subprocess.run(['java', '-version'], text=True, capture_output=True, check=True)
    result = {'schema_version': 1, 'certification_status': 'not_certified', 'verification_status': 'passed',
              'created_utc': datetime.now(timezone.utc).isoformat(), 'source_sha256': expected_hash,
              'scope_sha256': digest(SCOPE), 'provenance_sha256': digest(UPSTREAM / 'provenance.json'),
              'upstream_revisions': {k: v for k, v in provenance.items() if k != 'files'},
              'environment': {'java': (java.stdout + java.stderr).strip(), 'os': platform.system(), 'architecture': platform.machine()},
              'junit_totals': totals, 'junit_report_sha256': junit_hashes, 'suites': evidence,
              'limits': ['Subset compatibility evidence, not independent certification or full SPARQL/openCypher conformance.',
                         'No comparison with Apache Rya was executed; no superiority claim follows.',
                         'No latency distribution, production scale, power-loss certification or complete driver/platform matrix.']}
    (output / 'report.json').write_text(json.dumps(result, indent=2) + '\n')
    lines = ['@prefix earl: <http://www.w3.org/ns/earl#> .',
             '<urn:euphorya:verification> a earl:Software .', '<urn:euphorya:0.1.0-SNAPSHOT> a earl:TestSubject .']
    for case, outcome in sorted(evidence['w3c-basic']['cases'].items()):
        earl_outcome = 'passed' if outcome == 'passed' else 'failed'
        lines.append('[] a earl:Assertion ; earl:assertedBy <urn:euphorya:verification> ; earl:subject <urn:euphorya:0.1.0-SNAPSHOT> ; '
                     'earl:test <' + case + '> ; earl:mode earl:automatic ; earl:result [ a earl:TestResult ; earl:outcome earl:' + earl_outcome + ' ] .')
    (output / 'w3c-basic-earl.ttl').write_text('\n'.join(lines) + '\n')
    (output / 'scope.json').write_bytes(SCOPE.read_bytes())
    (output / 'provenance.json').write_bytes((UPSTREAM / 'provenance.json').read_bytes())
    (output / 'SHA256SUMS').write_text(''.join(digest(p) + '  ' + p.name + '\n' for p in sorted(output.iterdir()) if p.is_file() and p.name != 'SHA256SUMS'))
    print(json.dumps({'verification_status': 'passed', 'certification_status': 'not_certified', 'junit_totals': totals,
                      'suite_counts': {k: {'passed': v['passed'], 'unsupported': v['unsupported']} for k, v in evidence.items()}, 'report': str(output / 'report.json')}))

if __name__ == '__main__':
    parser = argparse.ArgumentParser(); parser.add_argument('command', choices=['inputs', 'fingerprint', 'report']); parser.add_argument('--source-hash')
    args = parser.parse_args()
    try:
        if args.command == 'inputs': print('Pinned input hashes passed:', len(verify_inputs()['files']))
        elif args.command == 'fingerprint': print(fingerprint())
        else:
            if not args.source_hash: raise ValueError('Run scripts/verify-certification.sh to capture the source fingerprint before testing')
            report(args.source_hash)
    except (ValueError, OSError, KeyError, ET.ParseError) as error:
        sys.exit('Certification evidence rejected: ' + str(error))
