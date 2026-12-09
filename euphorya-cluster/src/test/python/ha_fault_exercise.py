#!/usr/bin/env python3
"""Additional opt-in operational faults against the same disposable three-node cluster.

Adds control actions disk-reserve, disk-release, probe-peer-auth, corrupt-checkpoint,
repair-checkpoint to the main HA runner's stop/start contract.
"""
import argparse
import http.client as http_client
import json
import pathlib
import socket
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request


def main():
    p=argparse.ArgumentParser(__doc__)
    p.add_argument('--urls',nargs=3,required=True)
    p.add_argument('--token-file',required=True)
    p.add_argument('--control',required=True)
    p.add_argument('--output',required=True)
    args=p.parse_args();out=pathlib.Path(args.output);out.mkdir(parents=True,exist_ok=True)
    report={'status':'running','checks':0,'events':[]}
    def check(condition,message):
        if not condition:raise AssertionError(message)
        report['checks']+=1
    def event(name):
        report['events'].append({'name':name,'epoch':time.time()});print(name,flush=True)
        (out/'report.json').write_text(json.dumps(report,indent=2)+'\n')
    def token():return pathlib.Path(args.token_file).read_text().strip()
    def http(n,path,method='GET',body=None,key=None):
        headers={'Authorization':'Bearer '+token(),'Content-Type':'text/turtle'}
        if key:headers['Idempotency-Key']=key
        req=urllib.request.Request(args.urls[n]+path,data=None if body is None else body.encode(),headers=headers,method=method)
        try:
            with urllib.request.urlopen(req,timeout=25) as response:return response.status,response.read().decode()
        except urllib.error.HTTPError as failure:return failure.code,failure.read().decode()
    def control(action,n):subprocess.run([args.control,action,str(n)],check=True,timeout=90)
    def ready(n):
        end=time.monotonic()+60
        while time.monotonic()<end:
            try:
                if http(n,'/_cluster/ready')[0]==200:return
            except OSError:pass
            time.sleep(.2)
        raise AssertionError(f'node {n} unavailable')
    try:
        for n in range(3):ready(n)
        control('probe-peer-auth',0);check(True,'peer without client certificate rejected');event('peer_mtls_rejection_passed')
        control('disk-reserve',0)
        try:
            response=http(0,'/web.rya/loadrdf','POST','<urn:reserve> <urn:p> <urn:o> .','disk-reserve')
            check(response[0]==507,'disk reserve rejects before submission')
            check(http(0,'/_cluster/metrics')[0]==200,'telemetry works under disk pressure')
        finally:control('disk-release',0)
        check(http(0,'/web.rya/loadrdf','POST','<urn:reserve> <urn:p> <urn:o> .','disk-reserve')[0]==204,'admission recovers after disk release')
        event('disk_reserve_recovery_passed')

        # Send a complete mutation and discard the connection without consuming its response.
        endpoint=urllib.parse.urlparse(args.urls[1]);body='[] <urn:disconnected> "once" .'
        connection=http_client.HTTPConnection(endpoint.hostname,endpoint.port,timeout=5)
        connection.request('POST','/web.rya/loadrdf',body=body.encode(),headers={'Authorization':'Bearer '+token(),'Content-Type':'text/turtle','Idempotency-Key':'disconnected'})
        connection.close();time.sleep(.5)
        check(http(2,'/web.rya/loadrdf','POST',body,'disconnected')[0]==204,'retry after discarded response')
        response=http(0,'/web.rya/queryrdf?query.resultformat=json&query='+urllib.parse.quote('SELECT ?s WHERE { ?s <urn:disconnected> "once" }'))
        check(response[0]==200 and len(json.loads(response[1])['results']['bindings'])==1,'disconnect retry executes once')
        event('disconnected_mutation_recovery_passed')

        # A partial request body must eventually release its HTTP/admission resources.
        sock=socket.create_connection((endpoint.hostname,endpoint.port),timeout=5);sock.settimeout(30)
        request=('POST /web.rya/loadrdf HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer '+token()+
                 '\r\nContent-Type: text/turtle\r\nContent-Length: 1000\r\nIdempotency-Key: slow-body\r\n\r\n<urn:')
        start=time.monotonic();sock.sendall(request.encode())
        try:
            received=sock.recv(1024)
            check(not received or b' 4' in received or b' 5' in received,'partial request cannot succeed')
        finally:sock.close()
        report['slow_body_release_seconds']=time.monotonic()-start
        ready(1);event('slow_body_deadline_passed')

        check(http(0,'/_cluster/checkpoint','POST','')[0]==200,'checkpoint before corruption')
        control('stop',0);control('corrupt-checkpoint',0);control('start',0);time.sleep(3)
        available=False
        try:available=http(0,'/_cluster/ready')[0]==200
        except OSError:pass
        check(not available,'corrupt checkpoint must not serve data')
        control('probe-corruption-log',0)
        check(http(1,'/web.rya/loadrdf','POST','<urn:while-corrupt> <urn:p> <urn:o> .','while-corrupt')[0]==204,'majority survives corrupt replica')
        control('stop',0);control('repair-checkpoint',0);control('start',0);ready(0)
        response=http(0,'/web.rya/queryrdf?query.resultformat=json&query='+urllib.parse.quote('ASK { <urn:while-corrupt> <urn:p> <urn:o> }'))
        check(response[0]==200 and json.loads(response[1])['boolean'],'repaired replica catches up')
        event('checkpoint_corruption_recovery_passed')
        report['status']='passed'
    except BaseException as failure:
        report['status']='failed';report['failure']=repr(failure);raise
    finally:
        report['finished_epoch']=time.time();(out/'report.json').write_text(json.dumps(report,indent=2)+'\n')


if __name__=='__main__':main()
