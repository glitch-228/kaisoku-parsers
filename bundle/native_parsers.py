#!/usr/bin/env python3
"""Build-only tools for the Kaisoku native-parser ABI and signed update format. Never publishes."""
import argparse
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'org/koitharu/kotatsu/parsers/'
FACTORY = PACKAGE + 'MangaParserFactoryKt'


def owned(name):
    return name == FACTORY or name.startswith(FACTORY + '$') or name.startswith((PACKAGE + 'site/', PACKAGE + 'core/')) or (
        name.startswith(PACKAGE + 'util/') and not name.startswith(PACKAGE + 'util/LinkResolver'))


def contract_sources():
    base = ROOT / 'src/main/kotlin' / PACKAGE
    files = []
    for p in base.rglob('*.kt'):
        relative = p.relative_to(base).as_posix()
        if not owned(PACKAGE + relative[:-3]) and not relative.startswith(('site/', 'modules/impl/')):
            files.append(p)
    return sorted(files)


def contract_hash():
    digest = hashlib.sha256()
    files = contract_sources() + [ROOT / 'gradle/libs.versions.toml', ROOT / 'build.gradle.kts', ROOT / 'native-bundle.gradle']
    for file in sorted(files):
        digest.update(file.relative_to(ROOT).as_posix().encode() + b'\0' + file.read_bytes() + b'\0')
    # Factory implementations may change, but host enum identities may not change in a compatible update.
    names = sorted(set(re.findall(r'@MangaSourceParser\s*\(\s*(?:name\s*=\s*)?"([A-Z0-9_]+)"',
                                  '\n'.join(p.read_text() for p in (ROOT / 'src/main/kotlin').rglob('*.kt')))))
    assert names, 'No native sources found'
    digest.update('\n'.join(names).encode())
    return 'kaisoku-native-v1:' + digest.hexdigest(), names


def class_info(raw):
    data = io.BytesIO(raw)
    def take(n):
        value = data.read(n)
        assert len(value) == n, 'Truncated class file'
        return value
    def u1(): return take(1)[0]
    def u2(): return struct.unpack('>H', take(2))[0]
    def u4(): return struct.unpack('>I', take(4))[0]
    assert u4() == 0xcafebabe
    take(4)
    count = u2(); pool = [None] * count; index = 1
    while index < count:
        tag = u1()
        if tag == 1: pool[index] = take(u2()).decode('utf-8', errors='replace')
        elif tag in (3, 4): take(4)
        elif tag in (5, 6): take(8); index += 1
        elif tag in (7, 8, 16, 19, 20): pool[index] = (tag, u2())
        elif tag in (9, 10, 11, 12, 17, 18): pool[index] = (tag, u2(), u2())
        elif tag == 15: take(3)
        else: raise ValueError('Unknown class constant ' + str(tag))
        index += 1
    def cls(n): return pool[pool[n][1]] if n else ''
    access = u2(); name = cls(u2()); parent = cls(u2()); interfaces = [cls(u2()) for _ in range(u2())]
    members = []; methods = set()
    for kind in ('field', 'method'):
        for _ in range(u2()):
            flags = u2(); member = pool[u2()]; desc = pool[u2()]
            for _ in range(u2()):
                take(2); take(u4())
            if not flags & 2:
                members.append((kind, member, desc, flags))
                if kind == 'method' and not flags & (0x0400 | 0x0008): methods.add(member + desc)
    refs = []
    for value in pool:
        if isinstance(value, tuple) and value[0] in (9, 10, 11):
            pair = pool[value[2]]
            refs.append((value[0], cls(value[1]), pool[pair[1]], pool[pair[2]]))
    return dict(name=name, access=access, parent=parent, interfaces=interfaces, members=sorted(members), methods=methods, refs=refs)


def check_platform(classes, xml):
    root = ET.parse(xml).getroot()
    api = {c.get('name'): c for c in root.findall('class')}
    def available(owner, kind, name, desc, seen=None):
        seen = set() if seen is None else seen
        if owner in seen: return False
        seen.add(owner)
        c = api.get(owner)
        if c is None or int(c.get('since', '1')) > 26: return False
        expected = name if kind == 9 else name + desc
        for member in c.findall('field' if kind == 9 else 'method'):
            if member.get('name') == expected:
                return int(member.get('since', c.get('since', '1'))) <= 26 and not member.get('removed')
        return any(available(link.get('name'), kind, name, desc, seen) for tag in ['extends', 'implements'] for link in c.findall(tag))
    errors = set()
    for c in classes:
        if not owned(c['name']): continue
        for kind, owner, name, desc in c['refs']:
            if owner.startswith(('java/', 'javax/', 'android/', 'org/json/')):
                # D8 lowers compiler-generated invokedynamic bootstrap machinery; it is not a runtime call.
                if owner.startswith('java/lang/invoke/'):
                    continue
                if owner.startswith('['): continue
                # API metadata omits this public StringBuilder forwarding method because its
                # implementation historically came from a hidden superclass. Public SDK21+
                # stubs declare it and every supported Android runtime exposes it.
                if (owner, name, desc) == ('java/lang/StringBuilder', 'setCharAt', '(IC)V'):
                    continue
                if not available(owner, kind, name, desc):
                    errors.add(f'{c["name"]}: {owner}.{name}{desc}')
    assert not errors, 'Not available on Android 8:\n' + '\n'.join(sorted(errors))


def check_host_interfaces(classes, classpath, native_defaults=False):
    # Older/desugared host contracts require concrete implementations. Kaisoku's native-update
    # contract uses minSDK26 and frozen parent interfaces, preserving existing Kotlin default methods
    # and DefaultImpls for installed plugins. Do not mutate the public compiler ABI to build updates.
    definitions = {c['name']: c for c in classes}
    for path in classpath.split(os.pathsep):
        if not path or not Path(path).is_file() or not zipfile.is_zipfile(path): continue
        with zipfile.ZipFile(path) as jar:
            for entry in jar.namelist():
                if not entry.endswith('.class') or entry == 'module-info.class' or entry.startswith('META-INF/'): continue
                c = class_info(jar.read(entry))
                definitions.setdefault(c['name'], c)
    def platform(name): return name.startswith(('java/', 'javax/', 'android/'))
    def defaults(name, seen=None):
        seen = set() if seen is None else seen
        if name in seen or platform(name): return set()
        seen.add(name)
        c = definitions.get(name)
        if not c: return set()
        found = {member+desc for kind,member,desc,flags in c['members'] if kind=='method' and not flags & (0x400|8|2)}
        for parent in c['interfaces']: found |= defaults(parent, seen)
        return found
    def implemented(c, seen=None):
        seen = set() if seen is None else seen
        if c['name'] in seen: return set()
        seen.add(c['name'])
        found = set(c['methods'])
        parent = definitions.get(c['parent'])
        if parent: found |= implemented(parent, seen)
        return found
    def inherited_interfaces(c, seen=None):
        seen = set() if seen is None else seen
        if c['name'] in seen: return set()
        seen.add(c['name'])
        result = set(c['interfaces'])
        parent = definitions.get(c['parent'])
        if parent: result |= inherited_interfaces(parent, seen)
        return result
    errors = set()
    for c in classes:
        if not owned(c['name']): continue
        if not native_defaults and not c['access'] & (0x400|0x200):
            requirements = set()
            for interface in inherited_interfaces(c):
                if not owned(interface): requirements |= defaults(interface)
            missing = requirements - implemented(c)
            if missing: errors.add(c['name'] + ' must declare host defaults: ' + ', '.join(sorted(missing)))
        for kind,owner,name,desc in c['refs']:
            definition = definitions.get(owner)
            if kind not in (10,11) or not definition or platform(owner) or owned(owner) or not definition['access'] & 0x200: continue
            for member_kind,member,descriptor,flags in definition['members']:
                if not native_defaults and member_kind=='method' and member==name and descriptor==desc and not flags & 0x400:
                    errors.add(c['name'] + ' calls a desugared host interface method: ' + owner + '.' + name + desc)
    assert not errors, 'Host default-interface incompatibility:\n' + '\n'.join(sorted(errors))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['contract', 'generate-api', 'dump-abi', 'check-abi', 'bundle', 'keygen'])
    parser.add_argument('--classes', type=Path, default=ROOT/'build/classes/kotlin/main')
    parser.add_argument('--out', type=Path, default=ROOT/'build/nativeParsers')
    parser.add_argument('--sdk', type=Path)
    parser.add_argument('--classpath', default='')
    parser.add_argument('--key', type=Path)
    parser.add_argument('--repository')
    parser.add_argument('--title', default='Kaisoku sources')
    parser.add_argument('--sources', help='Optional comma-separated subset of existing source IDs provided by this repository')
    parser.add_argument('--version', type=int)
    parser.add_argument('--manifest-url')
    parser.add_argument('--archive-url')
    args = parser.parse_args()
    if args.action == 'keygen':
        assert args.key and not args.key.exists(), 'Choose a new private key path outside the repository'
        assert not args.key.resolve().is_relative_to(ROOT.resolve()), 'Do not keep signing keys in the repository'
        args.key.parent.mkdir(parents=True, exist_ok=True)
        old = os.umask(0o077)
        try:
            subprocess.run(['openssl','genpkey','-algorithm','RSA','-pkeyopt','rsa_keygen_bits:3072','-out',str(args.key)], check=True)
        finally: os.umask(old)
        public = subprocess.check_output(['openssl','pkey','-in',str(args.key),'-pubout','-outform','DER'])
        print(json.dumps(dict(key=base64.b64encode(public).decode(), fingerprint=hashlib.sha256(public).hexdigest())))
        return
    contract, sources = contract_hash()
    if args.action == 'contract': print(contract); return
    if args.action == 'generate-api':
        file = args.out / 'org/koitharu/kotatsu/parsers/NativeParserApi.kt'
        file.parent.mkdir(parents=True, exist_ok=True)
        content = 'package org.koitharu.kotatsu.parsers\npublic object NativeParserApi { public const val CONTRACT: String = "' + contract + '" }\n'
        if not file.exists() or file.read_text() != content: file.write_text(content)
        return
    files = sorted(args.classes.rglob('*.class'))
    assert files, 'Compile the parsers before checking/building a bundle'
    classes = [class_info(p.read_bytes()) for p in files]
    lines = []
    for c in classes:
        if owned(c['name']) or c['name'].startswith(PACKAGE+'modules/impl/') or c['name'] in (PACKAGE+'NativeParserApi', PACKAGE+'NativeModuleApiV2') or re.search(r'\$\d', c['name']): continue
        lines.append(json.dumps({k:c[k] for k in ['name','access','parent','interfaces','members']}, sort_keys=True))
    abi = '\n'.join(sorted(lines)) + '\n'
    record = ROOT/'api/native-parser-v1.txt'
    if args.action == 'dump-abi':
        record.parent.mkdir(exist_ok=True); record.write_text(abi); print(record); return
    assert record.is_file() and record.read_text() == abi, 'Native parser ABI changed; review/dump it and ship a matching APK before publishing'
    if args.action == 'check-abi': print('Native parser ABI matches its reviewed record'); return
    if args.sources:
        selected = sorted(set(args.sources.split(',')))
        assert selected and set(selected) <= set(sources), 'Unknown source identity in --sources'
        sources = selected
    assert args.sdk and args.key and args.key.is_file() and args.version and 0 < args.version < 2**63
    assert args.repository and re.fullmatch(r'[a-z0-9][a-z0-9._-]{2,63}', args.repository)
    assert all(value and value.startswith('https://') for value in [args.archive_url, args.manifest_url])
    platforms = sorted((args.sdk/'platforms').glob('*/data/api-versions.xml'))
    assert platforms, 'SDK API-level metadata is required'
    check_platform(classes, platforms[-1])
    check_host_interfaces(classes, args.classpath, native_defaults=True)
    args.out.mkdir(parents=True, exist_ok=True)
    classes_jar = args.out/'implementation.jar'
    with zipfile.ZipFile(classes_jar,'w') as jar:
        for path,c in zip(files,classes):
            if owned(c['name']): jar.write(path, path.relative_to(args.classes).as_posix())
    tools = sorted((args.sdk/'build-tools').glob('*/d8'))
    assert tools, 'Android D8 is required'
    dex_dir = args.out/'dex'
    dex_dir.mkdir(exist_ok=True)
    for file in dex_dir.iterdir():
        if file.suffix == '.dex': file.unlink()
    platform = platforms[-1].parents[1]/'android.jar'
    cmd = [str(tools[-1]), '--release', '--min-api','26','--lib',str(platform),
           '--classpath',str(args.classes),'--output',str(dex_dir)]
    for item in args.classpath.split(os.pathsep):
        if item: cmd += ['--classpath',item]
    subprocess.run(cmd+[str(classes_jar)],check=True,env=dict(os.environ, JAVA_TOOL_OPTIONS='-Xmx2g -XX:ActiveProcessorCount=2'))
    dex = sorted(dex_dir.glob('classes*.dex'),key=lambda p: 1 if p.name=='classes.dex' else int(p.stem[7:]))
    assert 1 <= len(dex) <= 8 and sum(p.stat().st_size for p in dex) <= 32*1024*1024
    archive = args.out/f'parsers-{args.version}.zip'
    with zipfile.ZipFile(archive,'w',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as output:
        for path in dex:
            info = zipfile.ZipInfo(path.name, (1980,1,1,0,0,0)); info.compress_type=zipfile.ZIP_DEFLATED
            output.writestr(info,path.read_bytes())
    assert archive.stat().st_size <= 16*1024*1024
    def sha(file): return hashlib.sha256(file.read_bytes()).hexdigest()
    payload = dict(format=1,repository=args.repository,contract=contract,version=args.version,archive=args.archive_url,
        size=archive.stat().st_size,sha256=sha(archive),sources=sources,
        dex=[dict(name=p.name,size=p.stat().st_size,sha256=sha(p)) for p in dex])
    raw = json.dumps(payload,sort_keys=True,separators=(',',':')).encode()
    signature = subprocess.check_output(['openssl','dgst','-sha256','-sign',str(args.key)],input=raw)
    envelope = dict(payload=base64.b64encode(raw).decode(),signature=base64.b64encode(signature).decode())
    (args.out/'manifest.json').write_text(json.dumps(envelope,separators=(',',':')))
    public = subprocess.check_output(['openssl','pkey','-in',str(args.key),'-pubout','-outform','DER'])
    (args.out/'repository.json').write_text(json.dumps(dict(format=1,id=args.repository,title=args.title,
        manifest=args.manifest_url,key=base64.b64encode(public).decode()),indent=2))
    print(json.dumps(dict(archive=str(archive),contract=contract,sources=len(sources),publisher=hashlib.sha256(public).hexdigest())))


if __name__ == '__main__': main()
