"""Standard-library unit tests. Never executes the packaged Android binaries."""
import contextlib
import io
import json
from pathlib import Path
import stat
import struct
import tempfile
import unittest
from unittest import mock
import zipfile

import native_paths as n
import verify_payload as v
import startup_providers as s


def fixture(bits=64, endian='<', runpath=n.TERMUX, needed_overlap=False, symbol_overlap=False,
            tag=29, unknown_section=False, no_sections=False):
    data = bytearray(2048)
    data[:16] = b'\x7fELF'+bytes([2 if bits==64 else 1, 1 if endian=='<' else 2, 1])+bytes(9)
    phoff, stroff, dynoff, symoff, shoff = 64, 512, 768, 1024, 1280
    strings = b'\0'+runpath.encode()+b'\0libc.so\0libfixture.so\0'
    data[stroff:stroff+len(strings)] = strings
    needed = 2 if needed_overlap else 2+len(runpath.encode())
    soname = 10+len(runpath.encode())
    step = 16 if bits==64 else 8
    dynamic = [(5,stroff),(10,len(strings)),(tag,1),(1,needed),(14,soname),(0,0)]
    phsize = 56 if bits==64 else 32
    shsize = 64 if bits==64 else 40
    header = (3,183 if bits==64 else 40,1,0,phoff,0 if no_sections else shoff,0,64 if bits==64 else 52,phsize,2,shsize,0 if no_sections else 4,0)
    struct.pack_into(endian+('HHIQQQIHHHHHH' if bits==64 else 'HHIIIIIHHHHHH'),data,16,*header)
    if bits==64:
        struct.pack_into(endian+'IIQQQQQQ',data,phoff,1,5,0,0,0,len(data),len(data),4096)
        struct.pack_into(endian+'IIQQQQQQ',data,phoff+phsize,2,6,dynoff,dynoff,0,len(dynamic)*step,len(dynamic)*step,8)
    else:
        struct.pack_into(endian+'IIIIIIII',data,phoff,1,0,0,0,len(data),len(data),5,4096)
        struct.pack_into(endian+'IIIIIIII',data,phoff+phsize,2,dynoff,dynoff,0,len(dynamic)*step,len(dynamic)*step,6,4)
    for i,(tag,value) in enumerate(dynamic):
        struct.pack_into(endian+('qQ' if bits==64 else 'iI'),data,dynoff+i*step,tag,value)
    symsize = 24 if bits==64 else 16
    struct.pack_into(endian+'I',data,symoff,3 if symbol_overlap else 0)
    sections = [(0,0,0,0,0,0,0,0,0,0),
                (0,3,0,stroff,stroff,len(strings),0,0,1,0),
                (0,0x1234 if unknown_section else 11,0,symoff,symoff,symsize,1,0,8,symsize),
                (0,6,0,dynoff,dynoff,len(dynamic)*step,1,0,8,step)]
    for i,s in enumerate(sections):
        struct.pack_into(endian+('IIQQQQIIQQ' if bits==64 else 'IIIIIIIIII'),data,shoff+i*shsize,*s)
    return bytes(data)


class PatchTests(unittest.TestCase):
    def test_both_classes_both_endian_exact_private_span(self):
        for bits in (32,64):
            for endian in ('<','>'):
                with self.subTest(bits=bits,endian=endian):
                    original = fixture(bits,endian)
                    e = n.ELF(original)
                    after, evidence = e.patch()
                    self.assertEqual(n.ELF(after).values(29), ['$ORIGIN'])
                    self.assertEqual(n.ELF(after).values(1), ['libc.so'])
                    self.assertEqual(n.ELF(after).values(14), ['libfixture.so'])
                    a,b = evidence['offset'], evidence['offset']+evidence['span_bytes']
                    self.assertEqual(original[:a],after[:a])
                    self.assertEqual(original[b:],after[b:])
                    self.assertEqual(len(original),len(after))
                    masked = after[:a]+b'\0'*(b-a)+after[b:]
                    self.assertEqual(n.digest(masked), evidence['untouched_sha256'])
                    self.assertEqual(n.ELF(after).patch(),(after,None))

    def test_all_reviewed_forms(self):
        for old,new in n.REPLACEMENTS.items():
            with self.subTest(old=old):
                after,ev = n.ELF(fixture(runpath=old)).patch()
                self.assertEqual(n.ELF(after).values(29),[new])
                self.assertEqual(ev['old'],old)
                self.assertEqual(ev['new'],new)

    def test_needed_overlap_refused(self):
        with self.assertRaisesRegex(n.AuditError,'overlaps dynamic:1'):
            n.ELF(fixture(needed_overlap=True)).patch()

    def test_symbol_suffix_overlap_refused(self):
        with self.assertRaisesRegex(n.AuditError,'overlaps symbol'):
            n.ELF(fixture(symbol_overlap=True)).patch()

    def test_unreviewed_path_refused(self):
        with self.assertRaisesRegex(n.AuditError,'unreviewed'):
            n.ELF(fixture(runpath='/vendor/lib')).patch()

    def test_rpath_refused(self):
        with self.assertRaisesRegex(n.AuditError,'DT_RPATH'):
            n.ELF(fixture(tag=15)).patch()

    def test_unknown_string_section_refused(self):
        with self.assertRaisesRegex(n.AuditError,'unproven'):
            n.ELF(fixture(unknown_section=True)).patch()

    def test_sectionless_patch_refused(self):
        with self.assertRaisesRegex(n.AuditError,'unproven'):
            n.ELF(fixture(no_sections=True)).patch()

    def test_absent_runpath_not_injected(self):
        e = n.ELF(fixture(tag=30))
        self.assertEqual(e.patch(),(e.data,None))
        self.assertEqual(e.values(29),[])

    def test_truncation_refused(self):
        for length in (0,15,63,513,1500):
            with self.subTest(length=length),self.assertRaises(n.AuditError):
                n.ELF(fixture()[:length])

    def test_dynamic_string_bound_refused(self):
        data = bytearray(fixture())
        struct.pack_into('<Q',data,768+3*16+8,999999)
        with self.assertRaisesRegex(n.AuditError,'outside DT_STRSZ'):
            n.ELF(bytes(data))

    def test_multiple_runpath_refused(self):
        data = bytearray(fixture())
        struct.pack_into('<qQ',data,768+4*16,29,1)
        with self.assertRaisesRegex(n.AuditError,'multiple'):
            n.ELF(bytes(data)).patch()


class PeerCollisionTests(unittest.TestCase):
    def test_exact_required_peer_identity_and_runpath_report(self):
        with tempfile.TemporaryDirectory() as directory:
            peer = Path(directory)/'peer.aar'
            original = fixture()
            current,proof = n.ELF(original).patch()
            payload = io.BytesIO()
            with zipfile.ZipFile(payload,'w') as z:
                z.writestr('usr/lib/libfixture.so',original)
                z.writestr('usr/lib/unrelated.so',b'irrelevant-preserved')
            with zipfile.ZipFile(peer,'w') as z:
                z.writestr('jni/arm64-v8a/libpeer.zip.so',payload.getvalue())
            result = s.peer_collisions(peer,'arm64-v8a',{'libfixture.so'}, {'libfixture.so':'usr/lib/libfixture.so'}, {'usr/lib/libfixture.so':n.ELF(current).summary()})
            self.assertEqual(len(result),1)
            self.assertTrue(result[0]['required_needed'])
            self.assertTrue(result[0]['soname_equal'])
            self.assertTrue(result[0]['abi_equal'])
            self.assertEqual(result[0]['runpath'],[n.TERMUX])
            self.assertNotEqual(result[0]['sha256'],result[0]['ffmpeg_sha256'])


class IntegrationSafetyTests(unittest.TestCase):
    def test_original_comparison_detects_changed_nonrunpath_byte(self):
        original = fixture()
        after,proof = n.ELF(original).patch()
        self.assertTrue(v.verify_elf(original,after,proof))
        corrupted = after[:-1]+bytes([after[-1]^1])
        with self.assertRaisesRegex(n.AuditError,'outside'):
            v.verify_elf(original,corrupted,proof)

    def test_original_comparison_detects_tampered_evidence(self):
        original = fixture()
        after,proof = n.ELF(original).patch()
        proof['untouched_sha256'] = '0'*64
        with self.assertRaisesRegex(n.AuditError,'evidence'):
            v.verify_elf(original,after,proof)

    def test_report_cannot_overwrite_native_inputs(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)/'inputs'
            with contextlib.redirect_stderr(io.StringIO()):
                status = n.main(['--root',str(path),'--report',str(path/'binary.so')])
            self.assertEqual(status,2)
            self.assertFalse(path.exists())

    def test_all_abi_preflight_before_first_stage(self):
        first = {'startup_missing':{},'absolute_needed':{},'abi_mismatches':[], 'unsafe_links':[],
                 'abi':'arm64-v8a','all_missing_non_system':{},'startup_reachable':[], 'dangling_links':[],
                 'soname_issues':[], 'elfs':{'libffmpeg.so':{'sha256':n.digest(b'original')}}, 'zip_sha256':'unused'}
        with mock.patch.object(n,'inspect_abi',side_effect=[(first,{'libffmpeg.so':b'patched'},{}),n.AuditError('later ABI fails')]),mock.patch.object(n,'stage_file') as stage:
            with self.assertRaisesRegex(n.AuditError,'later ABI'):
                n.patch_all(Path('unused'))
            stage.assert_not_called()

    def test_concurrent_source_change_refused_before_stage(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            reports = []
            for abi in n.ABIS:
                (root/abi).mkdir()
                (root/abi/'libffmpeg.so').write_bytes(b'concurrently changed')
                report = {'startup_missing':{},'absolute_needed':{},'abi_mismatches':[], 'unsafe_links':[],
                          'abi':abi,'all_missing_non_system':{},'startup_reachable':[], 'dangling_links':[],
                          'soname_issues':[], 'elfs':{'libffmpeg.so':{'sha256':n.digest(b'original')}}, 'zip_sha256':'unused'}
                reports.append((report,{'libffmpeg.so':b'patched'},{}))
            with mock.patch.object(n,'inspect_abi',side_effect=reports),mock.patch.object(n,'stage_file') as stage:
                with self.assertRaisesRegex(n.AuditError,'source changed'):
                    n.patch_all(root)
                stage.assert_not_called()


class AllowlistTests(unittest.TestCase):
    def setUp(self):
        self.allow = json.loads(Path(n.__file__).with_name('known_optional.json').read_text())
        self.report = {'abi':'arm64-v8a', 'all_missing_non_system':{'libuuid.so':['usr/lib/libfdisk.so']},
                       'startup_reachable':['libffmpeg.so','libffprobe.so'], 'dangling_links':[], 'soname_issues':[]}

    def test_only_exact_legacy_optional_user_allowed(self):
        self.assertEqual(n.unexpected_optional(self.report,self.allow),[])
        self.report['all_missing_non_system']['libuuid.so'].append('usr/lib/new.so')
        self.assertTrue(n.unexpected_optional(self.report,self.allow))

    def test_allowlisted_dependency_cannot_become_startup(self):
        self.report['startup_reachable'].append('usr/lib/libfdisk.so')
        self.assertTrue(n.unexpected_optional(self.report,self.allow))

    def test_exact_link_target_only(self):
        self.report['dangling_links'] = [{'member':'usr/lib/libperl.so', 'target':self.allow['perl_targets']['arm64-v8a'],
            'error':'missing usr/lib/'+self.allow['perl_targets']['arm64-v8a'], 'startup_required':False}]
        self.assertEqual(n.unexpected_optional(self.report,self.allow),[])
        self.report['dangling_links'][0]['target'] = 'perl5/different/CORE/libperl.so'
        self.assertTrue(n.unexpected_optional(self.report,self.allow))

    def test_startup_required_orphan_never_allowed(self):
        self.report['dangling_links'] = [{'member':'usr/lib/libpulsecommon-17.0.so',
            'target':'pulseaudio/libpulsecommon-17.0.so', 'error':'missing usr/lib/pulseaudio/libpulsecommon-17.0.so', 'startup_required':True}]
        self.assertTrue(n.unexpected_optional(self.report,self.allow))

    def test_new_soname_mismatch_never_allowed(self):
        self.report['soname_issues'] = [{'member':'usr/lib/new.so', 'soname':'wrong.so', 'resolved_to':None}]
        self.assertTrue(n.unexpected_optional(self.report,self.allow))


class ArchiveTests(unittest.TestCase):
    def test_safe_paths(self):
        for path in ('usr/lib/lib.so','usr/lib/'):
            self.assertTrue(n.safe_member(path))
        for path in ('../x','/x','usr/../x','usr/./x','usr//x','C:/x','usr\\x','x\0'):
            self.assertFalse(n.safe_member(path),path)

    def test_contained_optional_dangling_preserved_as_diagnostic(self):
        target,error = n.resolve('usr/lib/libpulse.so',{}, {'usr/lib/libpulse.so':'pulseaudio/missing.so'})
        self.assertIsNone(target)
        self.assertEqual(error,'missing usr/lib/pulseaudio/missing.so')

    def test_link_chain_cycle_and_escape(self):
        names = {'usr/lib/real.so':None}
        links = {'usr/lib/a.so':'b.so','usr/lib/b.so':'real.so'}
        self.assertEqual(n.resolve('usr/lib/a.so',names,links),('usr/lib/real.so',None))
        self.assertEqual(n.resolve('usr/lib/a.so',names,{'usr/lib/a.so':'a.so'})[1],'cycle')
        self.assertEqual(n.resolve('usr/lib/a.so',names,{'usr/lib/a.so':'../../../outside'})[1],'link escapes payload')
        self.assertEqual(n.resolve('usr/lib/a.so',names,{'usr/lib/a.so':'/outside'})[1],'unsafe link target')

    def test_repack_preserves_all_members_links_metadata_and_is_reproducible(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            original = root/'original.zip'
            e = fixture()
            after,ev = n.ELF(e).patch()
            with zipfile.ZipFile(original,'w') as z:
                z.comment = b'archive comment'
                elf = zipfile.ZipInfo('usr/lib/libfixture.so',(2020,2,3,4,5,6))
                elf.create_system=3
                elf.external_attr=(stat.S_IFREG|0o755)<<16
                elf.compress_type=zipfile.ZIP_DEFLATED
                elf.comment=b'ELF comment'
                z.writestr(elf,e)
                symlink=zipfile.ZipInfo('usr/lib/orphan.so',(2020,2,3,4,5,6))
                symlink.create_system=3
                symlink.external_attr=(stat.S_IFLNK|0o777)<<16
                z.writestr(symlink,b'subdir/missing.so')
                z.writestr('usr/lib/readme',b'preserve this feature metadata')
            n.repack_zip(original,{'usr/lib/libfixture.so':after},root/'one.zip')
            n.repack_zip(original,{'usr/lib/libfixture.so':after},root/'two.zip')
            self.assertEqual((root/'one.zip').read_bytes(),(root/'two.zip').read_bytes())
            with zipfile.ZipFile(root/'one.zip') as z:
                self.assertEqual(z.namelist(),['usr/lib/libfixture.so','usr/lib/orphan.so','usr/lib/readme'])
                self.assertEqual(z.read('usr/lib/orphan.so'),b'subdir/missing.so')
                self.assertEqual(z.read('usr/lib/readme'),b'preserve this feature metadata')
                self.assertEqual(z.read('usr/lib/libfixture.so'),after)


if __name__ == '__main__':
    unittest.main()
