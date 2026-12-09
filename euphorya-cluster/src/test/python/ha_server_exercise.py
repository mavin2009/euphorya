#!/usr/bin/env python3
"""Explicit opt-in qualification of three disposable servers. Stdlib only.

Control executable contract: <executable> <stop|kill|start|isolate|heal|backup|restore> <0|1|2>.
The caller supplies provisioning, encrypted HTTP tunnels, fault control and cleanup.
This runner creates test-only RDF and records exact independent expected answers.
"""
import argparse
import concurrent.futures
import hashlib
import json
import pathlib
import statistics
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request


def main():
    p = argparse.ArgumentParser(__doc__)
    p.add_argument('--urls', nargs=3, required=True)
    p.add_argument('--token-file', required=True)
    p.add_argument('--control', required=True)
    p.add_argument('--output', required=True)
    args = p.parse_args()
    output = pathlib.Path(args.output)
    output.mkdir(parents=True, exist_ok=True)
    token = pathlib.Path(args.token_file).read_text().strip()
    report = {'status': 'running', 'events': [], 'started_epoch': time.time(), 'checks': 0}

    def save():
        (output / 'report.json').write_text(json.dumps(report, indent=2) + '\n')

    def check(condition, message):
        if not condition:
            raise AssertionError(message)
        report['checks'] += 1

    def event(name, **values):
        report['events'].append({'name': name, 'epoch': time.time(), **values})
        print(name, json.dumps(values), flush=True)
        save()

    def http(node, path, method='GET', data=None, key=None, media='application/n-triples', auth=True):
        headers = {'Content-Type': media}
        if auth:
            headers['Authorization'] = 'Bearer ' + pathlib.Path(args.token_file).read_text().strip()
        if key:
            headers['Idempotency-Key'] = key
        request = urllib.request.Request(args.urls[node] + path, data=data.encode() if data is not None else None,
                                         headers=headers, method=method)
        start = time.monotonic()
        try:
            with urllib.request.urlopen(request, timeout=25) as response:
                return response.status, response.read().decode(), dict(response.headers), time.monotonic() - start
        except urllib.error.HTTPError as error:
            return error.code, error.read().decode(), dict(error.headers), time.monotonic() - start

    def control(action, node):
        subprocess.run([args.control, action, str(node)], check=True, timeout=90)
        event(action, node=node)

    def ready(node):
        end = time.monotonic() + 60
        last = ''
        while time.monotonic() < end:
            try:
                status, body, _, _ = http(node, '/_cluster/ready')
                if status == 200:
                    return
                last = body
            except Exception as error:
                last = str(error)
            time.sleep(.2)
        raise AssertionError(f'node {node} not ready: {last}')

    def write(node, body, key, path='/web.rya/loadrdf', media='application/n-triples'):
        end = time.monotonic() + 60
        target = node
        while True:
            try:
                response = http(target, path, 'POST', body, key, media)
            except (OSError, urllib.error.URLError) as failure:
                if time.monotonic() > end:raise
                target = (target + 1) % 3;time.sleep(.15);continue
            if response[0] != 503 or time.monotonic() > end:
                return response
            target = (target + 1) % 3
            time.sleep(.15)

    def query(node, text):
        response = http(node, '/web.rya/queryrdf?query.resultformat=json&query=' + urllib.parse.quote(text))
        check(response[0] == 200, f'query HTTP {response[0]}: {response[1]}')
        result = json.loads(response[1])
        return result, response[3]

    def rows(result, names):
        return [tuple(row.get(name, {}).get('value') for name in names) for row in result['results']['bindings']]

    def measure(text, expected, names):
        samples = []
        for i in range(33):
            result, seconds = query(i % 3, text)
            check(rows(result, names) == expected, 'benchmark answer differs from independent oracle')
            if i >= 3:
                samples.append(seconds * 1000)
        ordered = sorted(samples)
        return {'samples': len(samples), 'p50_ms': statistics.median(samples),
                'p95_ms': ordered[int(.95 * (len(ordered) - 1))], 'max_ms': max(samples),
                'answer_sha256': hashlib.sha256(json.dumps(expected).encode()).hexdigest()}

    try:
        for n in range(3):
            ready(n)
        check(http(0, '/_cluster/status', auth=False)[0] == 401, 'control requires authentication')
        check(http(0, '/web.rya/queryrdf?query=ASK%7B%7D', auth=False)[0] == 401, 'query requires authentication')
        report['initial_status'] = [json.loads(http(n, '/_cluster/status')[1]) for n in range(3)]
        event('all_nodes_ready')

        cities = ''.join(f'<urn:city:{i}> <urn:state> <urn:state:{i % 4}> .\n' for i in range(20))
        check(write(0, cities, 'cities')[0] == 204, 'ingest city reference graph')
        count = 2000
        ingest_start = time.monotonic()
        ingest_samples = []
        for start in range(0, count, 100):
            body = ''.join(f'<urn:person:{i}> <urn:city> <urn:city:{i % 20}> .\n'
                           f'<urn:person:{i}> <urn:score> "{i % 100}"^^<http://www.w3.org/2001/XMLSchema#integer> .\n'
                           f'<urn:person:{i}> <urn:knows> <urn:person:{(i + 1) % count}> .\n'
                           for i in range(start, start + 100))
            response = write((start // 100) % 3, body, 'people-' + str(start))
            check(response[0] == 204, f'ingest failed: {response[:2]}')
            ingest_samples.append(response[3])
        seconds = time.monotonic() - ingest_start
        report['ingest'] = {'triples': count * 3 + 20, 'people_seconds': seconds,
                            'people_triples_per_second': count * 3 / seconds, 'batches': len(ingest_samples)}
        event('ingest_complete', **report['ingest'])

        simple = 'SELECT ?city WHERE { <urn:person:123> <urn:city> ?city }'
        complex_query = '''SELECT ?p ?state ?friendstate ?score ?missing WHERE {
          ?p <urn:city> ?city . ?city <urn:state> ?state .
          ?p <urn:knows> ?friend . ?friend <urn:city> ?friendcity .
          ?friendcity <urn:state> ?friendstate . ?p <urn:score> ?score .
          VALUES ?state { <urn:state:0> <urn:state:1> }
          OPTIONAL { ?p <urn:absent> ?missing } FILTER(?score >= 80)
        } ORDER BY DESC(?score) ?p LIMIT 50'''
        expected = [(f'urn:person:{i}', f'urn:state:{i % 4}', f'urn:state:{((i+1) % count) % 4}', str(i % 100), None)
                    for i in range(count) if i % 4 in (0, 1) and i % 100 >= 80]
        expected.sort(key=lambda row: (-int(row[3]), row[0]))
        expected = expected[:50]
        scan = 'SELECT ?p ?score WHERE { ?p <urn:score> ?score FILTER(?score > 95) } ORDER BY DESC(?score) ?p LIMIT 100'
        scan_expected = [(f'urn:person:{i}', str(i % 100)) for i in range(count) if i % 100 > 95]
        scan_expected.sort(key=lambda row: (-int(row[1]), row[0]))
        report['queries'] = {'simple': measure(simple, [('urn:city:3',)], ['city']),
                             'complex': measure(complex_query, expected, ['p', 'state', 'friendstate', 'score', 'missing']),
                             'scan_filter_topk': measure(scan, scan_expected[:100], ['p', 'score'])}
        event('query_oracles_passed', **report['queries'])

        blank = '[] <urn:ha:unique> "one" .'
        first = write(0, blank, 'blank-retry', media='text/turtle')
        check(first[0] == 204, 'blank mutation')
        check(write(1, blank, 'blank-retry', media='text/turtle')[0] == 204, 'duplicate blank retry')
        check(write(2, '<urn:wrong> <urn:p> <urn:o> .', 'blank-retry')[0] == 409, 'mismatched payload rejected')
        result, _ = query(2, 'SELECT ?s WHERE { ?s <urn:ha:unique> "one" }')
        check(len(result['results']['bindings']) == 1, 'blank request executed once')
        check(http(0, '/web.rya/loadrdf', 'POST', 'malformed', 'malformed')[0] == 400, 'malformed input rejected')
        update = 'CREATE GRAPH <urn:exists>'
        check(write(1, update, 'create', '/web.rya/update', 'application/sparql-update')[0] == 204, 'create graph')
        bad_update = 'INSERT DATA { <urn:rolledback> <urn:p> <urn:o> }; CREATE GRAPH <urn:exists>'
        check(write(2, bad_update, 'rollback', '/web.rya/update', 'application/sparql-update')[0] == 409, 'atomic rejected update')
        result, _ = query(0, 'ASK { <urn:rolledback> <urn:p> <urn:o> }')
        check(result['boolean'] is False, 'rejected transaction leaves no partial data')
        event('idempotency_and_atomic_rejection_passed')

        # Replace one named graph while readers probe a two-property consistency invariant.
        pair_graph = '/web.rya/statements?graph=' + urllib.parse.quote('urn:ha:pair')
        def pair_writer():
            for i in range(50):
                body = f'<urn:pair> <urn:left> "{i}" .\n<urn:pair> <urn:right> "{i}" .'
                response = http(i % 3, pair_graph, 'PUT', body, 'pair-' + str(i))
                check(response[0] in (201, 204), 'atomic graph replacement')
        def pair_reader(n):
            observed = 0
            for _ in range(60):
                result, _ = query(n, 'SELECT ?l ?r WHERE { GRAPH <urn:ha:pair> { <urn:pair> <urn:left> ?l . <urn:pair> <urn:right> ?r } }')
                for left, right in rows(result, ['l', 'r']):
                    check(left == right, 'fractured graph replacement');observed += 1
            return observed
        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            writer = pool.submit(pair_writer)
            readers = [pool.submit(pair_reader, n) for n in range(3)]
            writer.result()
            report['atomic_read_observations'] = sum(r.result() for r in readers)
        check(report['atomic_read_observations'] > 0, 'atomic reads actually observed data')
        event('concurrent_atomic_reads_passed', observations=report['atomic_read_observations'])

        for n in range(3):
            check(http(n, '/_cluster/checkpoint', 'POST', '')[0] == 200, 'checkpoint completed')
        leader = next(n for n in range(3) if json.loads(http(n, '/_cluster/status')[1])['role'] == 'LEADER')
        survivor = (leader + 1) % 3
        traffic_started = threading.Event()
        def acknowledged_traffic():
            for i in range(64):
                traffic_started.set()
                response = write(leader, f'[] <urn:ha:ack> "{i}" .', 'ack-' + str(i), media='text/turtle')
                check(response[0] == 204, 'acknowledged traffic during crash')
        traffic_pool = concurrent.futures.ThreadPoolExecutor(1)
        traffic = traffic_pool.submit(acknowledged_traffic)
        traffic_started.wait(5)
        time.sleep(.05)
        start = time.monotonic()
        control('kill', leader)
        ready(survivor)
        check(write(survivor, '<urn:after-kill> <urn:p> <urn:o> .', 'after-kill')[0] == 204, 'majority continues after leader kill')
        report['leader_kill_recovery_seconds'] = time.monotonic() - start
        control('start', leader);ready(leader)
        traffic.result(timeout=90);traffic_pool.shutdown()
        for n in range(3):
            result, _ = query(n, 'SELECT ?s ?i WHERE { ?s <urn:ha:ack> ?i }')
            observed = rows(result, ['s', 'i'])
            check(len(observed) == 64 and {row[1] for row in observed} == {str(i) for i in range(64)}, 'all acknowledged crash traffic survives exactly once')
        check(query(leader, 'ASK { <urn:after-kill> <urn:p> <urn:o> }')[0]['boolean'], 'restarted leader catches up')
        event('leader_kill_recovered', seconds=report['leader_kill_recovery_seconds'])

        leader = next(n for n in range(3) if json.loads(http(n, '/_cluster/status')[1])['role'] == 'LEADER')
        majority = (leader + 1) % 3
        control('isolate', leader)
        try:
            ready(majority)
            check(write(majority, '<urn:majority> <urn:p> <urn:o> .', 'majority')[0] == 204, 'majority writes during partition')
            check(http(leader, '/_cluster/ready')[0] == 503, 'minority cannot serve a strong read')
            response = http(leader, '/web.rya/loadrdf', 'POST', '<urn:minority> <urn:p> <urn:o> .', 'minority')
            check(response[0] == 503 and 'UNKNOWN' in response[1], 'minority cannot acknowledge writes')
            check(http(leader, '/_cluster/metrics')[0] == 200, 'telemetry remains available on isolated member')
        finally:
            control('heal', leader)
        for n in range(3):ready(n)
        check(write(majority, '<urn:minority> <urn:p> <urn:o> .', 'minority')[0] == 204, 'same-ID resolution after partition')
        event('network_partition_recovered')

        for n in (1, 2):control('stop', n)
        try:
            check(http(0, '/_cluster/ready')[0] == 503, 'quorum loss rejects readiness')
            response = http(0, '/web.rya/loadrdf', 'POST', '<urn:quorum> <urn:p> <urn:o> .', 'quorum')
            check(response[0] == 503 and 'UNKNOWN' in response[1], 'quorum loss cannot acknowledge mutation')
        finally:
            for n in (1, 2):control('start', n)
        for n in range(3):ready(n)
        check(write(0, '<urn:quorum> <urn:p> <urn:o> .', 'quorum')[0] == 204, 'writes resume after quorum restoration')
        event('quorum_loss_recovered')

        # Stop all peers before backup: this qualifies a cold backup, not an online one.
        for n in range(3):control('stop', n)
        for n in range(3):control('backup', n)
        for n in range(3):control('start', n)
        for n in range(3):ready(n)
        for n in range(3):
            result, _ = query(n, complex_query)
            check(rows(result, ['p', 'state', 'friendstate', 'score', 'missing']) == expected, 'whole-cluster restart oracle')
        check(write(0, '<urn:post-backup> <urn:p> <urn:o> .', 'post-backup')[0] == 204, 'write after backup')
        for n in range(3):control('stop', n)
        for n in range(3):control('restore', n)
        for n in range(3):control('start', n)
        for n in range(3):ready(n)
        stale = urllib.request.Request(args.urls[0] + '/_cluster/status', headers={'Authorization': 'Bearer ' + token})
        try:
            urllib.request.urlopen(stale, timeout=10)
            check(False, 'cold restore must fence the previous client credential')
        except urllib.error.HTTPError as denied:
            check(denied.code == 401, 'old credential rejected after disaster restore')
        check(query(0, 'ASK { <urn:post-backup> <urn:p> <urn:o> }')[0]['boolean'] is False, 'cold restore excludes later commit')
        for n in range(3):
            result, _ = query(n, complex_query)
            check(rows(result, ['p', 'state', 'friendstate', 'score', 'missing']) == expected, 'cold restore oracle')
            check(json.loads(http(n, '/_cluster/transactions/blank-retry')[1])['state'] == 'COMMITTED', 'receipt survives cold restore')
            metrics = http(n, '/_cluster/metrics')[1]
            (output / f'n{n}-metrics.prom').write_text(metrics)
            check('euphorya_cluster_apply_failures_total 0' in metrics, 'no apply failures')
            report.setdefault('final_status', []).append(json.loads(http(n, '/_cluster/status')[1]))
        event('cold_backup_restore_passed')
        report['status'] = 'passed'
    except BaseException as failure:
        report['status'] = 'failed';report['failure'] = repr(failure)
        raise
    finally:
        report['finished_epoch'] = time.time();save()


if __name__ == '__main__':
    main()
