#!/usr/bin/env python3
"""Reviewed V2 SDK and reproducible, signed source/protection modules. No network/publication."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tomllib
import zipfile
import native_parsers as legacy

ROOT = legacy.ROOT
PACKAGE = legacy.PACKAGE
SDK_RECORD = ROOT / 'api/source-module-v2.txt'
CAPABILITIES = ROOT / 'api/source-module-v2-capabilities.json'
SOURCE_ENTRY = PACKAGE + 'modules/impl/NativeSourceModuleV2'
PROTECTION_ENTRY = PACKAGE + 'modules/impl/BundledProtectionModuleV2'
PRIVATE_API = ['MangaParser', 'MangaLoaderContext', 'MangaParserAuthProvider', 'model/MangaParserSource', 'util/LinkResolver']
legacy_owned = legacy.owned

def owns(name, kind):
    if kind == 'protection':
        return name == PROTECTION_ENTRY or name.startswith(PROTECTION_ENTRY + '$')
    return name.startswith('org/koitharu/kotatsu/site/') or name == 'org/koitharu/kotatsu/core/parser/CSSBackground' or name.startswith('org/koitharu/kotatsu/core/parser/CSSBackground$') or legacy_owned(name) or any(name == PACKAGE + item or name.startswith(PACKAGE + item + '$') for item in PRIVATE_API) or name == SOURCE_ENTRY or name.startswith(SOURCE_ENTRY + '$') or name.startswith(PACKAGE + 'modules/impl/novel/')

def abi(classes):
    lines = []
    for item in classes:
        name = item['name']
        if owns(name, 'sources') or owns(name, 'protection') or name in [PACKAGE + 'NativeParserApi', PACKAGE + 'NativeModuleApiV2']:
            continue
        # All named shared parent types, including SDK/model/config/dependency wrappers.
        if '$' in name and name.rsplit('$', 1)[-1].isdigit():
            continue
        lines.append(json.dumps({key: item[key] for key in ['name', 'access', 'parent', 'interfaces', 'members']}, sort_keys=True))
    return '\n'.join(sorted(lines)) + '\n'

def contract():
    digest = hashlib.sha256()
    for file in [SDK_RECORD, CAPABILITIES]:
        digest.update(file.name.encode() + b'\0' + file.read_bytes() + b'\0')
    versions = tomllib.loads((ROOT/'gradle/libs.versions.toml').read_text())['versions']
    runtime = {name: versions[name] for name in ['kotlin', 'coroutines', 'okhttp', 'okio', 'json', 'androidx-collection', 'jsoup']}
    digest.update(json.dumps(runtime, sort_keys=True, separators=(',', ':')).encode())
    return 'kaisoku-module-v2:' + digest.hexdigest()

def write_dex_archive(archive, dex):
    # Stored entries keep release bytes independent of the host's zlib implementation.
    with zipfile.ZipFile(archive, 'w', compression=zipfile.ZIP_STORED) as output:
        for file in sorted(dex, key=lambda path: path.name):
            info = zipfile.ZipInfo(file.name, (1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_STORED
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            output.writestr(info, file.read_bytes())

def run(args):
    if args.action == 'generate-api':
        target = args.out / (PACKAGE + 'NativeModuleApiV2.kt')
        target.parent.mkdir(parents=True, exist_ok=True)
        content = 'package org.koitharu.kotatsu.parsers\npublic object NativeModuleApiV2 { public const val CONTRACT: String = "' + contract() + '" }\n'
        if not target.exists() or target.read_text() != content:
            target.write_text(content)
        return
    files = sorted(args.classes.rglob('*.class'))
    assert files, 'Compile classes first'
    classes = [legacy.class_info(file.read_bytes()) for file in files]
    record = abi(classes)
    if args.action == 'dump-abi':
        SDK_RECORD.write_text(record)
        print(SDK_RECORD)
        return
    assert SDK_RECORD.read_text() == record, 'V2 shared ABI changed: review it and ship a matching host APK'
    if args.action == 'check-abi':
        print(contract())
        return
    assert args.sdk and args.key and args.key.is_file() and args.version and 0 < args.version < 2**63
    assert args.repository and __import__('re').fullmatch(r'[a-z0-9][a-z0-9._-]{2,63}', args.repository)
    from urllib.parse import urlparse
    for url in [args.archive_url, args.manifest_url]:
        parsed = urlparse(url)
        assert parsed.scheme == 'https' and parsed.hostname and not parsed.username and not parsed.password and not parsed.fragment
    legacy.owned = lambda name: owns(name, args.kind)
    platforms = sorted((args.sdk/'platforms').glob('*/data/api-versions.xml'))
    assert platforms
    legacy.check_platform(classes, platforms[-1])
    legacy.check_host_interfaces(classes, args.classpath, native_defaults=True)
    args.out.mkdir(parents=True, exist_ok=True)
    selected = [(file, item) for file, item in zip(files, classes) if owns(item['name'], args.kind)]
    entry = SOURCE_ENTRY if args.kind == 'sources' else PROTECTION_ENTRY
    assert any(item['name'] == entry for _, item in selected)
    implementation = args.out/'implementation.jar'
    with zipfile.ZipFile(implementation, 'w', compression=zipfile.ZIP_DEFLATED) as jar:
        for file, item in selected:
            info = zipfile.ZipInfo(file.relative_to(args.classes).as_posix(), (1980,1,1,0,0,0))
            info.compress_type = zipfile.ZIP_DEFLATED
            jar.writestr(info, file.read_bytes())
    dex_dir = args.out/'dex'
    dex_dir.mkdir(exist_ok=True)
    assert not list(dex_dir.glob('*.dex')), 'Use a fresh output directory for immutable release builds'
    tools = sorted((args.sdk/'build-tools').glob('*/d8'))
    assert tools
    command = [str(tools[-1]), '--release', '--min-api', '26', '--lib', str(platforms[-1].parents[1]/'android.jar'),
        '--classpath', str(args.classes), '--output', str(dex_dir)]
    for item in args.classpath.split(os.pathsep):
        if item: command += ['--classpath', item]
    subprocess.run(command + [str(implementation)], check=True,
        env=dict(os.environ, JAVA_TOOL_OPTIONS='-Xmx2g -XX:ActiveProcessorCount=2'))
    dex = sorted(dex_dir.glob('classes*.dex'), key=lambda file: 1 if file.name == 'classes.dex' else int(file.stem[7:]))
    assert 1 <= len(dex) <= 8 and sum(file.stat().st_size for file in dex) <= 32*1024*1024
    archive = args.out/f'{args.kind}-{args.version}.zip'
    write_dex_archive(archive, dex)
    assert archive.stat().st_size <= 16*1024*1024
    catalogue = []
    if args.kind == 'sources':
        # Execute the actual entry point against compiled host dependencies; no sites are contacted.
        runtime = os.pathsep.join([str(args.classes), args.classpath])
        cli = args.out/'catalogue-cli'
        cli.mkdir()
        subprocess.run(['javac', '-cp', runtime, '-d', str(cli), str(ROOT/'bundle/ModuleCatalogueMain.java')], check=True)
        catalogue = json.loads(subprocess.check_output(['java', '-cp', str(cli) + os.pathsep + runtime,
            'ModuleCatalogueMain'], text=True))
        assert 1 <= len(catalogue) <= 10000 and len({item['id'] for item in catalogue}) == len(catalogue)
    def sha(file): return hashlib.sha256(file.read_bytes()).hexdigest()
    payload = dict(format=2, kind=args.kind, repository=args.repository, contract=contract(), version=args.version,
        archive=args.archive_url, size=archive.stat().st_size, sha256=sha(archive),
        sources=[item['id'] for item in catalogue], catalogue=catalogue,
        dex=[dict(name=file.name,size=file.stat().st_size,sha256=sha(file)) for file in dex])
    raw = json.dumps(payload, sort_keys=True, separators=(',', ':')).encode()
    signature = subprocess.check_output(['openssl','dgst','-sha256','-sign',str(args.key)], input=raw)
    public = subprocess.check_output(['openssl','pkey','-in',str(args.key),'-pubout','-outform','DER'])
    (args.out/'manifest.json').write_text(json.dumps(dict(payload=base64.b64encode(raw).decode(),
        signature=base64.b64encode(signature).decode()), separators=(',', ':')))
    (args.out/'repository.json').write_text(json.dumps(dict(format=2, kind=args.kind, id=args.repository,
        title=args.title, manifest=args.manifest_url, key=base64.b64encode(public).decode()), separators=(',', ':')))
    (args.out/'provenance.json').write_text(json.dumps(dict(contract=contract(), kind=args.kind,
        commit=subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip(),
        version=args.version, archive=archive.name, sha256=sha(archive), classes=len(selected)), indent=2)+'\n')
    print(archive)

if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['generate-api','dump-abi','check-abi','bundle'])
    parser.add_argument('--classes',type=Path,default=ROOT/'build/classes/kotlin/main')
    parser.add_argument('--out',type=Path,default=ROOT/'build/sourceModules')
    parser.add_argument('--kind',choices=['sources','protection'],default='sources')
    parser.add_argument('--sdk',type=Path); parser.add_argument('--key',type=Path)
    parser.add_argument('--classpath',default=''); parser.add_argument('--repository')
    parser.add_argument('--title',default='Kaisoku sources'); parser.add_argument('--version',type=int)
    parser.add_argument('--archive-url'); parser.add_argument('--manifest-url')
    run(parser.parse_args())
