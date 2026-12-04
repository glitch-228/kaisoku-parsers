#!/usr/bin/env python3
"""Build and execute the V2 SDK probe on an explicitly selected disposable Android emulator."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'io.github.glitch228.kaisoku.moduleprobe'

def command(args, **kwargs):
    result = subprocess.run([str(value) for value in args], text=True, capture_output=True,
        timeout=kwargs.pop('timeout',180), **kwargs)
    if result.returncode:
        raise RuntimeError('Android probe command failed: '+str(args[0])+'\n'+result.stdout+'\n'+result.stderr)
    return result.stdout

def build(sdk, output):
    classpath = json.loads((ROOT/'build/moduleProbe/classpath.json').read_text())
    output.mkdir(parents=True,exist_ok=True)
    files = {}
    def add(name, data):
        if name.startswith('META-INF/') or not name.endswith('.class'): return
        if name == 'module-info.class': return
        if name in files: assert files[name] == data, 'Conflicting host class '+name
        files[name] = data
    for directory in classpath['main'] + classpath['probe']:
        folder = Path(directory)
        for file in folder.rglob('*.class'): add(file.relative_to(folder).as_posix(),file.read_bytes())
    for path in classpath['dependencies']:
        if not zipfile.is_zipfile(path): continue
        with zipfile.ZipFile(path) as jar:
            for name in jar.namelist():
                # Android supplies org.json; shipping another copy would change the host contract.
                if not name.startswith('org/json/'): add(name,jar.read(name))
    host = output/'host.jar'
    with zipfile.ZipFile(host,'w',compression=zipfile.ZIP_DEFLATED) as jar:
        for name,data in sorted(files.items()): jar.writestr(name,data)
    tools = sorted((sdk/'build-tools').iterdir())[-1]
    dex = output/'dex';dex.mkdir()
    command([tools/'d8','--release','--min-api','26','--lib',classpath['android'],'--output',dex,host],
        env=dict(os.environ,JAVA_TOOL_OPTIONS='-Xmx3g -XX:ActiveProcessorCount=2'),timeout=300)
    unsigned = output/'unsigned.apk'
    command([tools/'aapt2','link','-I',classpath['android'],'--manifest',ROOT/'bundle/android/AndroidManifest.xml','-o',unsigned])
    with zipfile.ZipFile(unsigned,'a',compression=zipfile.ZIP_DEFLATED) as apk:
        for file in sorted(dex.glob('classes*.dex')): apk.write(file,file.name)
    aligned = output/'aligned.apk'
    command([tools/'zipalign','-P','16','-f','4',unsigned,aligned])
    key=output/'probe.jks'
    command(['keytool','-genkeypair','-keystore',key,'-storepass','android','-keypass','android','-alias','probe',
        '-keyalg','RSA','-keysize','2048','-validity','30','-dname','CN=Kaisoku disposable module probe'])
    apk=output/'probe.apk'
    command([tools/'apksigner','sign','--ks',key,'--ks-key-alias','probe','--ks-pass','pass:android','--key-pass','pass:android','--out',apk,aligned])
    return apk

def execute(sdk, apk, sources, protection, serial, port):
    assert serial.startswith('emulator-') and serial[9:].isdigit(), 'Only an explicitly selected disposable emulator is supported'
    adb=[sdk/'platform-tools/adb','-P',str(port),'-s',serial]
    command(adb+['install','--no-incremental','-r','-t',apk])
    paths={}
    for kind,folder in [('sources',sources),('protection',protection)]:
        files=[]
        command(adb+['shell','run-as',PACKAGE,'mkdir','-p','code_cache/'+kind])
        for file in sorted((folder/'dex').glob('classes*.dex')):
            remote='/data/local/tmp/kaisoku-module-'+kind+'-'+file.name
            command(adb+['push',file,remote])
            target='code_cache/'+kind+'/'+file.name
            command(adb+['shell','run-as',PACKAGE,'cp',remote,target])
            command(adb+['shell','run-as',PACKAGE,'chmod','444',target])
            files.append('/data/data/'+PACKAGE+'/'+target)
        assert files
        paths[kind]=':'.join(files)
    result=command(adb+['shell','am','instrument','-w','-e','sources',paths['sources'],'-e','protection',paths['protection'],
        PACKAGE+'/'+PACKAGE+'.ModuleRuntimeProbe'],timeout=300)
    assert 'result=PASS' in result and 'INSTRUMENTATION_CODE: 0' in result,result
    return result

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk',type=Path,required=True);parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('--serial',required=True);parser.add_argument('--adb-port',type=int,default=5037)
    parser.add_argument('--sources',type=Path,default=ROOT/'build/sourceModules/sources')
    parser.add_argument('--protection',type=Path,default=ROOT/'build/sourceModules/protection')
    args=parser.parse_args()
    apk=build(args.sdk,args.out)
    result=execute(args.sdk,apk,args.sources,args.protection,args.serial,args.adb_port)
    (args.out/'android-result.txt').write_text(result)
    def sha(file):return hashlib.sha256(file.read_bytes()).hexdigest()
    (args.out/'acceptance.json').write_text(json.dumps(dict(status='complete',execution='Android ART',serial=args.serial,
        host_sha256=sha(apk),sources_manifest=sha(args.sources/'manifest.json'),protection_manifest=sha(args.protection/'manifest.json')),
        indent=2)+'\n')
    print(result)

if __name__=='__main__':main()
