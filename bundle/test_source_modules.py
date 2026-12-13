import base64
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile
from unittest import mock

import source_modules as modules
import publish_source_feed as publisher
import source_release_gate as gate

class SourceModuleContractsTest(unittest.TestCase):
 def test_release_archive_ignores_file_order_timestamps_and_host_compressor(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);first=root/'classes.dex';second=root/'classes2.dex'
   first.write_bytes(b'dex\n035\0'+bytes(range(256))*8);second.write_bytes(b'second dex')
   left=root/'left.zip';right=root/'right.zip'
   modules.write_dex_archive(left,[second,first])
   os.utime(first,(123456,123456));os.utime(second,(987654,987654))
   with mock.patch.object(zipfile.zlib,'compressobj',side_effect=AssertionError('Host compressor was used')):
    modules.write_dex_archive(right,[first,second])
   self.assertEqual(left.read_bytes(),right.read_bytes())
   with zipfile.ZipFile(right) as archive:
    self.assertEqual(archive.namelist(),['classes.dex','classes2.dex'])
    self.assertEqual(archive.read('classes.dex'),first.read_bytes())
    self.assertEqual(archive.read('classes2.dex'),second.read_bytes())
 def test_role_ownership_excludes_host_sdk_and_extensions(self):
  for name in ['org/koitharu/kotatsu/parsers/modules/api/SourceModuleV2', 'org/koitharu/kotatsu/parsers/model/Manga',
               'okhttp3/OkHttpClient', 'eu/kanade/tachiyomi/source/Source']:
   for role in ['sources','protection']:self.assertFalse(modules.owns(name,role))
  for name in [modules.SOURCE_ENTRY, modules.PACKAGE+'MangaParser',modules.PACKAGE+'model/MangaParserSource',
               'org/koitharu/kotatsu/site/Fixture', 'org/koitharu/kotatsu/core/parser/CSSBackground']:
   self.assertTrue(modules.owns(name,'sources'));self.assertFalse(modules.owns(name,'protection'))
  self.assertTrue(modules.owns(modules.PROTECTION_ENTRY,'protection'))
  self.assertFalse(modules.owns(modules.PROTECTION_ENTRY,'sources'))
 def test_contract_ignores_implementation_and_changes_with_shared_sdk(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);(root/'api').mkdir();(root/'gradle').mkdir()
   api=root/'api/source-module-v2.txt';api.write_text('shared signatures')
   caps=root/'api/source-module-v2-capabilities.json';caps.write_text('{"api":2}')
   (root/'gradle/libs.versions.toml').write_bytes((modules.ROOT/'gradle/libs.versions.toml').read_bytes())
   with mock.patch.multiple(modules,ROOT=root,SDK_RECORD=api,CAPABILITIES=caps):
    first=modules.contract();(root/'source.kt').write_text('new source')
    self.assertEqual(first,modules.contract())
    api.write_text('new shared method');self.assertNotEqual(first,modules.contract())

class PublisherGateTest(unittest.TestCase):
 def fixture(self,root):
  (root/'api').mkdir();key=b'public fixture key'
  (root/'api/source-publisher-v2.json').write_text(json.dumps({'fingerprint':hashlib.sha256(key).hexdigest()}))
  checks=dict.fromkeys(['newMangaId','newNovelId','restart','healthyRollback','protectionPolicy','extensionIsolation','identityRoundTrip'],True)
  host={'repository':'glitch-228/Kaisoku','commit':'a'*40,'tag':'v9.8.7','code':2096}
  gate={'format':1,'mode':'execute-host','contract':'fixture-api','host':host}
  (root/'api/source-update-android-host.json').write_text(json.dumps(gate))
  tag='parsers-v2-20261205.1';acceptance={'status':'complete','execution':'Android ART','contract':'fixture-api',
   'host_repository':host['repository'],'host_commit':host['commit'],'host_apk_sha256':'b'*64,'host_checks':checks,
   'host_phases':{name:{'phase':name,'pid':index+100,'status':'pass','contract':'fixture-api'} for index,name in enumerate(['install','read','rollback','eviction'])}}
  folders=root/'modules'
  for role in ['sources','protection']:
   folder=folders/role;folder.mkdir(parents=True)
   archive=folder/f'{role}-2026120501.zip';archive.write_bytes(b'private unit fixture archive')
   payload={'format':2,'kind':role,'repository':f'kaisoku.{role}.v2','contract':'fixture-api','version':2026120501,
    'archive':f'https://github.com/glitch-228/kaisoku-parsers/releases/download/{tag}/{archive.name}',
    'sha256':publisher.sha(archive),'size':archive.stat().st_size}
   manifest=folder/'manifest.json'
   manifest.write_text(json.dumps({'payload':base64.b64encode(json.dumps(payload).encode()).decode(),'signature':'rehearsal'}))
   acceptance[role+'_manifest']=publisher.sha(manifest)
   (folder/'repository.json').write_text(json.dumps({'id':payload['repository'],'manifest':f'https://raw.githubusercontent.com/glitch-228/kaisoku-parsers/source-updates/v2/{role}/manifest.json','key':'rehearsal'}))
   (folder/'provenance.json').write_text(json.dumps({'commit':'reviewed-commit','archive':archive.name}))
  accepted=root/'acceptance.json';accepted.write_text(json.dumps(acceptance))
  args=type('Arguments',(),dict(tag=tag,modules=folders,acceptance=accepted,key=root/'private-key',dry_run=True))()
  return args,key
 def run_gate(self,root,args,key):
  with mock.patch.object(publisher,'ROOT',root),mock.patch.object(publisher,'git',return_value='reviewed-commit'),       mock.patch.object(publisher.source_modules,'contract',return_value='fixture-api'),       mock.patch.object(publisher.subprocess,'run',return_value=subprocess.CompletedProcess([],0)),       mock.patch.object(publisher.subprocess,'check_output',side_effect=lambda cmd,**kw: key if cmd[:2]==['openssl','pkey'] else b'fixture-signature'),       mock.patch.object(publisher,'gh',side_effect=AssertionError('Dry-run tried a remote mutation')),       mock.patch.object(publisher.urllib.request,'urlopen',side_effect=AssertionError('Dry-run tried network')),       contextlib.redirect_stdout(io.StringIO()):publisher.publish(args)
 def test_valid_dry_run_never_publishes_or_contacts_services(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.fixture(root);self.run_gate(root,args,key)
 def test_missing_android_host_gate_prevents_signing(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.fixture(root);(root/'api/source-update-android-host.json').unlink()
   with self.assertRaises(FileNotFoundError):self.run_gate(root,args,key)
 def test_mismatched_runtime_evidence_is_rejected(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.fixture(root);value=json.loads(args.acceptance.read_text());value['sources_manifest']='wrong';args.acceptance.write_text(json.dumps(value))
   with self.assertRaises(AssertionError):self.run_gate(root,args,key)
 def test_changed_archive_cannot_reuse_android_acceptance(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.fixture(root);next((args.modules/'sources').glob('*.zip')).write_bytes(b'changed')
   with self.assertRaises(AssertionError):self.run_gate(root,args,key)
 def test_wrong_publisher_key_and_ordinary_tag_are_rejected(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.fixture(root)
   with self.assertRaises(AssertionError):self.run_gate(root,args,b'wrong public key')
   args.tag='master'
   with self.assertRaises(AssertionError):self.run_gate(root,args,key)

 def test_configured_host_is_not_execution_evidence(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.fixture(root)
   evidence=json.loads(args.acceptance.read_text());evidence['host_checks']['restart']=False
   args.acceptance.write_text(json.dumps(evidence))
   with self.assertRaises(AssertionError):self.run_gate(root,args,key)
 def test_host_commit_and_separate_processes_are_required(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.fixture(root);original=args.acceptance.read_text()
   evidence=json.loads(original);evidence['host_commit']='c'*40;args.acceptance.write_text(json.dumps(evidence))
   with self.assertRaises(AssertionError):self.run_gate(root,args,key)
   evidence=json.loads(original)
   for value in evidence['host_phases'].values():value['pid']=100
   args.acceptance.write_text(json.dumps(evidence))
   with self.assertRaises(AssertionError):self.run_gate(root,args,key)

class ManualBetaGateTest(PublisherGateTest):
 def manual_fixture(self, root):
  args,key=self.fixture(root)
  (root/'api/source-update-android-host.json').unlink()
  host={'repository':'glitch-228/Kaisoku','tag':'v9.8.7-beta9','commit':'a'*40,'code':2093,
        'asset':'kaisoku-v9.8.7-beta9-2093-installable.apk','sha256':'b'*64}
  (root/'api/source-update-manual-beta.json').write_text(json.dumps({'format':1,'mode':'manual-beta-test',
   'status':'pending-user-verification','tag':args.tag,'contract':'fixture-api','host':host}))
  evidence=json.loads(args.acceptance.read_text())
  evidence.update(status='pending-user-verification',execution='Manual Beta rollout',tag=args.tag,
                  contract='fixture-api',host_sha256=host['sha256'])
  args.acceptance.write_text(json.dumps(evidence));args.manual_beta_rollout=True
  return args,key
 def test_manual_rollout_requires_explicit_publisher_option(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.manual_fixture(root);self.run_gate(root,args,key)
   args.manual_beta_rollout=False
   with self.assertRaises(FileNotFoundError):self.run_gate(root,args,key)
 def test_manual_rollout_rejects_other_tags_and_sdk(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.manual_fixture(root)
   with self.assertRaises(AssertionError):gate.manual_rollout('parsers-v2-20261205.2','fixture-api',root)
   with self.assertRaises(AssertionError):gate.manual_rollout(args.tag,'another-sdk',root)
   with mock.patch.object(gate,'ROOT',root):
    self.assertEqual('manual-beta-test',gate.select_mode(args.tag,'fixture-api'))
    with self.assertRaises(FileNotFoundError):gate.select_mode('parsers-v2-20261205.2','fixture-api')
 def test_manual_rollout_never_claims_android_execution(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.manual_fixture(root)
   evidence=json.loads(args.acceptance.read_text());evidence.update(status='complete',execution='Android ART')
   args.acceptance.write_text(json.dumps(evidence))
   with self.assertRaises(AssertionError):self.run_gate(root,args,key)
 def test_manual_evidence_is_bound_to_host_and_modules(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.manual_fixture(root)
   for field in ['host_sha256','sources_manifest','protection_manifest']:
    original=args.acceptance.read_text();evidence=json.loads(original);evidence[field]='changed'
    args.acceptance.write_text(json.dumps(evidence))
    with self.assertRaises(AssertionError):self.run_gate(root,args,key)
    args.acceptance.write_text(original)
 def test_manual_rollout_retains_archive_and_signer_checks(self):
  with tempfile.TemporaryDirectory() as name:
   root=Path(name);args,key=self.manual_fixture(root)
   with self.assertRaises(AssertionError):self.run_gate(root,args,b'wrong public key')
   next((args.modules/'sources').glob('*.zip')).write_bytes(b'changed')
   with self.assertRaises(AssertionError):self.run_gate(root,args,key)

if __name__=='__main__':unittest.main()
