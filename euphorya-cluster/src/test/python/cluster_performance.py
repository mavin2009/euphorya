#!/usr/bin/env python3
"""Server-local HTTP measurements for the generated HA qualification fixture.

Run on a test node after ha_server_exercise.py. No provisioning or fault injection.
Reports observed latency/throughput with exact independent answer checks.
"""
import argparse
import concurrent.futures
import hashlib
import json
import pathlib
import statistics
import time
import urllib.parse
import urllib.request
import uuid


def main():
    parser=argparse.ArgumentParser(__doc__)
    parser.add_argument('--url',default='http://127.0.0.1:18080')
    parser.add_argument('--token-file',required=True)
    parser.add_argument('--output',required=True)
    parser.add_argument('--samples',type=int,default=60)
    args=parser.parse_args();token=pathlib.Path(args.token_file).read_text().strip()
    if args.samples<20:raise ValueError('at least 20 measured samples required')
    def request(path,body=None,key=None):
        headers={'Authorization':'Bearer '+token,'Content-Type':'application/n-triples'}
        if key:headers['Idempotency-Key']=key
        req=urllib.request.Request(args.url+path,headers=headers,data=None if body is None else body.encode(),method='GET' if body is None else 'POST')
        with urllib.request.urlopen(req,timeout=30) as response:return response.read().decode()
    def query(text):return json.loads(request('/web.rya/queryrdf?query.resultformat=json&query='+urllib.parse.quote(text)))
    def rows(result,names):return [tuple(row.get(k,{}).get('value') for k in names) for row in result['results']['bindings']]
    def statistics_for(samples):
        ordered=sorted(samples)
        return {'samples':len(samples),'p50_ms':statistics.median(samples),'p95_ms':ordered[int(.95*(len(ordered)-1))],'p99_ms':ordered[int(.99*(len(ordered)-1))],'max_ms':max(samples)}
    complex_query='''SELECT ?p ?state ?friendstate ?score ?missing WHERE {
      ?p <urn:city> ?city . ?city <urn:state> ?state .
      ?p <urn:knows> ?friend . ?friend <urn:city> ?friendcity .
      ?friendcity <urn:state> ?friendstate . ?p <urn:score> ?score .
      VALUES ?state { <urn:state:0> <urn:state:1> }
      OPTIONAL { ?p <urn:absent> ?missing } FILTER(?score >= 80)
    } ORDER BY DESC(?score) ?p LIMIT 50'''
    expected=[(f'urn:person:{i}',f'urn:state:{i%4}',f'urn:state:{((i+1)%2000)%4}',str(i%100),None) for i in range(2000) if i%4 in (0,1) and i%100>=80]
    expected.sort(key=lambda row:(-int(row[3]),row[0]));expected=expected[:50]
    cases=[('simple','SELECT ?city WHERE { <urn:person:123> <urn:city> ?city }',['city'],[('urn:city:3',)]),
           ('complex',complex_query,['p','state','friendstate','score','missing'],expected)]
    report={'status':'running','measurement_origin':'same machine as HTTP server; consensus peers in other availability zones','queries':{},'initial_status':json.loads(request('/_cluster/status'))}
    for name,text,names,oracle in cases:
        samples=[]
        for i in range(args.samples+10):
            started=time.perf_counter();result=query(text);elapsed=(time.perf_counter()-started)*1000
            if rows(result,names)!=oracle:raise AssertionError(name+' differs from independent oracle')
            if i>=10:samples.append(elapsed)
        report['queries'][name]={**statistics_for(samples),'answer_sha256':hashlib.sha256(json.dumps(oracle).encode()).hexdigest()}
    simple=cases[0][1]
    def worker(_):
        samples=[]
        for i in range(40):
            started=time.perf_counter();result=query(simple)
            if rows(result,['city'])!=[('urn:city:3',)]:raise AssertionError('concurrent lookup differs')
            samples.append((time.perf_counter()-started)*1000)
        return samples
    start=time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(3) as pool:samples=[value for group in pool.map(worker,range(3)) for value in group]
    duration=time.perf_counter()-start
    report['concurrent_simple']={**statistics_for(samples),'concurrency':3,'queries_per_second':len(samples)/duration}
    namespace='urn:perf:'+uuid.uuid4().hex+':'
    start=time.perf_counter()
    for batch in range(20):
        body=''.join(f'<{namespace}{batch*500+i}> <urn:perf:predicate> <urn:perf:object> .\n' for i in range(500))
        request('/web.rya/loadrdf',body,uuid.uuid4().hex)
    duration=time.perf_counter()-start
    report['ingest']={'triples':10000,'batch_triples':500,'seconds':duration,'triples_per_second':10000/duration}
    result=query('SELECT ?s WHERE { ?s <urn:perf:predicate> <urn:perf:object> }')
    actual={row['s']['value'] for row in result['results']['bindings'] if row['s']['value'].startswith(namespace)}
    if actual!={namespace+str(i) for i in range(10000)}:raise AssertionError('ingest oracle differs')
    report['status']='passed';report['final_status']=json.loads(request('/_cluster/status'))
    pathlib.Path(args.output).write_text(json.dumps(report,indent=2)+'\n')
    print(json.dumps(report),flush=True)


if __name__=='__main__':main()
