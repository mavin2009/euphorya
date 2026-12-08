#!/usr/bin/env python3
"""EC2-only Wikidata prefix benchmark for the unmodified Euphorya HTTP server.

Run on a temporary instance, never on the development workstation. All RDF remains
on the instance. Reports distinguish downloaded bytes from successfully ingested
bytes and record failures; this is not a claim that the full target was ingested.
"""
import argparse
from collections import Counter, defaultdict
import gzip
import hashlib
import json
import math
import os
from pathlib import Path
import re
import statistics
import subprocess
import threading
import time
import urllib.error
import urllib.request

IRI_TRIPLE = re.compile(rb'^(<[^>]+>)\s+(<[^>]+>)\s+(<[^>]+>)\s*\.\s*$')
SUBJECT = re.compile(rb'^(<[^>]+>)\s+')


def atomic_json(path, value):
    temp = path.with_suffix('.tmp')
    temp.write_text(json.dumps(value, indent=2)+'\n')
    temp.replace(path)


def ec2_identity():
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    token = opener.open(urllib.request.Request('http://169.254.169.254/latest/api/token', method='PUT',
        headers={'X-aws-ec2-metadata-token-ttl-seconds':'21600'}), timeout=3).read().decode()
    with opener.open(urllib.request.Request('http://169.254.169.254/latest/dynamic/instance-identity/document',
        headers={'X-aws-ec2-metadata-token':token}), timeout=3) as response:
        return json.load(response)


class Meter:
    def __init__(self, pid):
        self.pid = pid
        self.peak_rss = 0
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self.sample, daemon=True)
        self.thread.start()

    def read(self):
        try:
            status = Path(f'/proc/{self.pid}/status').read_text()
            rss = int(re.search(r'^VmRSS:\s+(\d+)', status, re.M)[1])*1024
            self.peak_rss = max(self.peak_rss, rss)
            stat = Path(f'/proc/{self.pid}/stat').read_text().split(') ',1)[1].split()
            cpu = (int(stat[11])+int(stat[12]))/os.sysconf('SC_CLK_TCK')
            io = dict(line.split(': ') for line in Path(f'/proc/{self.pid}/io').read_text().splitlines())
            return dict(rss_bytes=rss,cpu_seconds=cpu,read_bytes=int(io['read_bytes']),write_bytes=int(io['write_bytes']))
        except (FileNotFoundError, ProcessLookupError, TypeError):
            return {}

    def sample(self):
        while not self.stop.wait(.2):
            self.read()

    def close(self):
        self.stop.set()
        self.thread.join()


def http(path, data, content_type, timeout=125):
    request = urllib.request.Request('http://127.0.0.1:8080/web.rya'+path, data=data,
        headers={'Content-Type':content_type,'Accept':'application/sparql-results+json'},method='POST')
    start = time.perf_counter()
    try:
        with urllib.request.urlopen(request,timeout=timeout) as response:
            return response.status,response.read(),time.perf_counter()-start
    except urllib.error.HTTPError as failure:
        return failure.code,failure.read(),time.perf_counter()-start
    except (OSError, TimeoutError) as failure:
        return 0,str(failure).encode(),time.perf_counter()-start


def query(text):
    return http('/queryrdf?query.resultformat=json&query.infer=false',text.encode(),'application/sparql-query')


def download(url, destination, minimum):
    start=time.perf_counter()
    digest=hashlib.sha256()
    total=records=0
    request=urllib.request.Request(url,headers={'User-Agent':'EuphoryaBenchmark/0.1 (bounded RDF prefix)'})
    with urllib.request.urlopen(request, timeout=90) as response:
        provenance=dict(url=response.url,etag=response.headers.get('ETag'),last_modified=response.headers.get('Last-Modified'),
                        full_compressed_length=response.headers.get('Content-Length'))
        class Counted:
            bytes=0
            def read(self,n=-1):
                data=response.read(n)
                self.bytes+=len(data)
                return data
        counted=Counted()
        with gzip.GzipFile(fileobj=counted) as stream, destination.open('wb') as out:
            while total<minimum:
                line=stream.readline(16<<20)
                if not line: raise RuntimeError('Dump ended before requested prefix size')
                if not line.endswith(b'\n'): raise RuntimeError('Oversized or incomplete N-Triples line')
                out.write(line);digest.update(line);total+=len(line)
                if line.strip() and not line.lstrip().startswith(b'#'): records+=1
                if records%500000==0: print(json.dumps(dict(event='download',bytes=total,records=records)),flush=True)
        provenance.update(compressed_bytes_read=counted.bytes)
    elapsed=time.perf_counter()-start
    return dict(**provenance,uncompressed_bytes=total,records=records,sha256=digest.hexdigest(),seconds=elapsed,
                uncompressed_mib_per_second=total/(1<<20)/elapsed,
                selection='Contiguous dump prefix ending at a complete N-Triples line; not a random or graph-complete sample',
                integrity='SHA-256 of uncompressed subset; full gzip trailer/checksum unavailable for intentionally truncated stream')


def batches(path):
    data=bytearray();count=0
    with path.open('rb') as stream:
        for line in stream:
            if len(data)+len(line)>4<<20 or count==25000:
                yield bytes(data),count
                data.clear();count=0
            data.extend(line)
            if line.strip() and not line.lstrip().startswith(b'#'): count+=1
        if data: yield bytes(data),count


def workloads(path, loaded_bytes):
    # Derive anchors and predicates from the actual accepted prefix, independently
    # of query results. No entity names or property identifiers are hard-coded.
    outgoing=defaultdict(list); subjects=Counter(); consumed=0
    with path.open('rb') as stream:
        for line in stream:
            if consumed+len(line)>loaded_bytes: break
            consumed+=len(line)
            match=SUBJECT.match(line)
            if match: subjects[match[1].decode()]+=1
            match=IRI_TRIPLE.match(line)
            if match:
                s,p,o=(v.decode() for v in match.groups())
                if len(outgoing[s])<256: outgoing[s].append((p,o))
    if not subjects: return [],{}
    # Prefer a verified two-hop path through loaded entities, with a small first hop.
    seeds=[]
    for s,edges in outgoing.items():
        for p,o in edges:
            if o in outgoing and o!=s and subjects[s]<=150 and subjects[o]<=500:
                seeds.append((subjects[s]+subjects[o],s,p,o))
    seeds.sort()
    if seeds: _,s,p,o=seeds[0]
    else:
        s=next(iter(subjects));p,o=outgoing[s][0] if outgoing[s] else ('<urn:no-predicate>','<urn:no-object>')
    cases=[
        ('subject_lookup',f'SELECT ?p ?o WHERE {{ {s} ?p ?o }} LIMIT 100'),
        ('predicate_object_lookup',f'SELECT ?s WHERE {{ ?s {p} {o} }} LIMIT 100'),
        ('bounded_scan','SELECT ?s ?p ?o WHERE {?s ?p ?o} LIMIT 100'),
        ('subject_filter',f'SELECT ?p ?o WHERE {{ {s} ?p ?o FILTER(isIRI(?o)) }} LIMIT 100'),
        ('full_scan_filter_topk','SELECT ?s ?p ?o WHERE {?s ?p ?o FILTER(isIRI(?o))} ORDER BY ?s ?p ?o LIMIT 100')]
    if seeds:
        p2,o2=outgoing[o][0]
        cases += [
            ('unanchored_two_hop_topk',f'SELECT ?root ?middle ?target WHERE {{ ?root {p} ?middle . ?middle {p2} ?target FILTER(isIRI(?target)) }} ORDER BY ?root ?middle ?target LIMIT 100'),
            ('two_hop_join',f'SELECT ?middle ?target WHERE {{ {s} {p} ?middle . ?middle {p2} ?target }} LIMIT 100'),
            ('join_optional_filter_order',f'SELECT ?middle ?target ?detail WHERE {{ {s} {p} ?middle . ?middle {p2} ?target OPTIONAL {{?target {p2} ?detail}} FILTER(isIRI(?target)) }} ORDER BY ?middle ?target LIMIT 100'),
            ('values_union_minus',f'SELECT DISTINCT ?middle ?target WHERE {{ VALUES ?root {{ {s} {s} }} {{?root {p} ?middle . ?middle {p2} ?target}} UNION {{?root {p} ?target BIND(?root AS ?middle)}} MINUS {{?target <urn:euphorya:benchmark:absent> ?excluded}} }} ORDER BY ?middle ?target LIMIT 100'),
            ('self_join_subquery',f'SELECT ?middle ?target WHERE {{ {{SELECT DISTINCT ?middle WHERE {{ {s} {p} ?middle }} LIMIT 20}} ?middle {p2} ?target . ?middle {p2} ?same FILTER(?target=?same) }} ORDER BY ?middle ?target LIMIT 100')]
    return cases,dict(sampled_subject_count=len(subjects),two_hop_seed_found=bool(seeds),anchor=s,first_predicate=p,intermediate=o)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo',type=Path,required=True)
    parser.add_argument('--work',type=Path,required=True)
    parser.add_argument('--url',default='https://dumps.wikimedia.org/wikidatawiki/entities/latest-truthy.nt.gz')
    parser.add_argument('--bytes',type=int,default=2<<30)
    parser.add_argument('--repeats',type=int,default=6)
    args=parser.parse_args()
    if args.bytes<1 or args.repeats<2:
        parser.error('Positive target bytes and at least two query repetitions are required')
    identity=ec2_identity()  # Fail before any download unless actually running on EC2.
    args.work.mkdir(parents=True,exist_ok=True)
    if any(args.work.iterdir()):
        raise FileExistsError('Benchmark requires an empty work directory to avoid reusing an existing store')
    report=dict(status='running',benchmark_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),instance=identity,source_revision=(args.repo/'benchmark-source.json').read_text() if (args.repo/'benchmark-source.json').exists() else subprocess.check_output(['git','rev-parse','HEAD'],cwd=args.repo,text=True).strip(),
                target_uncompressed_bytes=args.bytes,mode='unmodified HTTP server with MVStore persistence',
                settings={'heap_max':'40g','query_memory_bytes':32<<30,'store_max_quads':0,'store_cache_mib':512,'concurrency':1,'query_timeout_seconds':120,'rss_sampling_interval_seconds':.2},
                limitations=['Sequential prefix, not a representative random sample','Truthy RDF excludes statement qualifiers/references',
                            'HTTP timings include parsing, snapshot/index construction, planning, execution and serialization',
                            'Repeated queries reuse JVM/OS warmth; HTTP does not retain the physical plan; persisted indexes and storage cache are shared',
                            f'{args.repeats} samples per query are descriptive, not a tail-latency certification'])
    report_path=args.work/'report.json'
    atomic_json(report_path,report)
    data=args.work/'wikidata-subset.nt'
    report['download']=download(args.url,data,args.bytes)
    atomic_json(report_path,report)
    print(json.dumps(dict(event='download_complete',**report['download'])),flush=True)
    cp=str(args.repo/'euphorya-cli/target/classes')+':'+(args.repo/'euphorya-cli/target/classpath.txt').read_text().strip()
    log=(args.work/'server.log').open('w')
    command=['/opt/jdk/bin/java','-Xms1g','-Xmx40g','-XX:+UseG1GC','-XX:+ExitOnOutOfMemoryError',
             '-Xlog:gc*:file='+str(args.work/'gc.log')+':time,uptime,level,tags','-cp',cp,'io.euphorya.cli.Main','serve',
             '--host=127.0.0.1','--port=8080','--store.path='+str(args.work/'native.mv.db'),'--store.max-quads=0','--store.cache-mib=512',
             '--query.memory-bytes='+str(32<<30),'--query.timeout-seconds=120','--server.max-request-bytes='+str(8<<20),
             '--server.max-response-bytes='+str(8<<20),'--server.max-concurrent-queries=1']
    server=subprocess.Popen(command,stdout=log,stderr=subprocess.STDOUT)
    meter=Meter(server.pid)
    try:
        for _ in range(120):
            if server.poll() is not None: raise RuntimeError('Server exited during startup')
            status,_,_=query('ASK {}')
            if status==200: break
            time.sleep(.5)
        else: raise RuntimeError('Server startup timeout')
        started=time.perf_counter(); successful_bytes=successful_records=0; latencies=[]; failure=None
        before=meter.read()
        with (args.work/'ingest.jsonl').open('w') as events:
            for number,(payload,count) in enumerate(batches(data)):
                status,body,elapsed=http('/loadrdf?format=ntriples',payload,'application/n-triples')
                event=dict(batch=number,bytes=len(payload),records=count,status=status,seconds=elapsed,**meter.read())
                if status not in (200,204):
                    event['error']=body.decode(errors='replace')[:1000]; failure=event
                else:
                    successful_bytes+=len(payload);successful_records+=count;latencies.append(elapsed)
                event.update(accepted_records=successful_records,accepted_bytes=successful_bytes)
                events.write(json.dumps(event)+'\n');events.flush()
                print(json.dumps(dict(event='ingest',**event)),flush=True)
                if failure: break
        duration=time.perf_counter()-started
        report['ingest']=dict(accepted_input_records=successful_records,accepted_input_bytes=successful_bytes,
            target_fully_ingested=successful_bytes==report['download']['uncompressed_bytes'],seconds_including_failed_attempt=duration,
            successful_request_seconds=sum(latencies),accepted_records_per_successful_request_second=successful_records/max(sum(latencies),1e-9),
            accepted_mib_per_successful_request_second=successful_bytes/(1<<20)/max(sum(latencies),1e-9),
            failure=failure,process_before=before,process_after=meter.read(),peak_rss_bytes=meter.peak_rss,
            note='Input records are not a distinct-quad count; rejected atomic batches are excluded')
        atomic_json(report_path,report)
        cases,seeds=workloads(data,min(successful_bytes,116526286))
        seeds['anchor_derivation_max_bytes']=min(successful_bytes,116526286)
        report['query_seed']=seeds;report['queries']=[]
        for name,text in cases:
            measurements=[]; result_counts=[]; result_hashes=[]; error=None
            for repetition in range(args.repeats):
                before=meter.read();status,body,elapsed=query(text);after=meter.read()
                measurement=dict(repetition=repetition,status=status,seconds=elapsed,process_before=before,process_after=after)
                if status!=200:
                    error=body.decode(errors='replace')[:1000];measurement['error']=error;measurements.append(measurement);break
                parsed=json.loads(body);bindings=parsed['results']['bindings'];result_counts.append(len(bindings))
                canonical=sorted(json.dumps(row,sort_keys=True) for row in bindings)
                result_hashes.append(hashlib.sha256('\n'.join(canonical).encode()).hexdigest())
                measurement.update(rows=len(bindings),response_bytes=len(body));measurements.append(measurement)
            times=[m['seconds'] for m in measurements if m['status']==200]
            warm=times[1:]
            case=dict(name=name,query=text,status='failed' if error else 'passed',measurements=measurements,
                      first_seconds=times[0] if times else None,repeat_median_seconds=statistics.median(warm) if warm else None,
                      repeat_p95_seconds=sorted(warm)[math.ceil(.95*len(warm))-1] if warm else None,
                      result_rows=result_counts,result_bags_stable=len(set(result_hashes))<=1,error=error)
            if times and (not all(result_counts) or not case['result_bags_stable']): case['status']='unexpected_results'
            report['queries'].append(case);atomic_json(report_path,report)
            print(json.dumps(dict(event='query',name=name,status=case['status'],first_seconds=case['first_seconds'],repeat_median_seconds=case['repeat_median_seconds'],result_rows=result_counts)),flush=True)
        report['peak_server_rss_bytes']=meter.peak_rss
        report['store_file_bytes']=(args.work/'native.mv.db').stat().st_size
        report['status']='completed' if report['ingest']['target_fully_ingested'] else 'capacity_limit_or_ingestion_failure'
        atomic_json(report_path,report)
    except BaseException as error:
        report['status']='failed';report['error']=repr(error);atomic_json(report_path,report);raise
    finally:
        server.terminate()
        try: server.wait(timeout=30)
        except subprocess.TimeoutExpired: server.kill();server.wait()
        meter.close();log.close()


if __name__=='__main__':
    main()
