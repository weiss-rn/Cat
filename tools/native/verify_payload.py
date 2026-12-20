#!/usr/bin/env python3
"""Compare current payload with explicit Git baseline; never executes Android ELF.

Read-only by default. --test-idempotence explicitly invokes the patcher again,
requiring already-correct inputs and proving all artifact hashes/mtimes unchanged.
"""
import argparse
import io
import json
from pathlib import Path
import subprocess
import sys
import zipfile

import native_paths as n


def verify_elf(before, after, claimed):
    parsed = n.ELF(before)
    expected, proof = parsed.patch()
    if after != expected:
        raise n.AuditError('ELF differs outside the reviewed RUNPATH correction')
    if proof != claimed:
        raise n.AuditError('recorded byte-mask evidence does not match original/current ELF')
    if n.ELF(after).patch() != (after, None):
        raise n.AuditError('ELF patch is not idempotent')
    return bool(proof)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--git-ref', required=True, help='explicit original local commit/ref; no fetch')
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument('--evidence', type=Path, default=Path(__file__).with_name('patch-evidence.json'))
    parser.add_argument('--test-idempotence', action='store_true', help='explicitly run --patch again; require zero changes')
    parser.add_argument('--report', type=Path)
    args = parser.parse_args(argv)
    try:
        root = args.root.resolve()
        native = root/'ffmpeg/src/main/jniLibs'
        if args.report and (args.report.resolve() == native or native in args.report.resolve().parents):
            raise n.AuditError('report must be outside native inputs')
        evidence = json.loads(args.evidence.read_text(encoding='utf-8'))
        source = subprocess.run(['git','rev-parse','--verify',args.git_ref+'^{commit}'],cwd=root,check=True,capture_output=True,text=True).stdout.strip()
        snapshot = {}
        summaries = []
        for report in evidence['abis']:
            abi = report['abi']
            count = 0
            preserved = 0
            for name in ('libffmpeg.so','libffprobe.so','libffmpeg.zip.so'):
                relative = 'ffmpeg/src/main/jniLibs/'+abi+'/'+name
                path = root/relative
                original = subprocess.run(['git','show',source+':'+relative],cwd=root,check=True,capture_output=True).stdout
                current = path.read_bytes()
                snapshot[relative] = {'sha256':n.digest(current), 'mtime_ns':path.stat().st_mtime_ns}
                if name != 'libffmpeg.zip.so':
                    count += verify_elf(original,current,report['patch_evidence'].get(name))
                    if n.digest(current) != report['elfs'][name]['sha256']:
                        raise n.AuditError('executable hash differs from audit')
                else:
                    if n.digest(original) != report['before_zip_sha256'] or n.digest(current) != report['zip_sha256']:
                        raise n.AuditError('original/current archive hash differs from audit')
                    with zipfile.ZipFile(io.BytesIO(original)) as old,zipfile.ZipFile(io.BytesIO(current)) as new:
                        if old.namelist() != new.namelist() or old.comment != new.comment:
                            raise n.AuditError('ZIP members/order/comment changed')
                        for a,b in zip(old.infolist(),new.infolist()):
                            if n.zip_metadata(a) != n.zip_metadata(b):
                                raise n.AuditError('ZIP member metadata changed: '+a.filename)
                            before,after = old.read(a),new.read(b)
                            if before[:4] == b'\x7fELF':
                                count += verify_elf(before,after,report['patch_evidence'].get(a.filename))
                                if n.digest(after) != report['elfs'][a.filename]['sha256']:
                                    raise n.AuditError('ELF hash differs from audit: '+a.filename)
                            elif before != after:
                                raise n.AuditError('non-ELF/link payload changed: '+a.filename)
                            else:
                                preserved += 1
            if count != report['patched_elf_count']:
                raise n.AuditError('patch count mismatch: '+abi)
            summaries.append({'abi':abi,'patched_elf_verified':count,'non_elf_and_symlink_entries_preserved':preserved,
                              'startup_graph_sha256':report['startup_graph_sha256'],'all_graph_sha256':report['all_graph_sha256']})
        if args.test_idempotence:
            result = subprocess.run([sys.executable,'-B',str(Path(n.__file__).resolve()),'--root',str(native),'--patch'],cwd=root,capture_output=True,text=True)
            if result.returncode:
                raise n.AuditError('second --patch failed: '+result.stdout+result.stderr)
            for relative,values in snapshot.items():
                path = root/relative
                if n.digest(path.read_bytes()) != values['sha256'] or path.stat().st_mtime_ns != values['mtime_ns']:
                    raise n.AuditError('second --patch changed bytes or mtime: '+relative)
        result = {'schema':1,'original_git_commit':source,'android_executed':False,'all_original_members_preserved':True,
                  'elf_bytes_only_reviewed_runpath_spans_changed':True,'idempotence_hash_and_mtime_tested':args.test_idempotence,
                  'artifact_snapshots':snapshot,'abis':summaries}
        if args.report:
            args.report.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n',encoding='utf-8')
        print(json.dumps(result,indent=2,sort_keys=True))
        return 0
    except (n.AuditError,OSError,zipfile.BadZipFile,subprocess.CalledProcessError) as error:
        print('payload comparison failed: '+str(error),file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
