# FFmpeg native search paths

This is an **offline static audit**, not Android runtime execution. It audits both
native executables **and every ELF member of each dependency ZIP**, for all four
ABIs. Python 3.9+ standard library only; no pip, NDK, network or recompilation is
required. REA MCP tools were unavailable in the agent session (registration had
already been diagnosed); this evidence is from the independent Python parser,
not a claim of REA-provider output.

## Run

From the repository root:

```sh
python -B -m unittest discover -s tools/native -p 'test_*.py' -v
python -B tools/native/native_paths.py
python -B tools/native/native_paths.py --report native-path-audit.json
```

The default is **read-only/check**. An explicit report writes only that report,
outside the native input directory. Exit 0 means reviewed relocatable paths and
no unallowlisted closure issue; exit 1 means a path/closure regression; exit 2
means unsupported/malformed input or an operational failure.

The deliberately separate mutating command is:

```sh
python -B tools/native/native_paths.py --patch --report native-patch-evidence.json
```

Run only after reviewing the original inventory and authorizing the exact path
plan. The script preflights **all** ABIs before staging and replacing any input.
Files are individually replaced atomically; this is not a crash-atomic transaction
across all 12 inputs. A retry skips already-correct paths without rewriting them.
Archive recompression is deterministic for the same Python/zlib implementation,
member metadata and inputs; cross-zlib byte-identical ZIP output is not promised.

## Reviewed path correction

The original DT_RUNPATH forms were:

| Original | Replacement |
| --- | --- |
| /data/data/com.termux/files/usr/lib | $ORIGIN |
| same directory repeated twice or three times | $ORIGIN |
| /data/data/com.termux/files/usr/lib/pulseaudio:/data/data/com.termux/files/usr/lib | $ORIGIN/pulseaudio:$ORIGIN |

No DT_RPATH was present. Four libc++_shared.so members have no RUNPATH and are
**unchanged**; no new dynamic tag is injected.

For extracted libraries in usr/lib, $ORIGIN denotes their sibling library
directory. The two top-level native executables also get $ORIGIN, but this is
**supplemental only**: their nativeLibraryDir is not the extracted noBackupFiles
payload. The loader/execution environment must still compute LD_LIBRARY_PATH for
the actual Python, FFmpeg and aria2c extracted library directories. Nothing here
changes or hardcodes an app-package directory, or claims the executables became
self-contained.

### Preservation checks

Only the bytes of one validated, pre-existing DT_RUNPATH string (including its
original terminating NUL) may change. Shorter replacements are NUL-padded in
that original span. The parser validates DT_STRTAB/DT_STRSZ mapping, program and
section bounds, dynamic string users, dynamic symbol names and GNU version name
references. It refuses suffix/shared-string overlaps, unknown linked string
sections, unknown path forms, DT_RPATH, ambiguous entries and insufficient space.

Every patched ELF records old/new SHA-256, original span offset/length and a
SHA-256 with that span masked out; the masked hash must match before/after. File
length, ELF headers, symbols, relocations, DT_NEEDED, SONAME and all other bytes
are unchanged. ZIP names, order, timestamps, Unix modes, comments, extra fields,
symlink targets and every unmodified member's uncompressed bytes are checked.
No optional module, critical library, codec, executable or link is removed.

Both startup and **entire archive** DT_NEEDED graphs and their SHA-256 identities
must match before/after. Patching already-correct inputs is a no-op.

## Complete audit coverage and limitations

| ABI | ELF members inside ZIP | Total ELF including executables | Startup reachable including executables | RUNPATH strings patched |
| --- | ---: | ---: | ---: | ---: |
| arm64-v8a | 344 | 346 | 91 | 345 |
| armeabi-v7a | 343 | 345 | 90 | 344 |
| x86 | 343 | 345 | 91 | 344 |
| x86_64 | 344 | 346 | 91 | 345 |

There are no slash-containing/absolute DT_NEEDED paths or ABI mismatches. There
are 51 versioned-filename versus SONAME differences per ABI, **all resolved by
correct existing aliases** (not 51 linker failures). Startup requires only these
external Android platform libraries: libandroid.so, libc.so, libdl.so, liblog.so,
libm.so, libmediandk.so and libvulkan.so. Platform/API/namespace availability and
actual yt-dlp environment precedence remain Android-device concerns.

The entire archive audit, not just startup, also confirms legacy optional gaps:

* Three PulseAudio client libraries need absent libpulsecommon-17.0.so. Missing
  core, common and six server-module aliases reference pulseaudio/ subdirectories.
* v4l1compat.so and v4l2convert.so aliases reference absent libv4l/ preload-wrapper
  modules. This is not evidence that the actual libv4l client libraries are absent.
* libperl.so references an absent matching-ABI Perl CORE library.
* Optional libfdisk.so needs absent libuuid.so.

None of these are in the shipped ffmpeg/ffprobe startup closure. There are exactly
11 contained dangling aliases per ABI. They remain preserved and explicitly
reported. RUNPATH repair cannot supply missing optional upstream files; coherent
repair requires matching-version/ABI PulseAudio, libv4l, Perl and libuuid payloads
with appropriate licenses. Substituting host libraries, fabricating link targets
or deleting optional features would not be a safe repair. Compiled-in paths used
by optional dlopen/plugin/configuration logic are intentionally not rewritten.

The [scoped allowlist](<known_optional.json>) names the exact legacy missing
DT_NEEDED users and dangling link targets, including each Perl ABI target. New
missing dependencies, new/changed or unsafe orphan links, true SONAME-provider
mismatches, or a formerly optional exception becoming startup-reachable fail the
default check and CI. To fail even the reviewed legacy gaps, add
--strict-all-deps. This flag is diagnostic, not a prune/fix operation.

The [patch evidence](<patch-evidence.json>) contains every ELF's DT_NEEDED,
RPATH/RUNPATH, SONAME, identity and every byte-span proof. Keep it when reviewing
native payload updates; regenerate an explicit audit report for current inputs.

## Original-byte comparison and idempotence

The [comparison script](<verify_payload.py>) independently reads each original
artifact from an **explicit local Git commit**, compares every original ZIP
member and ELF byte with the reviewed replacement, checks the retained byte-mask
evidence, and optionally runs a second explicit --patch. The second run must
leave the SHA-256 **and modification time** of all 12 artifacts unchanged:

```sh
python -B tools/native/verify_payload.py --git-ref ORIGINAL_COMMIT --test-idempotence --report verification.json
```

Use the original commit listed in the [verification summary](<verification-summary.json>),
not a new HEAD that already contains the corrected binaries. This comparison
uses git show only; it does not execute Android targets, fetch Git data, modify
Git state or change source outside the optional no-op idempotence test.

## Exact sibling-provider collision scope

The [startup scope helper](<startup_providers.py>) emits the exact startup-required
DT_NEEDED basenames and aliases proven to resolve to their physical FF providers.
It checks current FF provider hashes against the retained evidence before using
the scope. There are 89 required providers and 130 aliases on ARM64/x86/x86_64;
ARM32 has 88 providers and 129 aliases (libhwy.so is not in that startup graph).

```sh
python -B tools/native/startup_providers.py --summary
python -B tools/native/startup_providers.py --summary --peer-aar PATH_TO_PYTHON_AAR --peer-aar PATH_TO_ARIA2_AAR --report startup-scope.json
```

The [peer collision evidence](<startup-providers.json>) includes explicit source
AAR SHA-256 identities and per-ABI old/new ELF hashes, SONAME and ABI comparisons.
The observed Python/aria2c 0.18.1 overlaps all match FF provider ABI and SONAME,
but non-C++ peer copies retain legacy Termux RUNPATH. Scoped runtime quarantine
must preserve original peer bytes outside active search directories and avoid
restoring known startup overlaps into earlier LD_LIBRARY_PATH directories.
Unrelated optional siblings/backups are outside this scope. The three unversioned
system-shadow symlink names libcrypto.so/libssl.so/liblzma.so are a separate exact
exception; do not confuse them with actual versioned providers.

Matching ABI/SONAME is not proof of symbol-version or runtime API compatibility.
Keep exact-environment Android selftests and rollback/quarantine capability; this
static report does not execute or certify Android behavior.
