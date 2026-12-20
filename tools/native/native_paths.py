#!/usr/bin/env python3
"""Offline FFmpeg ELF/ZIP path audit. Default is read-only; --patch is explicit.

Only private, pre-existing DT_RUNPATH strings of the reviewed Termux forms may
change. Never recompiles, injects a dynamic tag, prunes members or executes Android.
Python 3.9+ standard library only.
"""
import argparse
import collections
import copy
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import posixpath
import stat
import struct
import sys
import tempfile
import zipfile

ABIS = {'arm64-v8a': (64, 183), 'armeabi-v7a': (32, 40), 'x86': (32, 3), 'x86_64': (64, 62)}
SYSTEM = {'libandroid.so', 'libc.so', 'libdl.so', 'liblog.so', 'libm.so', 'libmediandk.so', 'libvulkan.so'}
TERMUX = '/data/data/com.termux/files/usr/lib'
REPLACEMENTS = {TERMUX: '$ORIGIN', ':'.join([TERMUX]*2): '$ORIGIN',
                ':'.join([TERMUX]*3): '$ORIGIN', TERMUX+'/pulseaudio:'+TERMUX: '$ORIGIN/pulseaudio:$ORIGIN'}
STRING_TAGS = {1, 14, 15, 29, 0x7fffffff, 0x7ffffffd, 0x6ffffefb, 0x6ffffefc, 0x6ffffefa}


def digest(data):
    return hashlib.sha256(data).hexdigest()


class AuditError(ValueError):
    pass


class ELF:
    """Bounded ELF program/section/dynamic/string reference parser, not a loader."""
    def __init__(self, data):
        self.data = data
        if len(data) < 16 or data[:4] != b'\x7fELF' or data[4] not in (1, 2) or data[5] not in (1, 2):
            raise AuditError('unsupported ELF identification')
        self.bits = 32 if data[4] == 1 else 64
        self.endian = '<' if data[5] == 1 else '>'
        fmt = 'HHIQQQIHHHHHH' if self.bits == 64 else 'HHIIIIIHHHHHH'
        h = self.unpack(fmt, 16)
        self.type, self.machine, version, self.entry, pho, sho, flags, ehs, phes, phn, shes, shn, shstr = h
        if version != 1 or phn == 0xffff or (sho and not shn):
            raise AuditError('unsupported extended/invalid ELF header')
        pfmt = 'IIQQQQQQ' if self.bits == 64 else 'IIIIIIII'
        if phn and phes < struct.calcsize(self.endian+pfmt):
            raise AuditError('invalid program header size')
        self.segments = []
        for i in range(phn):
            p = self.unpack(pfmt, pho+i*phes)
            if self.bits == 64:
                t, f, o, v, physical, size, memsize, align = p
            else:
                t, o, v, physical, size, memsize, f, align = p
            self.bounds(o, size)
            self.segments.append((t, o, v, size, memsize, f, align))
        sfmt = 'IIQQQQIIQQ' if self.bits == 64 else 'IIIIIIIIII'
        if shn and shes < struct.calcsize(self.endian+sfmt):
            raise AuditError('invalid section header size')
        self.sections = [self.unpack(sfmt, sho+i*shes) for i in range(shn)]
        for s in self.sections:
            if s[1] != 8:  # SHT_NOBITS has no file data
                self.bounds(s[4], s[5])
        self.dynamic = []
        step = 16 if self.bits == 64 else 8
        for t, o, v, size, ms, f, a in self.segments:
            if t == 2:
                terminated = False
                for q in range(o, o+size-step+1, step):
                    tag, value = self.unpack('qQ' if self.bits == 64 else 'iI', q)
                    if not tag:
                        terminated = True
                        break
                    self.dynamic.append((tag, value))
                if not terminated:
                    raise AuditError('unterminated PT_DYNAMIC')
        tags = collections.defaultdict(list)
        for tag, value in self.dynamic:
            tags[tag].append(value)
        self.tags = tags
        self.refs = []
        self.strings = collections.defaultdict(list)
        self.dynstr = None
        self.unknown_string_sections = []
        if self.dynamic:
            if len(tags[5]) != 1 or len(tags[10]) != 1:
                raise AuditError('missing/ambiguous DT_STRTAB/DT_STRSZ')
            self.dynstr = (self.virtual_offset(tags[5][0], tags[10][0]), tags[10][0])
            for tag, value in self.dynamic:
                if tag in STRING_TAGS:
                    text, start, end = self.string(value)
                    self.refs.append((start, end, 'dynamic:'+str(tag)))
                    self.strings[tag].append((text, start, end))
            self.section_string_refs()
        self.interpreter = []
        for t, o, v, size, ms, f, a in self.segments:
            if t == 3:
                end = data.find(b'\0', o, o+size)
                if end < 0:
                    raise AuditError('unterminated PT_INTERP')
                self.interpreter.append(data[o:end].decode('utf-8', 'strict'))

    def bounds(self, offset, size):
        if offset < 0 or size < 0 or offset+size > len(self.data):
            raise AuditError('ELF range outside file')

    def unpack(self, fmt, offset):
        self.bounds(offset, struct.calcsize(self.endian+fmt))
        return struct.unpack_from(self.endian+fmt, self.data, offset)

    def virtual_offset(self, address, size):
        mappings = [o+address-v for t, o, v, fs, ms, f, a in self.segments
                    if t == 1 and v <= address and address+size <= v+fs]
        if len(set(mappings)) != 1:
            raise AuditError('unmapped/ambiguous virtual string table')
        return mappings[0]

    def string(self, index):
        base, size = self.dynstr
        if not 0 <= index < size:
            raise AuditError('dynamic string index outside DT_STRSZ')
        start = base+index
        end = self.data.find(b'\0', start, base+size)
        if end < 0:
            raise AuditError('unterminated dynamic string')
        return self.data[start:end].decode('utf-8', 'strict'), start, end+1

    def add_ref(self, index, kind):
        text, start, end = self.string(index)
        self.refs.append((start, end, kind))

    def section_string_refs(self):
        indexes = {i for i, s in enumerate(self.sections) if s[1] == 3 and (s[4], s[5]) == self.dynstr}
        if len(indexes) != 1:
            # No sections may be valid for loading, but not enough proof for patching.
            self.unknown_string_sections.append('missing/ambiguous dynstr section')
            return
        index = next(iter(indexes))
        for s in self.sections:
            typ, offset, size, link, entsize = s[1], s[4], s[5], s[6], s[9]
            if link != index:
                continue
            if typ in (2, 11):  # SYMTAB / DYNSYM st_name, including suffix sharing
                expected = 24 if self.bits == 64 else 16
                if entsize != expected or size % entsize:
                    raise AuditError('unsupported symbol table layout')
                for q in range(offset, offset+size, entsize):
                    self.add_ref(self.unpack('I', q)[0], 'symbol')
            elif typ == 6:  # SHT_DYNAMIC refs were captured from PT_DYNAMIC
                if not any(t == 2 and o == offset and fs == size for t, o, v, fs, ms, f, a in self.segments):
                    raise AuditError('section/program dynamic table mismatch')
            elif typ in (0x6ffffffd, 0x6ffffffe):
                self.version_refs(typ, offset, size)
            else:
                self.unknown_string_sections.append(hex(typ))

    def version_refs(self, typ, offset, size):
        end = offset+size
        q = offset
        seen = set()
        while q < end:
            if q in seen:
                raise AuditError('cyclic GNU version records')
            seen.add(q)
            if typ == 0x6ffffffe:  # Elf_Verneed and Vernaux
                version, count, filename, aux, following = self.unpack('HHIII', q)
                self.add_ref(filename, 'version-file')
                aux_size = 16
            else:  # Elf_Verdef and Verdaux
                version, flags, ndx, count, hashvalue, aux, following = self.unpack('HHHHIII', q)
                aux_size = 8
            if version != 1:
                raise AuditError('unsupported GNU version record')
            a = q+aux
            aux_seen = set()
            for i in range(count):
                if a in aux_seen or not q <= a or a+aux_size > end:
                    raise AuditError('invalid GNU version auxiliary range')
                aux_seen.add(a)
                if typ == 0x6ffffffe:
                    hv, flags, other, name, nxt = self.unpack('IHHII', a)
                else:
                    name, nxt = self.unpack('II', a)
                self.add_ref(name, 'version-name')
                if i+1 < count and not nxt:
                    raise AuditError('truncated GNU version auxiliary chain')
                a += nxt
            if not following:
                break
            if following < (16 if typ == 0x6ffffffe else 20) or q+following >= end:
                raise AuditError('invalid GNU version next offset')
            q += following

    def values(self, tag):
        return [s[0] for s in self.strings[tag]]

    def summary(self):
        return {'bits': self.bits, 'machine': self.machine, 'type': self.type,
                'interpreter': self.interpreter, 'needed': self.values(1), 'soname': self.values(14),
                'rpath': self.values(15), 'runpath': self.values(29),
                'bytes': len(self.data), 'sha256': digest(self.data)}

    def patch(self):
        """Returns data/evidence. Unknown or overlapping paths fail closed."""
        if self.values(15):
            raise AuditError('DT_RPATH not in reviewed patch scope')
        entries = self.strings[29]
        if not entries:
            return self.data, None
        if len(entries) != 1:
            raise AuditError('multiple DT_RUNPATH entries')
        old, start, end = entries[0]
        if old in REPLACEMENTS.values():
            return self.data, None
        if old not in REPLACEMENTS:
            raise AuditError('unreviewed DT_RUNPATH: '+old)
        if self.unknown_string_sections:
            raise AuditError('unproven string references: '+repr(self.unknown_string_sections))
        for s, e, kind in self.refs:
            if kind != 'dynamic:29' and s < end and start < e:
                raise AuditError('DT_RUNPATH overlaps '+kind)
        new = REPLACEMENTS[old]
        encoded = new.encode('ascii')+b'\0'
        if len(encoded) > end-start:
            raise AuditError('replacement needs more space')
        after = self.data[:start]+encoded.ljust(end-start, b'\0')+self.data[end:]
        parsed = ELF(after)
        before_meta = self.summary()
        after_meta = parsed.summary()
        for key in before_meta:
            if key not in ('runpath', 'sha256') and before_meta[key] != after_meta[key]:
                raise AuditError('ELF metadata regression: '+key)
        if parsed.values(29) != [new] or self.data[:start] != after[:start] or self.data[end:] != after[end:]:
            raise AuditError('unvalidated byte modification')
        masked_before = self.data[:start]+b'\0'*(end-start)+self.data[end:]
        masked_after = after[:start]+b'\0'*(end-start)+after[end:]
        if digest(masked_before) != digest(masked_after):
            raise AuditError('untouched byte hash mismatch')
        evidence = {'offset': start, 'span_bytes': end-start, 'old': old, 'new': new,
                    'before_sha256': digest(self.data), 'after_sha256': digest(after),
                    'untouched_sha256': digest(masked_after), 'needed_unchanged': True,
                    'soname_unchanged': True, 'bytes_unchanged_outside_span': True}
        return after, evidence


def safe_member(name):
    return bool(name) and '\\' not in name and '\0' not in name and ':' not in name and not name.startswith('/') and all(p not in ('', '.', '..') for p in name.rstrip('/').split('/'))


def resolve(name, members, links):
    seen = set()
    while name in links:
        if name in seen:
            return None, 'cycle'
        seen.add(name)
        target = links[name]
        if not target or target.startswith('/') or '\\' in target or ':' in target or '\0' in target:
            return None, 'unsafe link target'
        name = posixpath.normpath(posixpath.join(posixpath.dirname(name), target))
        if name == '..' or name.startswith('../'):
            return None, 'link escapes payload'
    return (name, None) if name in members else (None, 'missing '+name)


def inspect_abi(base, abi, prepare_patch=False):
    nodes = {}
    replacements = {}
    evidence = {}
    for name in ('libffmpeg.so', 'libffprobe.so'):
        data = (base/name).read_bytes()
        e = ELF(data)
        nodes[name] = e.summary()
        patched, ev = e.patch()
        if ev:
            evidence[name] = ev
            if prepare_patch:
                replacements[name] = patched
    zip_path = base/'libffmpeg.zip.so'
    links = {}
    members = {}
    zip_patches = {}
    with zipfile.ZipFile(zip_path) as z:
        for info in z.infolist():
            name = info.filename
            if name in members or not safe_member(name):
                raise AuditError('unsafe/duplicate ZIP member: '+name)
            members[name] = info
            mode = info.external_attr >> 16
            if stat.S_ISLNK(mode):
                links[name] = z.read(info).decode('utf-8', 'strict')
            elif not info.is_dir():
                with z.open(info) as f:
                    magic = f.read(4)
                if magic == b'\x7fELF':
                    data = z.read(info)
                    e = ELF(data)
                    nodes[name] = e.summary()
                    patched, ev = e.patch()
                    if ev:
                        evidence[name] = ev
                        if prepare_patch:
                            zip_patches[name] = patched
    providers = {}
    for name in members:
        if posixpath.dirname(name) == 'usr/lib':
            target, error = resolve(name, members, links)
            if target in nodes:
                providers[posixpath.basename(name)] = target
    graph = {}
    all_missing = collections.defaultdict(list)
    absolute = {}
    mismatches = []
    soname_aliases = []
    soname_issues = []
    for name, e in nodes.items():
        if (e['bits'], e['machine']) != ABIS[abi]:
            mismatches.append(name)
        graph[name] = []
        for needed in e['needed']:
            if '/' in needed:
                absolute.setdefault(name, []).append(needed)
            target = providers.get(needed)
            graph[name].append([needed, target])
            if not target and needed not in SYSTEM:
                all_missing[needed].append(name)
        for soname in e['soname']:
            if PurePosixPath(name).name != soname:
                soname_aliases.append({'member': name, 'soname': soname, 'resolved_to': providers.get(soname)})
            if providers.get(soname) != name:
                soname_issues.append({'member': name, 'soname': soname, 'resolved_to': providers.get(soname)})
    reached = set()
    queue = ['libffmpeg.so', 'libffprobe.so']
    startup_missing = collections.defaultdict(list)
    startup_system = collections.defaultdict(list)
    while queue:
        name = queue.pop()
        if name in reached:
            continue
        reached.add(name)
        for needed, target in graph[name]:
            if target:
                queue.append(target)
            elif needed in SYSTEM:
                startup_system[needed].append(name)
            else:
                startup_missing[needed].append(name)
    dangling = []
    unsafe = []
    for name, target in links.items():
        resolved, error = resolve(name, members, links)
        if error:
            item = {'member': name, 'target': target, 'error': error,
                    'startup_required': any(PurePosixPath(name).name == d for n in reached for d in nodes[n]['needed'])}
            dangling.append(item)
            if not error.startswith('missing '):
                unsafe.append(item)
    counts = collections.Counter(tuple(e['runpath']) for e in nodes.values())
    report = {'abi': abi, 'elf_count': len(nodes), 'archive_elf_count': len(nodes)-2,
              'archive_members': len(members), 'symlink_count': len(links),
              'zip_sha256': digest(zip_path.read_bytes()), 'runpath_groups': [{'runpath':list(k), 'count':v} for k,v in sorted(counts.items())],
              'rpath_members': [n for n,e in nodes.items() if e['rpath']], 'patch_required': len(evidence),
              'absolute_needed': absolute, 'abi_mismatches': mismatches, 'soname_aliases': soname_aliases,
              'soname_issues': soname_issues, 'dangling_links': dangling, 'unsafe_links': unsafe,
              'startup_reachable': sorted(reached), 'startup_graph_sha256': digest(json.dumps({n:graph[n] for n in sorted(reached)}, sort_keys=True).encode()),
              'all_graph_sha256': digest(json.dumps(graph, sort_keys=True).encode()),
              'startup_missing': dict(sorted(startup_missing.items())), 'startup_system': dict(sorted(startup_system.items())),
              'all_missing_non_system': dict(sorted(all_missing.items())), 'elfs': nodes, 'patch_evidence': evidence}
    return report, replacements, zip_patches


def zip_metadata(info):
    return {k:getattr(info,k) for k in ('filename','date_time','compress_type','comment','extra','create_system','create_version','extract_version','internal_attr','external_attr')}


def repack_zip(source, patches, destination):
    """Keep every member/link and its uncompressed bytes except approved spans."""
    with zipfile.ZipFile(source) as old, zipfile.ZipFile(destination, 'w') as new:
        new.comment = old.comment
        for info in old.infolist():
            data = patches.get(info.filename)
            if data is None:
                data = old.read(info)
            new.writestr(copy.copy(info), data)
    with zipfile.ZipFile(source) as old, zipfile.ZipFile(destination) as new:
        if old.comment != new.comment or old.namelist() != new.namelist():
            raise AuditError('ZIP member/order/comment regression')
        for a, b in zip(old.infolist(), new.infolist()):
            if zip_metadata(a) != zip_metadata(b):
                raise AuditError('ZIP metadata regression: '+a.filename)
            before, after = old.read(a), new.read(b)
            expected = patches.get(a.filename, before)
            if after != expected:
                raise AuditError('ZIP payload regression: '+a.filename)


def stage_file(path, data=None, zip_patches=None):
    fd, name = tempfile.mkstemp(prefix=path.name+'.native-paths-', dir=path.parent)
    os.close(fd)
    staged = Path(name)
    try:
        if zip_patches is not None:
            repack_zip(path, zip_patches, staged)
        else:
            staged.write_bytes(data)
        os.chmod(staged, stat.S_IMODE(path.stat().st_mode))
        return staged
    except BaseException:
        staged.unlink(missing_ok=True)
        raise


def patch_all(root):
    """Preflight every ABI before staging; replace only verified completed files."""
    planned = []
    before = []
    staged = []
    allowlist = json.loads(Path(__file__).with_name('known_optional.json').read_text(encoding='utf-8'))
    try:
        for abi in ABIS:
            base = root/abi
            report, exes, zp = inspect_abi(base, abi, True)
            if report['startup_missing'] or report['absolute_needed'] or report['abi_mismatches'] or report['unsafe_links'] or unexpected_optional(report, allowlist):
                raise AuditError('critical preflight issue: '+abi)
            before.append(report)
            for name, data in exes.items():
                planned.append((base/name, data, None, report['elfs'][name]['sha256']))
            if zp:
                planned.append((base/'libffmpeg.zip.so', None, zp, report['zip_sha256']))
        for path, data, zp, expected in planned:
            if digest(path.read_bytes()) != expected:
                raise AuditError('source changed during preflight: '+str(path))
            staged.append((path, stage_file(path, data, zp)))
        # Check every source again before the first replace to avoid concurrent-edit loss.
        for path, data, zp, expected in planned:
            if digest(path.read_bytes()) != expected:
                raise AuditError('source changed during staging: '+str(path))
        # All files are staged and individually verified before the first replace.
        for path, temporary in staged:
            os.replace(temporary, path)
        after = [inspect_abi(root/abi, abi)[0] for abi in ABIS]
        for a,b in zip(before,after):
            for key in ('all_graph_sha256','startup_graph_sha256','startup_reachable','startup_system','startup_missing','all_missing_non_system','soname_issues','dangling_links','archive_members','symlink_count','elf_count'):
                if a[key] != b[key]:
                    raise AuditError('dependency/package regression: '+a['abi']+' '+key)
            if b['patch_required']:
                raise AuditError('patch not idempotent: '+b['abi'])
            b['patch_evidence'] = a['patch_evidence']
            b['patched_elf_count'] = len(a['patch_evidence'])
            b['startup_and_all_dependency_graphs_unchanged'] = True
            b['idempotent_preflight'] = True
            b['before_zip_sha256'] = a['zip_sha256']
        return after
    finally:
        for path, temporary in staged:
            temporary.unlink(missing_ok=True)


def unexpected_optional(report, allowlist):
    """Scope exemptions to exact dependency users and contained dangling targets."""
    unexpected = []
    for dependency, users in report['all_missing_non_system'].items():
        allowed_users = allowlist['missing_needed'].get(dependency, [])
        for user in users:
            if user not in allowed_users or user in report['startup_reachable']:
                unexpected.append({'kind':'needed', 'dependency':dependency, 'member':user})
    allowed_links = dict(allowlist['dangling_links'])
    allowed_links['usr/lib/libperl.so'] = allowlist['perl_targets'][report['abi']]
    for link in report['dangling_links']:
        expected_target = allowed_links.get(link['member'])
        expected_error = 'missing '+posixpath.normpath(posixpath.join(posixpath.dirname(link['member']), link['target']))
        if link['target'] != expected_target or link['startup_required'] or link['error'] != expected_error:
            unexpected.append({'kind':'link', **link})
    for issue in report['soname_issues']:
        unexpected.append({'kind':'soname', **issue})
    return unexpected


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[2]/'ffmpeg/src/main/jniLibs')
    parser.add_argument('--patch', action='store_true', help='explicitly rewrite reviewed DT_RUNPATH strings in all ABIs')
    parser.add_argument('--report', type=Path, help='write full JSON evidence to this explicit output path')
    parser.add_argument('--strict-all-deps', action='store_true', help='also fail known optional missing dependencies/dangling aliases')
    args = parser.parse_args(argv)
    try:
        if args.report and (args.report.resolve() == args.root.resolve() or args.root.resolve() in args.report.resolve().parents):
            raise AuditError('--report must be outside native input directory')
        reports = patch_all(args.root) if args.patch else [inspect_abi(args.root/abi, abi)[0] for abi in ABIS]
        allowlist = json.loads(Path(__file__).with_name('known_optional.json').read_text(encoding='utf-8'))
        for report in reports:
            report['unexpected_optional_issues'] = unexpected_optional(report, allowlist)
        result = {'schema':1, 'mode':'patch' if args.patch else 'read-only-check',
                  'limitations':['Static Android ELF audit only; no host execution or device runtime validation.',
                                 'Executable $ORIGIN is supplemental: computed LD_LIBRARY_PATH must locate extracted noBackupFiles payload.',
                                 'Optional unresolved dependencies are reported, never silently pruned or replaced.'], 'abis':reports}
        if args.report:
            args.report.parent.mkdir(parents=True, exist_ok=True)
            args.report.write_text(json.dumps(result, indent=2, sort_keys=True)+'\n', encoding='utf-8')
        for report in reports:
            print(json.dumps({k:report[k] for k in ('abi','elf_count','archive_elf_count','archive_members','symlink_count','runpath_groups','patch_required','absolute_needed','abi_mismatches','soname_issues','startup_missing','all_missing_non_system','unexpected_optional_issues')}, sort_keys=True))
            print('  startup reachable: %d; dangling aliases: %d; SONAME filename aliases: %d' % (len(report['startup_reachable']),len(report['dangling_links']),len(report['soname_aliases'])))
        critical = any(r['patch_required'] or r['rpath_members'] or r['absolute_needed'] or r['abi_mismatches'] or r['startup_missing'] or r['unsafe_links'] or r['unexpected_optional_issues'] for r in reports)
        optional = any(r['all_missing_non_system'] or r['dangling_links'] or r['soname_issues'] for r in reports)
        return 1 if critical or (args.strict_all_deps and optional) else 0
    except (AuditError, OSError, zipfile.BadZipFile, UnicodeError, struct.error) as error:
        print('native-paths audit failed: '+str(error), file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main())
