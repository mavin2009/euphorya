#!/usr/bin/env python3
"""Verify the packaged runtime after restarting the qualified disposable cluster."""
import argparse
import json
import pathlib
import urllib.parse
import urllib.request
import uuid
import time


def main():
    parser=argparse.ArgumentParser(__doc__)
    parser.add_argument('--urls',nargs=3,required=True)
    parser.add_argument('--token-file',required=True)
    parser.add_argument('--output',required=True)
    parser.add_argument('--control')
    args=parser.parse_args();out=pathlib.Path(args.output);out.mkdir(parents=True,exist_ok=True)
    report={'status':'running','checks':0}
    token=pathlib.Path(args.token_file).read_text().strip()
    def request(n,path,data=None,key=None):
        headers={'Authorization':'Bearer '+token,'Content-Type':'text/turtle'}
        if key:headers['Idempotency-Key']=key
        req=urllib.request.Request(args.urls[n]+path,headers=headers,data=None if data is None else data.encode())
        with urllib.request.urlopen(req,timeout=20) as reply:return reply.status,reply.read().decode(),{k.lower():v for k,v in reply.headers.items()}
    def check(value,message):
        if not value:raise AssertionError(message)
        report['checks']+=1
    def query(n,text):
        status,body,_=request(n,'/web.rya/queryrdf?query.resultformat=json&query='+urllib.parse.quote(text))
        check(status==200,'query succeeded');return json.loads(body)
    try:
        for n in range(3):
            end=time.monotonic()+60
            while True:
                try:
                    if request(n,'/_cluster/ready')[0]==200:break
                except OSError:
                    if time.monotonic()>=end:raise
                time.sleep(.2)
        key='release-'+uuid.uuid4().hex
        body='[] <urn:release:verified> "'+key+'" .'
        original=request(0,'/web.rya/loadrdf',body,key)
        check(original[0]==204,'release mutation committed')
        check(original[2].get('x-euphorya-commit-index') is not None,'commit index returned')
        for n in range(3):
            repeated=request(n,'/web.rya/loadrdf',body,key)
            check(repeated[2].get('x-euphorya-commit-index')==original[2].get('x-euphorya-commit-index'),'receipt commit index retained')
            result=query(n,'SELECT ?s WHERE { ?s <urn:release:verified> "'+key+'" }')
            check(len(result['results']['bindings'])==1,'release mutation exactly once')
            result=query(n,'SELECT ?s ?state WHERE { ?s <urn:city> ?city . ?city <urn:state> ?state } ORDER BY ?s LIMIT 25')
            expected=sorted((f'urn:person:{i}',f'urn:state:{i%4}') for i in range(2000))[:25]
            actual=[(row['s']['value'],row['state']['value']) for row in result['results']['bindings']]
            check(actual==expected,'persistent graph join oracle')
            result=query(n,'SELECT ?s ?i WHERE { ?s <urn:ha:ack> ?i }')
            check(len(result['results']['bindings'])==64,'acknowledged crash traffic retained')
            check(json.loads(request(n,'/_cluster/transactions/blank-retry')[1])['state']=='COMMITTED','original receipt retained')
        report['status']='passed'
    except BaseException as failure:
        report['status']='failed';report['failure']=repr(failure);raise
    finally:
        report['finished_epoch']=time.time();(out/'report.json').write_text(json.dumps(report,indent=2)+'\n')
        print(json.dumps(report),flush=True)


if __name__=='__main__':main()
