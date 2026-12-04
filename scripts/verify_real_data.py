#!/usr/bin/env python3
"""Offline acceptance checks against independent CSV expectations and real JVM processes."""
from collections import Counter
from contextlib import contextmanager
from datetime import datetime, timezone
from decimal import Decimal
from pathlib import Path
import csv
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from certification_report import fingerprint

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / 'euphorya-cli/src/test/resources/usgs'
OUTPUT = ROOT / 'target/real-data'
NS = 'urn:usgs:'
XSD = 'http://www.w3.org/2001/XMLSchema#'
RDF = 'http://www.w3.org/1999/02/22-rdf-syntax-ns#'
RDFS = 'http://www.w3.org/2000/01/rdf-schema#'
CHECKS = []


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def passed(name, **details):
    CHECKS.append({'name': name, **details})
    print('PASS ' + name + ' ' + json.dumps(details), flush=True)


def same(actual, expected, label):
    actual, expected = Counter(actual), Counter(expected)
    require(actual == expected, label + ': missing=' + repr(list((expected-actual).items())[:3])
            + ', extra=' + repr(list((actual-expected).items())[:3]))


def literal(text):
    return json.dumps(text, ensure_ascii=False)


def subject(row):
    return 'https://earthquake.usgs.gov/earthquakes/eventpage/' + row['id']


def triple(s, p, o):
    return '<' + s + '> <' + p + '> ' + o + ' .\n'


def rdf_fixture(rows):
    # Only this test fixture is rendered as RDF. The CSV connector is tested on the original file.
    lines = []
    for row in rows:
        s = subject(row)
        kind = 'Earthquake' if row['type'] == 'earthquake' else 'QuarryBlast'
        lines.append(triple(s, RDF+'type', '<'+NS+kind+'>'))
        for field in ('id', 'place', 'time', 'mag', 'depth', 'magError'):
            if not row[field]:
                continue
            datatype = 'dateTime' if field == 'time' else 'decimal' if field in ('mag', 'depth', 'magError') else 'string'
            lines.append(triple(s, NS+field, literal(row[field])+'^^<'+XSD+datatype+'>'))
        lines.append(triple(s, NS+'reportedBy', '<'+NS+'network/'+row['net']+'>'))
    for network in sorted({row['net'] for row in rows}):
        lines.append(triple(NS+'network/'+network, NS+'code', literal(network)))
    schema = [triple(NS+'Earthquake', RDFS+'subClassOf', '<'+NS+'SeismicEvent>'),
              triple(NS+'QuarryBlast', RDFS+'subClassOf', '<'+NS+'SeismicEvent>'),
              triple(NS+'SeismicEvent', RDFS+'subClassOf', '<'+NS+'Observation>'),
              triple(NS+'reportedBy', RDFS+'subPropertyOf', '<'+NS+'observedBy>'),
              triple(NS+'reportedBy', RDFS+'domain', '<'+NS+'SeismicEvent>'),
              triple(NS+'reportedBy', RDFS+'range', '<'+NS+'Network>')]
    return ''.join(lines+schema), ''.join(lines), ''.join(schema)


def request(base, method, path, body=None, media=None, expected=200, accept=None):
    headers = {}
    if media:
        headers['Content-Type'] = media
    if accept:
        headers['Accept'] = accept
    data = body.encode('utf-8') if isinstance(body, str) else body
    req = urllib.request.Request(base+path, data=data, headers=headers, method=method)
    try:
        response = urllib.request.urlopen(req, timeout=30)
    except urllib.error.HTTPError as failure:
        response = failure
    with response:
        payload = response.read().decode('utf-8')
        require(response.status == expected, f'{method} {path[:120]}: expected {expected}, got {response.status}: {payload[:300]}')
        return payload, response.headers


def query(base, text, infer=False, xml=False):
    params = urllib.parse.urlencode({'query.resultformat': 'xml' if xml else 'json', 'query.infer': str(infer).lower()})
    payload, _ = request(base, 'POST', '/queryrdf?'+params, text, 'application/sparql-query')
    if not xml:
        return json.loads(payload)['results']['bindings']
    root = ET.fromstring(payload)
    ns = {'s': 'http://www.w3.org/2005/sparql-results#'}
    rows = []
    for result in root.findall('.//s:result', ns):
        row = {}
        for binding in result:
            value = next(iter(binding))
            row[binding.attrib['name']] = {'type': value.tag.rsplit('}', 1)[-1], 'value': value.text or '', **value.attrib}
        rows.append(row)
    return rows


def values(rows, *columns):
    return [tuple(row[c]['value'] if c in row else None for c in columns) for row in rows]


@contextmanager
def server(command, work, name, *settings):
    log_path = work / (name+'.log')
    with log_path.open('w') as log:
        proc = subprocess.Popen(command+['serve', '--port=0', *settings], cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic()+30
            endpoint = None
            while time.monotonic() < deadline:
                content = log_path.read_text()
                match = re.search(r'SPARQL endpoint: (http://[^\s]+)', content)
                if match:
                    endpoint = match.group(1)
                    break
                if proc.poll() is not None:
                    raise AssertionError('Server failed to start: '+content[-3000:])
                time.sleep(0.05)
            require(endpoint is not None, 'Server startup timed out: '+log_path.read_text()[-3000:])
            yield endpoint.removesuffix('/queryrdf')
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=5)
                    raise AssertionError('Server did not shut down cleanly')


def verify_native(command, work, rows, dataset, assertions, schema):
    storage = '--store.path='+str(work/'events.mv.db')
    expected = [(r['id'], r['place'], Decimal(r['mag']), Decimal(r['magError']) if r['magError'] else None) for r in rows]
    select = ('SELECT ?id ?place ?mag ?error WHERE { ?e <urn:usgs:id> ?id . ?e <urn:usgs:place> ?place . '
              '?e <urn:usgs:mag> ?mag OPTIONAL { ?e <urn:usgs:magError> ?error } }')
    def normalized(result):
        return [(r['id']['value'], r['place']['value'], Decimal(r['mag']['value']), Decimal(r['error']['value']) if 'error' in r else None) for r in result]
    ids = [(r['id'],) for r in rows]
    infer_query = 'SELECT ?id WHERE {?e a <urn:usgs:Observation> . ?e <urn:usgs:id> ?id}'
    schema_delete = 'DELETE DATA {'+schema+'}'
    with server(command, work, 'native', storage) as base:
        request(base, 'POST', '/loadrdf', dataset, 'application/n-triples', 204)
        result = query(base, select)
        same(normalized(result), expected, 'native JSON join/OPTIONAL')
        require(all(r['mag'].get('datatype') == XSD+'decimal' for r in result), 'Native decimal types lost')
        same(normalized(query(base, select, xml=True)), expected, 'native XML join/OPTIONAL')
        passed('native_exact_json_and_xml', rows=len(rows), optional_unbound=sum(not r['magError'] for r in rows))
        join = 'SELECT ?id ?network WHERE {?e <urn:usgs:id> ?id . ?e <urn:usgs:reportedBy> ?n . ?n <urn:usgs:code> ?network}'
        same(values(query(base, join), 'id', 'network'), [(r['id'],r['net']) for r in rows], 'native network join')
        passed('native_multi_entity_join', rows=len(rows), networks=len({r['net'] for r in rows}))
        ranked_query = ('SELECT ?id ?network ?doubled WHERE {?e <urn:usgs:id> ?id . ?e <urn:usgs:mag> ?mag . '
                        '?e <urn:usgs:depth> ?depth . ?e <urn:usgs:reportedBy> ?n . ?n <urn:usgs:code> ?network '
                        'FILTER(?mag >= 2 && ?depth < 100) BIND(?mag * 2 AS ?doubled)} ORDER BY DESC(?doubled) ?id LIMIT 20 OFFSET 3')
        ranked = query(base, ranked_query)
        wanted = sorted((r for r in rows if r['mag'] and Decimal(r['mag']) >= 2 and Decimal(r['depth']) < 100),
                        key=lambda r: (-Decimal(r['mag']), r['id']))[3:23]
        require([(r['id']['value'], r['network']['value'], Decimal(r['doubled']['value'])) for r in ranked] ==
                [(r['id'], r['net'], Decimal(r['mag'])*2) for r in wanted], 'Native FILTER/BIND/ranked join sequence differs')
        passed('native_filtered_ranked_join', rows=len(ranked), source_rows=len(rows))
        typed = query(base, 'SELECT ?id ?time ?depth WHERE {?e <urn:usgs:id> ?id . ?e <urn:usgs:time> ?time . ?e <urn:usgs:depth> ?depth}')
        same([(r['id']['value'],r['time']['value'],Decimal(r['depth']['value'])) for r in typed],
             [(r['id'],r['time'],Decimal(r['depth'])) for r in rows], 'native dates and depths')
        require(all(r['time'].get('datatype') == XSD+'dateTime' and r['depth'].get('datatype') == XSD+'decimal' for r in typed), 'Native datatype annotations lost')
        passed('native_exact_timestamps_and_decimal_depths', rows=len(rows))
        same(values(query(base, infer_query), 'id'), [], 'inference disabled')
        same(values(query(base, infer_query, True), 'id'), ids, 'transitive inferred types')
        propagated = 'SELECT ?id WHERE {?e <urn:usgs:observedBy> ?n . ?n a <urn:usgs:Network> . ?e <urn:usgs:id> ?id}'
        same(values(query(base, propagated, True), 'id'), ids, 'property/range inference')
        passed('rdfs_types_properties_and_range', inferred_event_rows=len(rows))
        request(base, 'POST', '/loadrdf', dataset, 'application/n-triples', 204)
        same(normalized(query(base, select)), expected, 'duplicate document load')
        passed('duplicate_load_is_idempotent')
        exported, _ = request(base, 'GET', '/statements?default')
        # Plain literals and explicit xsd:string literals denote the same RDF term.
        string_annotation = '^^<'+XSD+'string>'
        same([line.replace(string_annotation, '') for line in exported.splitlines()],
             [line.replace(string_annotation, '') for line in dataset.splitlines()], 'exact graph export')
        request(base, 'PUT', '/statements?graph=urn:usgs:archive', assertions, 'application/n-triples', 201)
        archive_select = select.replace('WHERE {', 'WHERE { GRAPH <urn:usgs:archive> {', 1)+' }'
        same(normalized(query(base, archive_select)), expected, 'named graph read')
        isolated = 'SELECT ?id WHERE {GRAPH <urn:usgs:archive> {?e a <urn:usgs:Observation> . ?e <urn:usgs:id> ?id}}'
        same(values(query(base, isolated, True), 'id'), [], 'graph-local schema isolation')
        request(base, 'HEAD', '/statements?graph=urn:usgs:archive')
        passed('named_graph_export_and_inference_isolation')
        for media in ('text/turtle','application/rdf+xml','application/trig','application/n-quads','application/n-triples'):
            document, headers = request(base, 'GET', '/statements?default', accept=media)
            require(headers['Content-Type'].startswith(media), 'Wrong negotiated RDF format')
            request(base, 'POST', '/loadrdf?graph=urn:usgs:roundtrip', document, media, 204)
            roundtrip = select.replace('WHERE {', 'WHERE { GRAPH <urn:usgs:roundtrip> {', 1)+' }'
            same(normalized(query(base, roundtrip)), expected, 'real-data '+media+' roundtrip')
            request(base, 'DELETE', '/statements?graph=urn:usgs:roundtrip', expected=204)
        passed('real_data_roundtrips_all_five_rdf_formats', rows_per_format=len(rows))
        changed = rows[0]
        old = triple(subject(changed), NS+'place', literal(changed['place']))
        revised = changed['place']+' (acceptance test revision)'
        new = triple(subject(changed), NS+'place', literal(revised))
        request(base, 'POST', '/update', 'DELETE DATA {'+old+'}; INSERT DATA {'+new+'}', 'application/sparql-update', 204)
        expected[0] = (changed['id'], revised, Decimal(changed['mag']), Decimal(changed['magError']) if changed['magError'] else None)
        same(normalized(query(base, select)), expected, 'atomic update')
        # A later unsupported operation must not leave the earlier delete applied.
        request(base, 'POST', '/update', 'DELETE DATA {'+new+'}; DELETE WHERE {?s ?p ?o}', 'application/sparql-update', 501)
        request(base, 'POST', '/loadrdf', dataset+'BROKEN RDF', 'application/n-triples', 400)
        same(normalized(query(base, select)), expected, 'failed operations preserve prior state')
        passed('atomic_update_and_failed_batch_rollback')
        request(base, 'POST', '/update', schema_delete, 'application/sparql-update', 204)
        same(values(query(base, infer_query, True), 'id'), [], 'inference retraction')
        request(base, 'POST', '/update', 'INSERT DATA {'+schema+'}', 'application/sparql-update', 204)
        same(values(query(base, infer_query, True), 'id'), ids, 'inference restored')
        passed('inference_retraction_and_restore')
    with server(command, work, 'native-restart', storage) as base:
        same(normalized(query(base, select)), expected, 'persistent mutations after JVM restart')
        same(values(query(base, infer_query, True), 'id'), ids, 'inference after restart')
        archive_select = select.replace('WHERE {', 'WHERE { GRAPH <urn:usgs:archive> {', 1)+' }'
        original = [(r['id'],r['place'],Decimal(r['mag']),Decimal(r['magError']) if r['magError'] else None) for r in rows]
        same(normalized(query(base, archive_select)), original, 'independent persisted named graph')
        passed('persistence_across_actual_jvm_restart', default_rows=len(rows), archive_rows=len(rows))
        request(base, 'PUT', '/statements?graph=urn:usgs:archive', '', 'text/turtle', 204)
        same(normalized(query(base, archive_select)), [], 'replace named graph')
        request(base, 'DELETE', '/statements?graph=urn:usgs:archive', expected=204)
        request(base, 'GET', '/statements?graph=urn:usgs:archive', expected=404)
        same(normalized(query(base, select)), expected, 'named graph deletion preserves default graph')
        passed('graph_replace_delete_and_default_isolation')


def verify_csv(command, work, rows):
    path = FIXTURE/'earthquakes-2024-01-01.csv'
    before = hashlib.sha256(path.read_bytes()).hexdigest()
    prefix = 'urn:euphorya:lake:file/rows/column/'
    with server(command, work, 'csv', '--file='+str(path)) as base:
        text = ('SELECT ?id ?place ?mag ?error WHERE {?e <'+prefix+'id> ?id . ?e <'+prefix+'place> ?place . '
                '?e <'+prefix+'mag> ?mag OPTIONAL {?e <'+prefix+'magError> ?error}}')
        result = query(base, text)
        # The CSV contract preserves empty cells as empty text (only literal \N is null).
        # Mixed integer/decimal spellings remain TEXT under conservative discovery.
        actual = values(result, 'id', 'place', 'mag', 'error')
        expected = [(r['id'],r['place'],r['mag'],r['magError']) for r in rows]
        same(actual,expected,'direct CSV HTTP query')
        require(all(r['mag'].get('datatype', XSD+'string') == XSD+'decimal' for r in result), 'Mixed numeric CSV values must be exact decimals')
        require(sum(r['error']['value'] == '' for r in result) == 84, 'CSV empty cells were not preserved')
        passed('csv_http_exact_join_and_optional', rows=len(rows))
        ranked_text = ('SELECT ?id ?place WHERE {?e <'+prefix+'id> ?id . ?e <'+prefix+'place> ?place '
                       'FILTER(STRLEN(?place) > 0)} ORDER BY ?id LIMIT 7 OFFSET 2')
        ranked = values(query(base,ranked_text), 'id', 'place')
        wanted = [(r['id'],r['place']) for r in sorted(rows,key=lambda r:r['id']) if r['place']][2:9]
        require(ranked == wanted, 'CSV FILTER/ORDER BY/LIMIT sequence differs')
        passed('csv_filtered_ranked_join', rows=len(ranked), source_rows=len(rows))
        for row in (rows[0],rows[len(rows)//2],rows[-1]):
            point = 'SELECT ?place WHERE {?e <'+prefix+'id> '+literal(row['id'])+' . ?e <'+prefix+'place> ?place}'
            for attempt in range(2):
                same(values(query(base,point),'place'),[(row['place'],)],'CSV selective lookup')
        passed('csv_repeated_selective_lookups', requests=6)
        request(base,'POST','/update','INSERT DATA {<urn:s> <urn:p> <urn:o>}','application/sparql-update',501)
        require(hashlib.sha256(path.read_bytes()).hexdigest()==before,'CSV source modified')
        passed('external_csv_remains_read_only')
    # Exercise the shipped Cypher CLI too; compare IDs as a bag rather than relying on record/map order.
    result = subprocess.run(command+['query-file',str(path),'cypher','MATCH (n:rows) RETURN n.id AS id'],
                            cwd=ROOT,text=True,capture_output=True,timeout=30,check=True)
    lines = [line for line in result.stdout.splitlines() if line.startswith('QueryRow[')]
    actual = []
    for line in lines:
        match = re.fullmatch(r'QueryRow\[values=\{id=Text\[value=([^\]]+)\]\}\]',line)
        require(match is not None,'Unexpected Cypher row: '+line)
        actual.append((match.group(1),))
    same(actual,[(r['id'],) for r in rows],'Cypher direct CSV query')
    passed('cypher_cli_exact_csv_ids',rows=len(actual))


def main():
    OUTPUT.mkdir(parents=True, exist_ok=True)
    report = OUTPUT/'report.json'
    report.unlink(missing_ok=True)
    provenance = json.loads((FIXTURE/'provenance.json').read_text())
    data = (FIXTURE/'earthquakes-2024-01-01.csv').read_bytes()
    require(hashlib.sha256(data).hexdigest()==provenance['sha256'],'Real-data fixture checksum changed')
    rows = list(csv.DictReader(io.StringIO(data.decode('utf-8'))))
    require(len(rows)==provenance['rows'] and len({r['id'] for r in rows})==len(rows),'Fixture count/IDs changed')
    classpath_file = ROOT/'euphorya-cli/target/classpath.txt'
    require(classpath_file.exists(),'Run bash scripts/verify-real-data.sh first to build the runtime classpath')
    command = ['java','-cp',str(ROOT/'euphorya-cli/target/classes')+os.pathsep+classpath_file.read_text().strip(),'io.euphorya.cli.Main']
    dataset, assertions, schema = rdf_fixture(rows)
    (OUTPUT/'events.nt').write_text(dataset)
    source_hash = fingerprint()
    started = time.monotonic()
    with tempfile.TemporaryDirectory(prefix='euphorya-real-data-') as directory:
        work = Path(directory)
        try:
            verify_native(command,work,rows,dataset,assertions,schema)
            verify_csv(command,work,rows)
        finally:
            for log in work.glob('*.log'):
                (OUTPUT/log.name).write_bytes(log.read_bytes())
    require(fingerprint() == source_hash, 'Sources changed during real-data verification')
    evidence = {'source_sha256': source_hash, 'status':'passed','created_utc':datetime.now(timezone.utc).isoformat(),
                'fixture':provenance,'asserted_quads':len(dataset.splitlines()),'checks':CHECKS,
                'elapsed_seconds':round(time.monotonic()-started,3),
                'limits':['Correctness acceptance on 471 real catalog events; not a throughput or hyperscale benchmark.',
                          'RDF is a test-only rendering of the pinned CSV with an explicit test ontology; CSV reads use the original source directly.']}
    report.write_text(json.dumps(evidence,indent=2)+'\n')
    print(json.dumps({'status':'passed','checks':len(CHECKS),'events':len(rows),'asserted_quads':evidence['asserted_quads'],'report':str(report)}))


if __name__ == '__main__':
    main()
