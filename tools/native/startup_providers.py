#!/usr/bin/env python3
"""Print exact startup authority names/aliases from retained full ELF evidence.

Read-only, static, all ABIs. This is a sanitizer scope, never a blanket *.so rule.
"""
import argparse
import io
import json
import posixpath
from pathlib import Path
import stat
import zipfile
import native_paths as n


def peer_collisions(aar_path, abi, required, aliases, own_elfs):
    found = []
    with zipfile.ZipFile(aar_path) as aar:
        payloads = [p for p in aar.namelist() if p.startswith('jni/'+abi+'/') and p.endswith('.zip.so')]
        for payload in payloads:
            with zipfile.ZipFile(io.BytesIO(aar.read(payload))) as z:
                members = {i.filename:i for i in z.infolist()}
                links = {name:z.read(i).decode('utf-8') for name,i in members.items() if stat.S_ISLNK(i.external_attr>>16)}
                for name in members:
                    filename = posixpath.basename(name)
                    if posixpath.dirname(name) != 'usr/lib' or filename not in aliases:
                        continue
                    target,error = n.resolve(name,members,links)
                    if error:
                        found.append({'filename':filename,'member':name,'error':error,'required_needed':filename in required})
                        continue
                    data = z.read(target)
                    if data[:4] != b'\x7fELF':
                        continue
                    elf = n.ELF(data)
                    own = own_elfs[aliases[filename]]
                    found.append({'filename':filename,'member':name,'resolved_member':target,'required_needed':filename in required,
                                  'sha256':n.digest(data),'runpath':elf.values(29),'rpath':elf.values(15),'soname':elf.values(14),
                                  'ffmpeg_member':aliases[filename],'ffmpeg_sha256':own['sha256'],'ffmpeg_soname':own['soname'],
                                  'soname_equal':elf.values(14)==own['soname'],'abi_equal':(elf.bits,elf.machine)==(own['bits'],own['machine'])})
    return found


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--peer-aar', action='append', type=Path, default=[], help='optional explicit Python/aria2 AAR to inspect read-only')
    parser.add_argument('--report', type=Path, help='optional static JSON output, outside native input directory')
    parser.add_argument('--summary', action='store_true', help='print counts/collisions only; retain full maps in explicit report')
    args = parser.parse_args()
    rows = []
    evidence = json.loads(Path(__file__).with_name('patch-evidence.json').read_text(encoding='utf-8'))
    root = Path(__file__).resolve().parents[2]/'ffmpeg/src/main/jniLibs'
    for report in evidence['abis']:
        abi = report['abi']
        critical = {name for name in report['startup_reachable'] if name.startswith('usr/lib/')}
        needed = {dep for name in report['startup_reachable'] for dep in report['elfs'][name]['needed'] if dep not in n.SYSTEM}
        providers = {}
        links = {}
        with zipfile.ZipFile(root/abi/'libffmpeg.zip.so') as z:
            members = {i.filename:i for i in z.infolist()}
            for target in critical:
                if target not in members or n.digest(z.read(target)) != report['elfs'][target]['sha256']:
                    raise n.AuditError('stale FF startup evidence: '+target)
            for name,i in members.items():
                if stat.S_ISLNK(i.external_attr>>16):
                    links[name] = z.read(i).decode('utf-8')
            for name in members:
                if str(Path(name).parent).replace('\\','/') != 'usr/lib':
                    continue
                target,error = n.resolve(name,members,links)
                if target in critical:
                    providers[Path(name).name] = target
        missing = sorted(needed-set(providers))
        if missing:
            raise n.AuditError('missing authoritative startup providers: '+repr(missing))
        row = {'abi':abi,'physical_provider_count':len(critical),'required_needed_count':len(needed),
                          'all_critical_alias_count':len(providers),
                          'required_needed':sorted(needed),'critical_physical_filenames':sorted(Path(p).name for p in critical),
                          'critical_filename_aliases':dict(sorted(providers.items())),
                          'system_shadow_aliases':['libcrypto.so','libssl.so','liblzma.so']}
        row['peer_collisions'] = {p.name:peer_collisions(p,abi,needed,providers,report['elfs']) for p in args.peer_aar}
        row['peer_aar_sha256'] = {p.name:n.digest(p.read_bytes()) for p in args.peer_aar}
        rows.append(row)
        if args.summary:
            print(json.dumps({'abi':abi,'physical':len(critical),'required':len(needed),'aliases':len(providers),
                'peers':{p:{'required_overlaps':[v['filename'] for v in vs if v['required_needed']],
                            'alias_overlaps':[v['filename'] for v in vs if not v['required_needed']],
                            'identity_mismatches':[v for v in vs if not v.get('soname_equal') or not v.get('abi_equal')]}
                         for p,vs in row['peer_collisions'].items()}},sort_keys=True))
        else:
            print(json.dumps(row,sort_keys=True))
    if args.report:
        if root.resolve() == args.report.resolve() or root.resolve() in args.report.resolve().parents:
            raise n.AuditError('report must be outside native inputs')
        args.report.write_text(json.dumps({'schema':1,'android_executed':False,'abis':rows},indent=2,sort_keys=True)+'\n',encoding='utf-8')


if __name__ == '__main__':
    main()
