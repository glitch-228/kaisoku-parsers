#!/usr/bin/env python3
"""Select executed Android acceptance or an explicitly reviewed, tag-scoped Beta rollout."""
import argparse
import hashlib
import json
from pathlib import Path
import re

import source_modules

ROOT = Path(__file__).resolve().parents[1]
HOST_CHECKS = ['newMangaId', 'newNovelId', 'restart', 'healthyRollback', 'protectionPolicy',
               'extensionIsolation', 'identityRoundTrip']


def manual_rollout(tag, contract, root=None):
    root = root or ROOT
    gate = json.loads((root / 'api/source-update-manual-beta.json').read_text())
    assert gate['format'] == 1 and gate['mode'] == 'manual-beta-test'
    assert gate['status'] == 'pending-user-verification', 'A manual rollout is not Android acceptance'
    assert gate['tag'] == tag and gate['contract'] == contract, 'Manual rollout is for a different tag or SDK'
    host = gate['host']
    assert host['repository'] == 'glitch-228/Kaisoku'
    assert re.fullmatch(r'v[0-9]+\.[0-9]+\.[0-9]+-beta[0-9]+', host['tag'])
    assert re.fullmatch(r'[0-9a-f]{40}', host['commit'])
    assert re.fullmatch(r'[0-9a-f]{64}', host['sha256']) and host['code'] >= 2093
    assert host['asset'].endswith('-installable.apk') and '/' not in host['asset']
    return gate


def android_host(contract, root=None):
    """Reviewed host configuration, not a claim that Android checks already ran."""
    root = root or ROOT
    config = json.loads((root / 'api/source-update-android-host.json').read_text())
    assert config['format'] == 1 and config['mode'] == 'execute-host'
    assert config['contract'] == contract, 'The pinned host must support this SDK'
    host = config['host']
    assert host['repository'] == 'glitch-228/Kaisoku'
    assert re.fullmatch(r'[0-9a-f]{40}', host['commit'])
    assert host['code'] >= 2096
    return config


def validate_android_acceptance(evidence, contract, root=None):
    config = android_host(contract, root)
    assert evidence['status'] == 'complete' and evidence['execution'] == 'Android ART'
    assert evidence['contract'] == contract
    assert evidence['host_repository'] == config['host']['repository']
    assert evidence['host_commit'] == config['host']['commit']
    assert re.fullmatch(r'[0-9a-f]{64}', evidence['host_apk_sha256'])
    assert all(evidence['host_checks'][name] is True for name in HOST_CHECKS)
    phases = evidence['host_phases']
    assert set(phases) == {'install', 'read', 'rollback', 'eviction'}
    assert all(value['status'] == 'pass' and value['phase'] == name and value['contract'] == contract
               for name, value in phases.items())
    assert len({value['pid'] for value in phases.values()}) == 4
    return config


def select_mode(tag, contract):
    file = ROOT / 'api/source-update-manual-beta.json'
    if file.exists() and json.loads(file.read_text()).get('tag') == tag:
        manual_rollout(tag, contract)
        return 'manual-beta-test'
    android_host(contract)
    return 'android'


def prepare_manual(tag, modules, output):
    contract = source_modules.contract()
    gate = manual_rollout(tag, contract)
    evidence = dict(status='pending-user-verification', execution='Manual Beta rollout', tag=tag,
                    contract=contract, host_sha256=gate['host']['sha256'])
    for role in ['sources', 'protection']:
        evidence[role + '_manifest'] = hashlib.sha256(
            (modules / role / 'manifest.json').read_bytes()).hexdigest()
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(evidence, indent=2) + '\n')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tag', required=True)
    parser.add_argument('--prepare-manual', type=Path)
    parser.add_argument('--modules', type=Path, default=ROOT / 'build/sourceModules')
    args = parser.parse_args()
    if args.prepare_manual:
        prepare_manual(args.tag, args.modules, args.prepare_manual)
    else:
        print(select_mode(args.tag, source_modules.contract()))
