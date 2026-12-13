#!/usr/bin/env python3
"""Package synthetic modules with a disposable signing identity, never the official source key."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
MANGA = 'HOST_NEW_MANGA_FIXTURE'
NOVEL = 'native-novel:HOST_NEW_NOVEL_FIXTURE'
VERSION = 9_000_000_001


def run(args, **kwargs):
    return subprocess.check_output([str(arg) for arg in args], **kwargs)


def prepare(sdk, output):
    import source_modules
    output.mkdir(parents=True, exist_ok=True)
    key = output / 'disposable.pem'
    assert not key.exists(), 'Choose a fresh fixture output directory'
    subprocess.run(['openssl', 'genpkey', '-algorithm', 'RSA', '-pkeyopt', 'rsa_keygen_bits:3072', '-out', str(key)],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    key.chmod(0o600)
    public = run(['openssl', 'pkey', '-in', key, '-pubout', '-outform', 'DER'])
    identity = dict(key=base64.b64encode(public).decode(), fingerprint=hashlib.sha256(public).hexdigest())
    (output / 'identity.json').write_text(json.dumps(identity))
    cp = json.loads((ROOT / 'build/moduleProbe/classpath.json').read_text())
    tools = sorted((sdk / 'build-tools').iterdir())[-1]
    catalogue = [dict(id=MANGA, title='New manga fixture', locale='en', contentType='MANGA',
                      domains=['fixture.invalid'], isBroken=False, isTextNovel=False, audience='SAFE'),
                 dict(id=NOVEL, title='New novel fixture', locale='en', contentType='NOVEL',
                      domains=['fixture.invalid'], isBroken=False, isTextNovel=True, audience='MIXED')]
    for name, classes_name, kind, version in [('good','hostGood','sources',VERSION),
            ('bad','hostBad','sources',VERSION+1), ('policy','hostPolicy','protection',VERSION)]:
        target = output / name
        target.mkdir()
        classes = ROOT / 'build/classes/kotlin' / classes_name
        assert list(classes.rglob('*.class')), 'Compile Android host fixtures first'
        jar = target / 'fixture.jar'
        with zipfile.ZipFile(jar, 'w') as archive:
            for file in sorted(classes.rglob('*.class')):
                archive.write(file, file.relative_to(classes).as_posix())
        dex = target / 'dex'
        dex.mkdir()
        command = [tools/'d8','--release','--min-api','26','--lib',cp['android']]
        for path in cp['main'] + cp['dependencies']:
            if Path(path).exists(): command += ['--classpath', path]
        run(command + ['--output', dex, jar], env=dict(os.environ, JAVA_TOOL_OPTIONS='-Xmx3g -XX:ActiveProcessorCount=2'), timeout=300)
        archive = target / f'{kind}-{version}.zip'
        with zipfile.ZipFile(archive, 'w', compression=zipfile.ZIP_DEFLATED) as zipped:
            for file in sorted(dex.glob('classes*.dex')): zipped.write(file, file.name)
        sha = lambda file: hashlib.sha256(file.read_bytes()).hexdigest()
        values = catalogue if kind == 'sources' else []
        payload = dict(format=2, kind=kind, repository=f'kaisoku.{kind}.v2', contract=source_modules.contract(),
                       version=version, archive=f'https://fixture.invalid/{archive.name}', size=archive.stat().st_size,
                       sha256=sha(archive), sources=[entry['id'] for entry in values], catalogue=values,
                       dex=[dict(name=file.name,size=file.stat().st_size,sha256=sha(file)) for file in sorted(dex.glob('classes*.dex'))])
        raw = json.dumps(payload, sort_keys=True, separators=(',', ':')).encode()
        signature = run(['openssl','dgst','-sha256','-sign',key], input=raw)
        (target/'manifest.json').write_text(json.dumps(dict(payload=base64.b64encode(raw).decode(),
                                                           signature=base64.b64encode(signature).decode())))
    key.unlink()  # No later test or publisher needs this ephemeral private key.
    return identity


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    prepare(args.sdk, args.out)
