"""Build-side ABI/distribution guards; no network, signing key, APK or device."""
import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location('native_parsers', Path(__file__).with_name('native_parsers.py'))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class NativeParserProducerTest(unittest.TestCase):
    def test_namespace_boundary_keeps_models_and_link_resolver_parent_owned(self):
        for suffix in ['site/Foo', 'core/AbstractMangaParser', 'util/StringsKt', 'MangaParserFactoryKt']:
            self.assertTrue(module.owned(module.PACKAGE + suffix))
        for name in ['java/lang/Object', module.PACKAGE + 'model/Manga', module.PACKAGE + 'MangaParser', module.PACKAGE + 'util/LinkResolver$Inner']:
            self.assertFalse(module.owned(name))

    def test_contract_tracks_host_api_source_ids_and_dependencies_but_not_site_bodies(self):
        with tempfile.TemporaryDirectory() as temp:
            old = module.ROOT
            module.ROOT = root = Path(temp)
            try:
                base = root / 'src/main/kotlin' / module.PACKAGE
                site = base / 'site/Fixture.kt'
                site.parent.mkdir(parents=True)
                site.write_text('@MangaSourceParser("FIXTURE") class Fixture { fun parse() = 1 }')
                api = base / 'MangaParser.kt'; api.write_text('interface MangaParser')
                (root/'gradle').mkdir(); (root/'gradle/libs.versions.toml').write_text('kotlin="test"')
                for file in ['build.gradle.kts','native-bundle.gradle']: (root/file).write_text('build-contract')
                initial, names = module.contract_hash()
                self.assertEqual(['FIXTURE'], names)
                site.write_text(site.read_text().replace('= 1','= 2'))
                self.assertEqual(initial,module.contract_hash()[0])
                site.write_text(site.read_text()+'\n@MangaSourceParser(name="SECOND") class Second')
                self.assertNotEqual(initial,module.contract_hash()[0])
                site.write_text('@MangaSourceParser("FIXTURE") class Fixture')
                api.write_text('interface MangaParser { fun extra(): String }')
                self.assertNotEqual(initial,module.contract_hash()[0])
            finally: module.ROOT = old

    def test_android_platform_gate_rejects_post_floor_calls(self):
        with tempfile.TemporaryDirectory() as temp:
            api=Path(temp)/'api.xml'
            api.write_text('<api><class name="java/test/Api" since="1"><method name="old()V"/><method name="new()V" since="27"/></class></api>')
            entry=dict(name=module.PACKAGE+'site/Fixture',refs=[(10,'java/test/Api','new','()V')])
            with self.assertRaises(AssertionError): module.check_platform([entry],api)
            entry['refs']=[(10,'java/test/Api','old','()V')]
            module.check_platform([entry],api)

    def test_inherited_host_default_requires_an_explicit_implementation(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            library=root/'lib/External.java';library.parent.mkdir()
            library.write_text('package lib; public interface External { default int value() { return 1; } }')
            base=root/'org/koitharu/kotatsu/parsers/site/Base.java';base.parent.mkdir(parents=True)
            base.write_text('package org.koitharu.kotatsu.parsers.site; public abstract class Base implements lib.External {}')
            child=base.with_name('Child.java');child.write_text('package org.koitharu.kotatsu.parsers.site; public class Child extends Base {}')
            def compile_and_check():
                subprocess.run(['javac','-d',str(root/'classes'),str(library),str(base),str(child)],check=True,capture_output=True)
                classes=[module.class_info(p.read_bytes()) for p in (root/'classes').rglob('*.class')]
                with zipfile.ZipFile(root/'library.jar','w') as jar: jar.write(root/'classes/lib/External.class','lib/External.class')
                module.check_host_interfaces(classes,str(root/'library.jar'))
            with self.assertRaisesRegex(AssertionError,'must declare host defaults'): compile_and_check()
            classes=[module.class_info(p.read_bytes()) for p in (root/'classes').rglob('*.class')]
            module.check_host_interfaces(classes,str(root/'library.jar'),native_defaults=True)
            child.write_text('package org.koitharu.kotatsu.parsers.site; public class Child extends Base { public int value() { return 2; } }')
            compile_and_check()


if __name__=='__main__': unittest.main()
