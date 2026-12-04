#!/usr/bin/env python3
"""Opt-in external-data federation exercise with an independent RDFLib SPARQL oracle.

The supplied workload declares test-only CSV roles, reference resolution and queries.
Neither the database nor this runner contains a source-specific entity dictionary.
Requires RDFLib 7 and the test classes/classpath built by exercise-csv.sh.
"""
import argparse
import base64
from collections import Counter
import csv
from decimal import Decimal
import hashlib
import json
import os
from pathlib import Path
import subprocess
import unicodedata
from urllib.parse import quote
import rdflib
from rdflib import Graph, URIRef, Literal, XSD
from certification_report import fingerprint

ROOT = Path(__file__).resolve().parents[1]


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def normalize(value):
    return unicodedata.normalize('NFKC', value).strip().upper().lower()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('file', type=Path)
    parser.add_argument('--workload', required=True, type=Path)
    parser.add_argument('--reference-rdf', required=True, type=Path)
    parser.add_argument('--enrichment-file', required=True, type=Path)
    args = parser.parse_args()
    path = args.file.resolve()
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    workload = json.loads(args.workload.read_text())
    with path.open(newline='', encoding='utf-8') as stream:
        rows = list(csv.DictReader(stream))
    keys = workload['keys']
    require(len({tuple(r[k] for k in keys) for r in rows}) == len(rows), 'Non-unique workload keys')
    output = ROOT/'target/federation-exercise'
    output.mkdir(parents=True, exist_ok=True)
    (output/'report.json').unlink(missing_ok=True)
    cp = os.pathsep.join([str(ROOT/'euphorya-cli/target/test-classes'), str(ROOT/'euphorya-cli/target/classes'),
                         (ROOT/'euphorya-cli/target/classpath.txt').read_text().strip()])
    java = str(Path(os.environ['JAVA_HOME'])/'bin/java') if os.environ.get('JAVA_HOME') else 'java'
    command = [java, '-Xmx256m', '-cp', cp, 'io.euphorya.cli.ExternalTableExercise', str(path), ','.join(keys)]
    empty = output/'discovery.tsv'
    empty.write_text('')
    discovered = subprocess.run(command+[str(empty)], text=True, capture_output=True, check=True, timeout=90)
    schema = json.loads(discovered.stdout.splitlines()[0])['schema']
    graph = Graph().parse(args.reference_rdf, format='turtle')
    # Independent reference query supplies candidate records. Context and ambiguity are checked
    # here over input rows; this does not call Euphorya's resolver or reuse its derived results.
    reference = list(graph.query(workload['resolution_query']))
    roles = workload['roles']
    candidates = {}
    for record in reference:
        key = (normalize(str(record.label)), normalize(str(record.context)))
        candidates.setdefault(key, set()).add((record.entity, record.projection, record.projection_entity))
    predicate = lambda c: URIRef('urn:exercise:input/rows/column/'+quote(c, safe=''))
    datatypes = {'INTEGER':XSD.long, 'DECIMAL':XSD.decimal, 'FLOATING':XSD.double, 'BOOLEAN':XSD.boolean, 'TEXT':XSD.string}
    resolved = []
    for i, row in enumerate(rows):
        subject = URIRef('urn:oracle:row:'+str(i))
        for column in workload['source_columns']:
            if row[column] != '\\N':
                graph.add((subject, predicate(column), Literal(row[column], datatype=datatypes[schema[column]], normalize=False)))
        matches = candidates.get((normalize(row[roles['label']]), normalize(row[roles['context']])), set())
        if len(matches) == 1:
            entity, projection, target = next(iter(matches))
            graph.add((subject, predicate(roles['label']+'_entity'), entity))
            graph.add((subject, predicate(roles['projection']), Literal(str(projection), datatype=XSD.string)))
            graph.add((subject, predicate(roles['projection']+'_entity'), target))
            resolved.append(row)
    require(resolved, 'The supplied reference graph resolves no source rows')
    selected = Literal(resolved[0][keys[0]], datatype=datatypes[schema[keys[0]]], normalize=False).n3()
    cases = workload['cases']
    def canonical(record, case):
        return tuple(sorted((key, str(Decimal(value).normalize()) if key in case.get('numeric_outputs', []) else value)
                            for key, value in record.items() if value is not None))
    expected = []
    for case in cases:
        case['query'] = case['query'].replace('{{selected_key}}', selected)
        answers = [{str(k):str(v) for k,v in result.asdict().items()} for result in graph.query(case['query'])]
        require(answers or case.get('allow_empty'), 'Vacuous oracle case: '+case['name'])
        expected.append(answers)
    results = {}
    for mode in ('baseline', 'optimized'):
        query_file = output/(mode+'.tsv')
        # Separate processes give each mode a fresh source/index generation. Each case repeats
        # immediately in the same session to measure bounded resolution/postings reuse.
        query_file.write_text(''.join('sparql\t'+base64.b64encode(case['query'].encode()).decode()+'\t'+mode+'\n'
                                     for case in cases for _ in range(2)))
        run = subprocess.run(command+[str(query_file), str(args.reference_rdf.resolve()), str(args.enrichment_file.resolve())],
                             text=True, capture_output=True, timeout=240)
        (output/(mode+'.jsonl')).write_text(run.stdout)
        (output/(mode+'.log')).write_text(run.stderr)
        require(run.returncode == 0, mode+' execution failed: '+run.stderr[-3000:])
        records = [json.loads(line) for line in run.stdout.splitlines()]
        stats = [r for r in records if r['event']=='query']
        require(len(stats)==len(cases)*2, 'Missing query metrics')
        for i, case in enumerate(cases):
            for repeat in range(2):
                number=i*2+repeat
                actual=[r['values'] for r in records if r['event']=='row' and r['case']==number]
                left=[canonical(r,case) for r in actual]
                right=[canonical(r,case) for r in expected[i]]
                require(left==right if case.get('ordered') else Counter(left)==Counter(right),
                        f"{mode}/{case['name']}/{repeat}: oracle mismatch: {actual[:3]} vs {expected[i][:3]}")
        results[mode]=stats
    comparisons=[]
    for i,case in enumerate(cases):
        baseline=results['baseline'][i*2+1]
        optimized=results['optimized'][i*2+1]
        base_rows=int(baseline['counters'].get('TABLE_ROWS',0))
        opt_rows=int(optimized['counters'].get('TABLE_ROWS',0))
        if case.get('require_less_source_work'):
            require(opt_rows<base_rows, case['name']+': optimization did not reduce source rows')
        if 'max_warm_source_rows' in case:
            require(opt_rows<=case['max_warm_source_rows'], case['name']+': selective source-work regression')
        comparisons.append(dict(name=case['name'],rows=len(expected[i]),baseline_table_rows=base_rows,optimized_table_rows=opt_rows,
                                baseline_peak_bytes=baseline['peak_bytes'],optimized_peak_bytes=optimized['peak_bytes'],
                                plan=optimized['plan'],planning_candidates=optimized['candidates'],fallback=optimized['fallback']))
        print(f"PASS {case['name']}: {len(expected[i])} rows; warm source rows {base_rows} -> {opt_rows}",flush=True)
    require(hashlib.sha256(path.read_bytes()).hexdigest()==digest, 'Source CSV changed')
    report=dict(status='passed',source_sha256=fingerprint(),file_sha256=digest,source_rows=len(rows),resolved_rows=len(resolved),
                reference_sha256=hashlib.sha256(args.reference_rdf.read_bytes()).hexdigest(),
                workload_sha256=hashlib.sha256(args.workload.read_bytes()).hexdigest(),oracle='RDFLib '+rdflib.__version__,
                executions=len(cases)*4,checks=comparisons,
                limits='Partial supplied reference graph; test-only oracle materialization; work counts and accounted scratch, not throughput or RSS')
    (output/'report.json').write_text(json.dumps(report,indent=2)+'\n')
    print('Report: '+str(output/'report.json'))


if __name__=='__main__':
    main()
