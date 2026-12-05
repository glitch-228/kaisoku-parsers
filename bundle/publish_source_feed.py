#!/usr/bin/env python3
"""Sign a reviewed release and advance the official feed after immutable assets exist."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import urllib.request
import source_modules
import source_release_gate

ROOT=Path(__file__).resolve().parents[1]
REPOSITORY='glitch-228/kaisoku-parsers'
FEED_BRANCH='source-updates'

def git(*args,cwd=ROOT):return subprocess.check_output(['git',*args],cwd=cwd,text=True).strip()
def sha(file):return hashlib.sha256(file.read_bytes()).hexdigest()
def gh(*args):return subprocess.check_output(['gh',*args],cwd=ROOT,text=True).strip()
def read_payload(file):return json.loads(base64.b64decode(json.loads(file.read_text())['payload']))

def publish(args):
    assert re.fullmatch(r'parsers-v2-[0-9]{8}\.[0-9]+',args.tag),'Only reviewed V2 release tags can publish'
    commit=git('rev-parse',args.tag+'^{commit}')
    assert commit==git('rev-parse','HEAD'),'Checkout the reviewed release tag first'
    subprocess.run(['git','merge-base','--is-ancestor',commit,'origin/master'],cwd=ROOT,check=True)
    contract=source_modules.contract()
    manual = getattr(args, 'manual_beta_rollout', False)
    if manual:
        gate = source_release_gate.manual_rollout(args.tag, contract, ROOT)
    else:
        source_release_gate.android_host(contract, ROOT)
    date,sequence=re.fullmatch(r'parsers-v2-([0-9]{8})\.([0-9]+)',args.tag).groups()
    assert int(sequence)<100
    version=int(date)*100+int(sequence)
    acceptance=json.loads(args.acceptance.read_text())
    if manual:
        assert acceptance['status']=='pending-user-verification' and acceptance['execution']=='Manual Beta rollout'
        assert acceptance['tag']==args.tag and acceptance['contract']==contract
        assert acceptance['host_sha256']==gate['host']['sha256']
    else:
        assert acceptance['status']=='complete' and acceptance['execution']=='Android ART','Execute Android acceptance before publishing'
    roles=['sources','protection'];outputs={}
    for role in roles:
        folder=args.modules/role;manifest=folder/'manifest.json'
        assert acceptance[role+'_manifest']==sha(manifest),'Android acceptance does not match these exact module inputs'
        payload=read_payload(manifest)
        assert payload['format']==2 and payload['kind']==role and payload['repository']=='kaisoku.'+('sources' if role=='sources' else 'protection')+'.v2'
        assert payload['contract']==contract and payload['version']==version,'Release contract/version differs'
        descriptor=json.loads((folder/'repository.json').read_text())
        expected_url='https://raw.githubusercontent.com/'+REPOSITORY+'/'+FEED_BRANCH+'/v2/'+role+'/manifest.json'
        assert descriptor['manifest']==expected_url and descriptor['id']==payload['repository']
        provenance=json.loads((folder/'provenance.json').read_text())
        assert provenance['commit']==commit,'Module source differs from the reviewed tag'
        archive=folder/provenance['archive']
        assert archive.is_file() and sha(archive)==payload['sha256'] and archive.stat().st_size==payload['size']
        assert payload['archive']=='https://github.com/'+REPOSITORY+'/releases/download/'+args.tag+'/'+archive.name
        outputs[role]=(folder,payload,archive)
    public=subprocess.check_output(['openssl','pkey','-in',str(args.key),'-pubout','-outform','DER'])
    # The reviewed public pin belongs in source control; the private half never does.
    expected=json.loads((ROOT/'api/source-publisher-v2.json').read_text())
    assert hashlib.sha256(public).hexdigest()==expected['fingerprint'],'Wrong signing identity'
    signed={}
    for role,(folder,payload,archive) in outputs.items():
        raw=json.dumps(payload,sort_keys=True,separators=(',',':')).encode()
        signature=subprocess.check_output(['openssl','dgst','-sha256','-sign',str(args.key)],input=raw)
        envelope=dict(payload=base64.b64encode(raw).decode(),signature=base64.b64encode(signature).decode())
        descriptor=json.loads((folder/'repository.json').read_text());descriptor['key']=base64.b64encode(public).decode()
        signed[role]=(envelope,descriptor)
    # Normal pushes never publish; dry-run validates everything without touching releases or refs.
    if args.dry_run:
        print(json.dumps(dict(commit=commit,tag=args.tag,versions={role:output[1]['version'] for role,output in outputs.items()})))
        return
    if manual:
        host=gate['host']
        release=json.loads(gh('api','repos/'+host['repository']+'/releases/tags/'+host['tag']))
        assert not release['draft'] and release['prerelease'] and release['tag_name']==host['tag']
        asset=next(item for item in release['assets'] if item['name']==host['asset'])
        assert asset['state']=='uploaded' and asset['digest']=='sha256:'+host['sha256']
        ref=json.loads(gh('api','repos/'+host['repository']+'/git/ref/tags/'+host['tag']))['object']
        while ref['type']=='tag':
            ref=json.loads(gh('api','repos/'+host['repository']+'/git/tags/'+ref['sha']))['object']
        assert ref['type']=='commit' and ref['sha']==host['commit'], 'Manual rollout host tag changed'
    with tempfile.TemporaryDirectory(prefix='kaisoku-feed-') as name:
        directory=Path(name)
        subprocess.run(['git','init','-q',str(directory)],check=True)
        subprocess.run(['git','remote','add','origin','https://github.com/'+REPOSITORY+'.git'],cwd=directory,check=True)
        old=subprocess.run(['git','fetch','--depth=1','origin',FEED_BRANCH],cwd=directory,text=True,capture_output=True)
        if old.returncode==0:
            subprocess.run(['git','checkout','-q','-b',FEED_BRANCH,'FETCH_HEAD'],cwd=directory,check=True)
        else:
            # Ref creation is permitted only for an explicitly absent branch, never for a network failure.
            refs=gh('api','repos/'+REPOSITORY+'/git/matching-refs/heads/'+FEED_BRANCH)
            assert not json.loads(refs),'Could not fetch the existing feed branch'
            subprocess.run(['git','checkout','--orphan',FEED_BRANCH],cwd=directory,check=True,capture_output=True)
        for role,(folder,payload,archive) in outputs.items():
            previous=directory/'v2'/role/'manifest.json'
            if previous.exists():
                current=read_payload(previous)
                assert payload['contract']==current['contract'],'Publish new host contracts at separate versioned endpoints'
                assert payload['version']>current['version'],'Feed versions must strictly increase'
        # Never overwrite released executable assets or reuse a tag.
        found=subprocess.run(['gh','release','view',args.tag,'--repo',REPOSITORY],capture_output=True,text=True)
        assert found.returncode!=0,'Release already exists; choose a fresh reviewed tag'
        gh('release','create',args.tag,'--repo',REPOSITORY,'--verify-tag','--draft','--latest=false',
            '--title','Kaisoku source updates','--notes','Updated reading sources and source compatibility.')
        assets=[]
        for role,(folder,payload,archive) in outputs.items():
            assets.append(str(archive))
            envelope,descriptor=signed[role]
            for kind,value in [('manifest',envelope),('repository',descriptor)]:
                asset=directory/(role+'-'+kind+'.json');asset.write_text(json.dumps(value,separators=(',',':')))
                assets.append(str(asset))
        gh('release','upload',args.tag,'--repo',REPOSITORY,*assets)
        gh('release','edit',args.tag,'--repo',REPOSITORY,'--draft=false','--latest=false')
        for role,(folder,payload,archive) in outputs.items():
            # Confirm public assets before publishing a pointer to them.
            with urllib.request.urlopen(payload['archive'],timeout=60) as response:
                digest=hashlib.sha256();size=0
                while chunk:=response.read(64*1024):
                    size+=len(chunk);assert size<=payload['size'];digest.update(chunk)
                assert size==payload['size'] and digest.hexdigest()==payload['sha256']
            target=directory/'v2'/role;target.mkdir(parents=True,exist_ok=True)
            envelope,descriptor=signed[role]
            (target/'manifest.json').write_text(json.dumps(envelope,separators=(',',':'))+'\n')
            (target/'repository.json').write_text(json.dumps(descriptor,separators=(',',':'))+'\n')
        subprocess.run(['git','add','v2'],cwd=directory,check=True)
        subprocess.run(['git','-c','user.name=Kaisoku sources','-c','user.email=source-updates@users.noreply.github.com',
            'commit','-qm','Update reading sources'],cwd=directory,check=True)
        # A normal fast-forward rejects a concurrently changed feed. No force pushes.
        subprocess.run(['git','push','origin','HEAD:refs/heads/'+FEED_BRANCH],cwd=directory,check=True)
    print('Published '+args.tag)

if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--tag',required=True);p.add_argument('--key',type=Path,required=True)
    p.add_argument('--modules',type=Path,default=ROOT/'build/sourceModules')
    p.add_argument('--acceptance',type=Path,required=True);p.add_argument('--dry-run',action='store_true')
    p.add_argument('--manual-beta-rollout',action='store_true',help='Use only the exact reviewed manual Beta rollout; does not claim Android acceptance')
    publish(p.parse_args())
