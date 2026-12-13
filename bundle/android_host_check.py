#!/usr/bin/env python3
"""Build the pinned public host with a disposable trust pin, then exercise source updates on Android."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess

import source_release_gate
import source_modules

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'io.github.glitch228.kaisoku.debug'
TEST = 'org.koitharu.kotatsu.core.parser.updates.SourceUpdatesAcceptanceTest'


def command(args, **kwargs):
    result = subprocess.run([str(value) for value in args], text=True, capture_output=True,
                            timeout=kwargs.pop('timeout', 120), **kwargs)
    if result.returncode:
        raise RuntimeError('Host acceptance failed: ' + str(args[0]) + '\n' + result.stdout + '\n' + result.stderr)
    return result.stdout


def sha(file):
    return hashlib.sha256(file.read_bytes()).hexdigest()


def validate_phases(phases, contract):
    assert set(phases) == {'install', 'read', 'rollback', 'eviction'}
    assert all(value['status'] == 'pass' and value['phase'] == phase and value['contract'] == contract
               for phase, value in phases.items())
    assert len({value['pid'] for value in phases.values()}) == 4, 'Restart phases must execute in separate processes'
    return dict.fromkeys(source_release_gate.HOST_CHECKS, True)


def prepare(host, output, identity, pin):
    assert command(['git','rev-parse','HEAD'], cwd=host).strip() == pin['commit']
    assert not command(['git','status','--porcelain','--untracked-files=no'], cwd=host).strip(), 'Use a fresh host checkout'
    trust = host/'app/src/main/kotlin/org/koitharu/kotatsu/core/parser/updates/OfficialSourceFeed.kt'
    original = trust.read_text()
    patched, count = re.subn(r'private const val KEY = "[^"]+"', 'private const val KEY = "'+identity['key']+'"', original)
    assert count == 1
    patched, count = re.subn(r'private const val FINGERPRINT = "[^"]+"',
                             'private const val FINGERPRINT = "'+identity['fingerprint']+'"', patched)
    assert count == 1
    trust.write_text(patched)
    init = output/'host.init.gradle'
    quote = lambda value: "'"+str(value).replace('\\','\\\\').replace("'","\\'")+"'"
    init.write_text('''gradle.beforeSettings { settings ->
 settings.includeBuild(PARSER_PATH) {
  name = 'host-probe-parsers'
  dependencySubstitution {
   substitute module('com.github.glitch-228:kaisoku-parsers') using project(':')
   substitute module('com.github.KotatsuApp:kotatsu-parsers') using project(':')
  }
 }
}
gradle.projectsEvaluated {
 allprojects { project ->
  if (project.path == ':app') {
   project.android.sourceSets.androidTest.java.srcDir(FIXTURE_PATH)
   project.dependencies.add('androidTestImplementation',
    'androidx.work:work-testing:' + project.libs.versions.workRuntime.get())
  }
 }
}
'''.replace('PARSER_PATH', quote(ROOT)).replace('FIXTURE_PATH', quote(ROOT/'bundle/host-fixtures/app')))
    try:
        with (output/'host-build.log').open('w') as log:
            subprocess.run([str(host/'gradlew'),'-I',str(init),':app:assembleDebug',':app:assembleDebugAndroidTest',
                            '--no-daemon','--no-parallel','--max-workers=2','--build-cache','--console=plain',
                            '-Pkotlin.compiler.execution.strategy=in-process',
                            '-Dorg.gradle.jvmargs=-Xmx4g -XX:ActiveProcessorCount=2'], cwd=host,
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=1800)
        app = host/'app/build/outputs/apk/debug/app-debug.apk'
        tests = host/'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
        record = dict(host_commit=pin['commit'], app=str(app), tests=str(tests),
                      app_sha256=sha(app), tests_sha256=sha(tests), fixture_pin=identity['fingerprint'])
        (output/'build-receipt.json').write_text(json.dumps(record, indent=2)+'\n')
    finally:
        trust.write_text(original)


def execute(args, output, record, contract, pin):
    assert re.fullmatch(r'emulator-[0-9]+', args.serial), 'Only a disposable emulator is supported'
    app = Path(record['app']); tests = Path(record['tests'])
    assert sha(app) == record['app_sha256'] and sha(tests) == record['tests_sha256']
    assert record['host_commit'] == pin['commit']
    evidence = json.loads(args.sdk_evidence.read_text())
    assert evidence['status'] == 'complete' and evidence['execution'] == 'Android ART'
    adb = [args.sdk/'platform-tools/adb','-s',args.serial]
    for file in [app, tests]: command(adb+['install','--no-incremental','-t','-r',file])
    command(adb+['shell','run-as',PACKAGE,'mkdir','-p','files/v2-acceptance/input'])
    for role in ['good','bad','policy']:
        for file in sorted((args.fixtures/role).iterdir()):
            if file.name != 'manifest.json' and file.suffix != '.zip': continue
            remote = '/data/local/tmp/host-fixture-'+role+'-'+file.name
            command(adb+['push',file,remote])
            target = 'files/v2-acceptance/input/'+role
            command(adb+['shell','run-as',PACKAGE,'mkdir','-p',target])
            command(adb+['shell','run-as',PACKAGE,'cp',remote,target+'/'+file.name])
    phases = {}
    for phase in ['install','read','rollback','eviction']:
        command(adb+['shell','am','force-stop',PACKAGE])
        text = command(adb+['shell','am','instrument','-w','-e','class',TEST,'-e','phase',phase,
                           PACKAGE+'.test/org.koitharu.kotatsu.HiltTestRunner'], timeout=180)
        (output/(phase+'.txt')).write_text(text)
        assert 'OK (1 test)' in text and 'FAILURES' not in text and 'INSTRUMENTATION_FAILED' not in text, text
        raw = command(adb+['exec-out','run-as',PACKAGE,'cat','files/v2-acceptance/'+phase+'-result.json'])
        phases[phase] = json.loads(raw)
    evidence.update(contract=contract, host_commit=pin['commit'], host_repository=pin['repository'],
                    host_apk_sha256=sha(app), host_checks=validate_phases(phases, contract), host_phases=phases,
                    fixture_pin=record['fixture_pin'])
    source_release_gate.validate_android_acceptance(evidence, contract)
    (output/'acceptance.json').write_text(json.dumps(evidence, indent=2)+'\n')


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--sdk', type=Path, required=True)
    p.add_argument('--host-checkout', type=Path, required=True)
    p.add_argument('--fixtures', type=Path, required=True)
    p.add_argument('--out', type=Path, required=True)
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument('--prepare-only', action='store_true')
    mode.add_argument('--execute-only', action='store_true')
    p.add_argument('--sdk-evidence', type=Path)
    p.add_argument('--serial')
    args = p.parse_args()
    output = args.out.resolve(); output.mkdir(parents=True, exist_ok=True)
    contract = source_modules.contract()
    pin = source_release_gate.android_host(contract)['host']
    if args.prepare_only:
        identity = json.loads((args.fixtures/'identity.json').read_text())
        prepare(args.host_checkout.resolve(), output, identity, pin)
    else:
        assert args.sdk_evidence is not None and args.serial is not None
        execute(args, output, json.loads((output/'build-receipt.json').read_text()), contract, pin)


if __name__ == '__main__': main()
