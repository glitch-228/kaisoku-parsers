#!/usr/bin/env python3
"""Initial Android host acceptance from immutable, maintainer-supplied lab fixtures. Never publishes."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import zipfile
import android_check

PACKAGE='io.github.glitch228.kaisoku.debug'
CLASS='org.koitharu.kotatsu.core.parser.updates.SourceUpdatesAcceptanceTest'

def sha(file):return hashlib.sha256(file.read_bytes()).hexdigest()
def command(args,timeout=300):return android_check.command(args,timeout=timeout)

def extract(archive,destination,expected):
    assert sha(archive)==expected,'Fixture archive hash differs'
    with zipfile.ZipFile(archive) as source:
        names=source.namelist()
        assert len(names)==len(set(names)) and len(names)<=80
        assert sum(item.file_size for item in source.infolist())<=180*1024*1024
        for item in source.infolist():
            path=Path(item.filename)
            assert not path.is_absolute() and '..' not in path.parts
            assert item.file_size<=80*1024*1024
            if item.is_dir():continue
            target=destination/path;target.parent.mkdir(parents=True,exist_ok=True)
            target.write_bytes(source.read(item))
    return json.loads((destination/'inputs.json').read_text())

def execute(args):
    assert args.serial.startswith('emulator-') and args.serial[9:].isdigit()
    args.out.mkdir(parents=True,exist_ok=False)
    files=args.out/'inputs';files.mkdir()
    inputs=extract(args.archive,files,args.sha256)
    for name,digest in inputs['files'].items():
        assert sha(files/name)==digest,name
    adb=[args.sdk/'platform-tools/adb','-s',args.serial]
    result=android_check.execute(args.sdk,files/'probe.apk',files/'production/sources',files/'production/protection',args.serial,5037)
    (args.out/'sdk-result.txt').write_text(result)
    for name in ['host.apk','tests.apk']:
        command(adb+['install','--no-incremental','-r','-t',files/name])
    listing=command(adb+['shell','pm','list','instrumentation'])
    runner=next(line.split('instrumentation:')[1].split(' ')[0] for line in listing.splitlines() if '(target='+PACKAGE+')' in line)
    for role in ['good','bad','policy']:
        command(adb+['shell','run-as',PACKAGE,'mkdir','-p','files/v2-acceptance/input/'+role])
        for file in sorted((files/'fixtures'/role).iterdir()):
            assert file.name=='manifest.json' or file.suffix=='.zip'
            remote='/data/local/tmp/v2-acceptance-'+role+'-'+file.name
            command(adb+['push',file,remote])
            command(adb+['shell','run-as',PACKAGE,'cp',remote,'files/v2-acceptance/input/'+role+'/'+file.name])
    phases=[]
    for phase in ['install','read','rollback','eviction']:
        command(adb+['shell','am','force-stop',PACKAGE])
        text=command(adb+['shell','am','instrument','-w','-e','class',CLASS,'-e','phase',phase,runner],timeout=600)
        (args.out/(phase+'.txt')).write_text(text)
        assert 'OK (1 test)' in text and 'FAILURES!!!' not in text,text
        report=json.loads(command(adb+['shell','run-as',PACKAGE,'cat','files/v2-acceptance/'+phase+'-result.json']))
        assert report['status']=='pass';phases.append(report)
    assert len({phase['pid'] for phase in phases})==len(phases),'Process restart was not exercised'
    contract=phases[0]['contract'];assert all(phase['contract']==contract for phase in phases)
    evidence=dict(status='complete',execution='Android ART',contract=contract,sdk=command(adb+['shell','getprop','ro.build.version.sdk']).strip(),
        fixture_archive_sha256=args.sha256,host_sha256=sha(files/'host.apk'),tests_sha256=sha(files/'tests.apk'),
        checks=dict.fromkeys(['newMangaId','newNovelId','restart','healthyRollback','protectionPolicy','extensionIsolation','identityRoundTrip'],True),phases=phases)
    (args.out/'acceptance.json').write_text(json.dumps(evidence,indent=2)+'\n')
    print(json.dumps(evidence,indent=2))

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk',required=True,type=Path);parser.add_argument('--serial',required=True)
    parser.add_argument('--archive',required=True,type=Path);parser.add_argument('--sha256',required=True)
    parser.add_argument('--out',required=True,type=Path)
    execute(parser.parse_args())
