#!/usr/bin/env python3
"""Opt-in local CSV exercise. Independent Python bags; no dataset names/values in runtime code."""
import argparse
import base64
from collections import Counter
import csv
import hashlib
import json
import os
from pathlib import Path
import subprocess
import urllib.parse
from verify_real_data import server, query, request, same, require
from certification_report import fingerprint

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('file', type=Path)
    parser.add_argument('--key-column', action='append', required=True)
    parser.add_argument('--group-column', required=True)
    parser.add_argument('--value-column', required=True)
    parser.add_argument('--filter-column', required=True)
    parser.add_argument('--numeric-column', help='Exact-decimal arithmetic check against Python Decimal')
    parser.add_argument('--expect-matches', type=int)
    parser.add_argument('--enrichment-projection', default='state')
    parser.add_argument('--expected-state-column')
    parser.add_argument('--enrichment-file', type=Path)
    parser.add_argument('--reference-rdf', type=Path, help='Optional independent reference fixture in Turtle')
    parser.add_argument('--enrichment-column', help='Source role column; required with the reference fixture')
    args = parser.parse_args()
    enrichment_args=[args.enrichment_file,args.reference_rdf,args.enrichment_column]
    require(all(enrichment_args) or not any(enrichment_args), 'Supply all three enrichment options together')
    path = args.file.resolve()
    before = hashlib.sha256(path.read_bytes()).hexdigest()
    with path.open(encoding='utf-8', newline='') as stream:
        reader = csv.DictReader(stream)
        headers = reader.fieldnames
        rows = list(reader)
    require(rows and headers and len(set(headers)) == len(headers), 'Nonempty input with distinct headers required')
    require(all(None not in r and None not in r.values() for r in rows), 'CSV row width differs from header')
    keys = args.key_column
    for field in keys + [args.group_column, args.value_column, args.filter_column]:
        require(field in headers, 'Unknown exercise column: ' + field)
    if args.enrichment_column: require(args.enrichment_column in headers, 'Unknown enrichment column')
    require(len({tuple(r[k] for k in keys) for r in rows}) == len(rows), 'Exercise keys are not unique in this file')
    require(all(r[k] not in ('', '\\N') for r in rows for k in keys), 'Exercise keys must be present')
    output = ROOT / 'target/csv-exercise'
    output.mkdir(parents=True, exist_ok=True)
    (output/'report.json').unlink(missing_ok=True)
    cases_path = output / 'queries.tsv'
    cases_path.write_text('')
    cp = os.pathsep.join([str(ROOT/'euphorya-cli/target/test-classes'), str(ROOT/'euphorya-cli/target/classes'),
                         (ROOT/'euphorya-cli/target/classpath.txt').read_text().strip()])
    java = str(Path(os.environ['JAVA_HOME'])/'bin/java') if os.environ.get('JAVA_HOME') else 'java'
    command = [java, '-Xmx256m', '-cp', cp]
    adapter = command + ['io.euphorya.cli.ExternalTableExercise', str(path), ','.join(keys), str(cases_path)]
    discovery = subprocess.run(adapter, capture_output=True, text=True, check=True, timeout=90)
    schema = json.loads(discovery.stdout.splitlines()[0])['schema']
    pred = lambda c: '<urn:exercise:input/rows/column/' + urllib.parse.quote(c, safe='') + '>'
    literal = lambda v: json.dumps(v, ensure_ascii=False)
    def term(column, value):
        if schema[column] == 'TEXT':
            return literal(value)
        datatype = {'INTEGER':'long','FLOATING':'double','BOOLEAN':'boolean','DECIMAL':'decimal'}[schema[column]]
        return literal(value) + '^^<http://www.w3.org/2001/XMLSchema#' + datatype + '>'
    def cell(value):
        return None if value == '\\N' else value
    cases = []
    def add(name, language, text, expected, ordered=False):
        cases.append(dict(name=name, language=language, query=text, expected=expected, ordered=ordered))
    # Every original cell, including quoted text, blanks and numeric-looking identifiers, in one wide projection.
    aliases = {c:'c'+str(i) for i,c in enumerate(headers)}
    projection = ', '.join('n.`'+c.replace('`','``')+'` AS '+aliases[c] for c in headers)
    add('cypher_all_columns', 'cypher', 'MATCH (n:rows) RETURN '+projection,
        [{aliases[c]:cell(r[c]) for c in headers} for r in rows])
    columns = list(dict.fromkeys(keys + [args.value_column, args.filter_column]))
    patterns = ' '.join('?r '+pred(c)+' ?v'+str(i)+' .' for i,c in enumerate(columns))
    variables = ' '.join('?v'+str(i) for i in range(len(columns)))
    expected = [{'v'+str(i):r[c] for i,c in enumerate(columns)} for r in rows if all(r[c]!='\\N' for c in columns)]
    add('sparql_projection', 'sparql', 'SELECT '+variables+' WHERE {'+patterns+'}', expected)
    selected = rows[0]
    key_patterns = ' '.join('?r '+pred(k)+' '+term(k,selected[k])+' .' for k in keys)
    lookup = 'SELECT ?value WHERE {'+key_patterns+' ?r '+pred(args.value_column)+' ?value}'
    expected_lookup = [{'value':selected[args.value_column]}] if selected[args.value_column]!='\\N' else []
    add('selective_cold', 'sparql', lookup, expected_lookup)
    add('selective_warm', 'sparql', lookup, expected_lookup)
    chosen = Counter(r[args.filter_column] for r in rows if r[args.filter_column]!='\\N').most_common(1)[0][0]
    filtered = [r for r in rows if r[args.filter_column]==chosen and all(r[c]!='\\N' for c in columns)]
    add('sparql_filtered_projection', 'sparql', 'SELECT '+variables+' WHERE {'+patterns+' FILTER(?v'+str(columns.index(args.filter_column))+'='+term(args.filter_column,chosen)+')}',
        [{'v'+str(i):r[c] for i,c in enumerate(columns)} for r in filtered])
    # A bounded self-join proves transaction multiplicity, including repeated non-key group values.
    groups = Counter(r[args.group_column] for r in rows if r[args.group_column]!='\\N')
    group = next((v for v,n in groups.items() if 1<n<=20), min(groups, key=groups.get))
    group_rows = [r for r in rows if r[args.group_column]==group]
    require(len(group_rows)<=100, 'Choose a more selective group column for the self-join')
    left = ' '.join('?a '+pred(k)+' ?a'+str(i)+' .' for i,k in enumerate(keys))
    right = ' '.join('?b '+pred(k)+' ?b'+str(i)+' .' for i,k in enumerate(keys))
    variables = ' '.join('?'+side+str(i) for side in ('a','b') for i in range(len(keys)))
    join = 'SELECT '+variables+' WHERE {?a '+pred(args.group_column)+' ?g . ?b '+pred(args.group_column)+' ?g . '+left+right+' FILTER(?g='+term(args.group_column,group)+')}'
    add('sparql_self_join', 'sparql', join,
        [{**{'a'+str(i):a[k] for i,k in enumerate(keys)}, **{'b'+str(i):b[k] for i,k in enumerate(keys)}} for a in group_rows for b in group_rows])
    # Sort strings explicitly, independent of the discovered numeric type.
    sort_columns = list(dict.fromkeys([args.value_column]+keys))
    sort_patterns = ' '.join('?r '+pred(c)+' ?s'+str(i)+' .' for i,c in enumerate(sort_columns))
    sort_variables = ' '.join('?s'+str(i) for i in range(len(sort_columns)))
    sort_order = ' '.join('STR(?s'+str(i)+')' for i in range(len(sort_columns)))
    sorted_rows = sorted((r for r in rows if all(r[c]!='\\N' for c in sort_columns)), key=lambda r:tuple(r[c] for c in sort_columns))[:20]
    add('sparql_ordered_limit', 'sparql', 'SELECT '+sort_variables+' WHERE {'+sort_patterns+'} ORDER BY '+sort_order+' LIMIT 20',
        [{'s'+str(i):r[c] for i,c in enumerate(sort_columns)} for r in sorted_rows], True)
    add('sparql_limit_zero', 'sparql', 'SELECT ?s WHERE {?s ?p ?o} LIMIT 0', [])
    # Run before projection joins, which may themselves build the key index.
    if args.numeric_column:
        from decimal import Decimal, getcontext
        getcontext().prec=8192
        column=args.numeric_column
        require(schema.get(column)=='DECIMAL', 'Numeric exercise requires a discovered DECIMAL column')
        numeric_query='SELECT ?key ?adjusted WHERE {?r '+pred(keys[0])+' ?key . ?r '+pred(column)+' ?amount FILTER(?amount > 10000) BIND(?amount + 0.01 AS ?adjusted)} ORDER BY ?key'
        numeric_expected=[{'key':r[keys[0]],'adjusted':str(Decimal(r[column])+Decimal('0.01'))} for r in rows if r[column]!='\\N' and Decimal(r[column])>10000]
        # Decimal lexical forms may differ by scale; comparison below normalizes only the computed result.
        add('exact_decimal_arithmetic','sparql',numeric_query,numeric_expected)
    cases.sort(key=lambda c: {'selective_cold':0,'selective_warm':1}.get(c['name'],2))
    cases_path.write_text(''.join(c['language']+'\t'+base64.b64encode(c['query'].encode()).decode()+'\n' for c in cases))
    with (output/'results.jsonl').open('w') as stdout, (output/'runner.log').open('w') as stderr:
        subprocess.run(adapter, stdout=stdout, stderr=stderr, check=True, timeout=240)
    actual = {i:[] for i in range(len(cases))}
    metrics = {}
    for line in (output/'results.jsonl').read_text().splitlines():
        event = json.loads(line)
        if event['event']=='row': actual[event['case']].append(event['values'])
        elif event['event']=='query': metrics[event['case']]=event
        elif event['event']=='discovery': discovery=json.loads(line)
    checks=[]
    for i,case in enumerate(cases):
        encode = lambda rs:[json.dumps(r,sort_keys=True,ensure_ascii=False) for r in rs]
        if case['name']=='exact_decimal_arithmetic':
            from decimal import Decimal
            for bag in (actual[i],case['expected']):
                for row in bag: row['adjusted']=str(Decimal(row['adjusted']).normalize())
        same(encode(actual[i]),encode(case['expected']),case['name'])
        if case['ordered']: require(actual[i]==case['expected'],case['name']+' order differs')
        counters = {k:int(v) for k,v in metrics[i]['counters'].items()}
        checks.append(dict(name=case['name'],rows=len(actual[i]),milliseconds=metrics[i]['milliseconds'],peak_bytes=metrics[i]['peak_bytes'],counters=counters))
        print('PASS',case['name'], 'rows='+str(len(actual[i])), flush=True)
    require(checks[1]['counters'].get('SOURCE_INDEX_LOOKUPS',0)>0, 'Warm lookup should use its demand-built index')
    require(checks[1]['counters'].get('TABLE_ROWS',0)<checks[0]['counters'].get('TABLE_ROWS',0), 'Warm lookup must examine fewer source rows')
    require(next(c for c in checks if c['name']=='sparql_limit_zero')['counters'].get('TABLE_ROWS',0)==0, 'LIMIT 0 must not scan table rows')
    # Public deployment adapter, separately from the embedded session.
    projection_case=next(c for c in cases if c['name']=='sparql_projection')
    with server(command+['io.euphorya.cli.Main'], output, 'http', '--file='+str(path), '--source.key-columns='+','.join(keys), '--source.namespace=urn:exercise:', '--source.id=input') as endpoint:
        result=query(endpoint,projection_case['query'])
        same([json.dumps({k:v['value'] for k,v in r.items()},sort_keys=True) for r in result],
             [json.dumps(r,sort_keys=True) for r in projection_case['expected']], 'http_projection')
        checks.append(dict(name='http_projection',rows=len(result)))
        print('PASS http_projection rows='+str(len(result)),flush=True)
    enrichment=None
    if args.reference_rdf:
        with server(command+['io.euphorya.cli.Main'], output, 'enrichment-http', '--file='+str(path),
                    '--source.key-columns='+','.join(keys), '--source.namespace=urn:exercise:', '--source.id=input',
                    '--source.enrichment-file='+str(args.enrichment_file.resolve())) as endpoint:
            reference=args.reference_rdf.read_bytes()
            request(endpoint,'POST','/loadrdf',reference,'text/turtle',expected=204)
            role=args.enrichment_column
            result=query(endpoint,'SELECT ?value ?status ?entity ?state WHERE {?r '+pred(role)+' ?value . ?r '+pred(role+'_status')+' ?status . OPTIONAL {?r '+pred(role+'_entity')+' ?entity} OPTIONAL {?r '+pred(args.enrichment_projection)+' ?state}}')
            same([r['value']['value'] for r in result],[r[role] for r in rows if r[role]!='\\N'],'enrichment_preserves_source_rows')
            statuses=Counter(r['status']['value'] for r in result)
            if args.expect_matches is not None:require(statuses.get('MATCHED',0)==args.expect_matches,'Unexpected enrichment match count')
            if args.expected_state_column:
                import unicodedata
                normalize=lambda v:unicodedata.normalize('NFKC',v).strip().upper().lower()
                allowed={}
                for row in rows:allowed.setdefault(row[role],set()).add(normalize(row[args.expected_state_column]))
                for row in result:
                    if row['status']['value']=='MATCHED':require('state' in row and normalize(row['state']['value']) in allowed[row['value']['value']],'Derived state disagrees with independent source field')
            require(all('entity' not in r for r in result if r['status']['value'] in ('UNMATCHED','AMBIGUOUS','NULL')), 'Unresolved values must not invent entity links')
            enrichment=dict(reference_sha256=hashlib.sha256(reference).hexdigest(),
                            configuration_sha256=hashlib.sha256(args.enrichment_file.read_bytes()).hexdigest(),
                            statuses=dict(statuses),results=[{'value':r['value']['value'],'status':r['status']['value'],
                            'entity':r.get('entity',{}).get('value'),'state':r.get('state',{}).get('value')} for r in result],
                            scope='Diagnostic against the supplied reference extract; not a completeness or geographic accuracy claim.')
            checks.append(dict(name='enrichment_row_integrity',rows=len(result),statuses=dict(statuses)))
            print('PASS enrichment_row_integrity',dict(statuses),flush=True)
    require(hashlib.sha256(path.read_bytes()).hexdigest()==before,'Source file changed during exercise')
    report=dict(status='passed',file=str(path),sha256=before,rows=len(rows),columns=len(headers),source_sha256=fingerprint(),
                parameters={k:str(v) if isinstance(v,Path) else v for k,v in vars(args).items()},discovery=discovery,checks=checks,enrichment=enrichment,
                limits=['Local exercise, not a production throughput benchmark.','Enrichment diagnostics only cover the supplied reference extract, if any.','Input remains external and is not copied into repository fixtures.'])
    (output/'report.json').write_text(json.dumps(report,indent=2)+'\n')
    print(json.dumps(dict(status='passed',checks=len(checks),report=str(output/'report.json'))))


if __name__=='__main__':
    main()
