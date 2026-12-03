#!/usr/bin/env python3
"""Decode the tombstone in a Somniel native crash report (Download/somniel_logs/somniel_native_crash_*.txt).

Usage: tombstone.py REPORT [--all] [--logcat] [--libs DIR ...]
  REPORT    a somniel_native_crash_*.txt (base64 tombstone after its marker line) or a raw protobuf tombstone
  --all     print every thread's backtrace, not only the crashing thread's
  --logcat  print the log buffers the tombstone carries (often none for app processes)
  --libs    directories searched (recursively) for unstripped .so files; frames in a library whose build-id matches
            one found there are symbolized with the NDK's llvm-addr2line (function, file:line, inlined frames).
            Default: app/build/intermediates, which keeps the last debug and release builds' libraries.

The tombstone is Android's protobuf (system/core/debuggerd/proto/tombstone.proto); this reads the few fields it
needs with a minimal wire-format parser, so it needs no protobuf package.
"""
import argparse
import base64
import shutil
import subprocess
import sys
from pathlib import Path

MARKER = b'decode with protoc --decode_raw or tombstone.proto):\n'
ROOT = Path(__file__).resolve().parent.parent

# Field numbers in tombstone.proto
T_TIMESTAMP, T_PID, T_TID, T_SIGNAL, T_ABORT, T_THREADS, T_LOGS = 4, 5, 6, 10, 14, 16, 18
SIG_NAME, SIG_CODE_NAME, SIG_HAS_ADDR, SIG_ADDR = 2, 4, 8, 9
TH_ID, TH_NAME, TH_REGS, TH_FRAMES = 1, 2, 3, 4
FR_REL_PC, FR_FUNC, FR_FUNC_OFF, FR_FILE, FR_BUILD_ID = 1, 4, 5, 6, 8


def varint(b, i):
    r = s = 0
    while True:
        c = b[i]
        i += 1
        r |= (c & 0x7f) << s
        s += 7
        if c < 0x80:
            return r, i


def fields(b):
    """(field number, value) pairs; value is an int or bytes for length-delimited fields."""
    i, out = 0, []
    while i < len(b):
        key, i = varint(b, i)
        f, wt = key >> 3, key & 7
        if wt == 0:
            v, i = varint(b, i)
        elif wt == 1:
            v, i = int.from_bytes(b[i:i + 8], 'little'), i + 8
        elif wt == 5:
            v, i = int.from_bytes(b[i:i + 4], 'little'), i + 4
        elif wt == 2:
            n, i = varint(b, i)
            v, i = b[i:i + n], i + n
        else:
            raise ValueError(f'unsupported wire type {wt} at byte {i}')
        out.append((f, v))
    return out


def first(fs, n, default=None):
    return next((v for f, v in fs if f == n), default)


def text(v):
    return v.decode('utf-8', 'replace') if isinstance(v, bytes) else ('' if v is None else str(v))


def load(path):
    data = Path(path).read_bytes()
    if MARKER in data:
        return base64.b64decode(data.split(MARKER, 1)[1])
    return data


def build_id(path):
    """GNU build-id of an ELF file, as hex, or None (reads the PT_NOTE / .note sections the simple way)."""
    d = path.read_bytes()
    i = d.find(b'GNU\x00')
    while i >= 12:
        namesz, descsz, ntype = (int.from_bytes(d[i - 12 + k:i - 8 + k], 'little') for k in (0, 4, 8))
        if namesz == 4 and ntype == 3 and 8 <= descsz <= 64:
            return d[i + 4:i + 4 + descsz].hex()
        i = d.find(b'GNU\x00', i + 1)
    return None


def find_libs(dirs, wanted):
    """build-id -> path of an unstripped copy (the largest file with that id)."""
    found = {}
    for d in dirs:
        for p in Path(d).rglob('*.so'):
            bid = build_id(p)
            if bid in wanted and (bid not in found or p.stat().st_size > found[bid].stat().st_size):
                found[bid] = p
    return found


def addr2line():
    tool = shutil.which('llvm-addr2line')
    if tool:
        return tool
    props = ROOT / 'local.properties'
    if props.exists():
        for line in props.read_text(encoding='utf-8').splitlines():
            if line.startswith('ndk.dir='):
                ndk = Path(line.split('=', 1)[1].replace('\\:', ':').replace('\\\\', '\\'))
                for exe in ndk.glob('toolchains/llvm/prebuilt/*/bin/llvm-addr2line*'):
                    return str(exe)
    return None


def symbolize(tool, lib, rel_pc):
    # rel_pc of a caller frame is its return address: look up the call instruction (arm64: 4 bytes before)
    out = subprocess.run([tool, '-f', '-i', '-C', '-e', str(lib), hex(max(rel_pc - 4, 0))],
                         capture_output=True, text=True, check=False).stdout.split('\n')
    pairs = [(out[k], out[k + 1]) for k in range(0, len(out) - 1, 2) if out[k]]
    return ' <- '.join(f'{fn} {loc.rsplit("/", 1)[-1].rsplit(chr(92), 1)[-1]}' for fn, loc in pairs)


def main():
    ap = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    ap.add_argument('report')
    ap.add_argument('--all', action='store_true')
    ap.add_argument('--logcat', action='store_true')
    ap.add_argument('--libs', nargs='*', default=[str(ROOT / 'app' / 'build' / 'intermediates')])
    a = ap.parse_args()

    top = fields(load(a.report))
    crash_tid = first(top, T_TID)
    print(f'time {text(first(top, T_TIMESTAMP))}  pid {first(top, T_PID)}  crashing tid {crash_tid}')
    sig = fields(first(top, T_SIGNAL, b''))
    addr = f' fault address {first(sig, SIG_ADDR, 0):#x}' if first(sig, SIG_HAS_ADDR) else ''
    print(f'signal {text(first(sig, SIG_NAME))} ({text(first(sig, SIG_CODE_NAME))}){addr}')
    if first(top, T_ABORT):
        print(f'abort message: {text(first(top, T_ABORT))}')

    threads = []
    for f, entry in top:
        if f == T_THREADS:
            th = fields(first(fields(entry), 2, b''))  # map entry: 1 = key (tid), 2 = Thread
            threads.append(th)
    threads.sort(key=lambda th: first(th, TH_ID) != crash_tid)  # crashing thread first
    if not a.all:
        threads = [th for th in threads if first(th, TH_ID) == crash_tid]

    frames = [[fields(v) for f, v in th if f == TH_FRAMES] for th in threads]
    wanted = {text(first(fr, FR_BUILD_ID)) for fs in frames for fr in fs} - {''}
    libs = find_libs(a.libs, wanted) if a.libs else {}
    tool = addr2line() if libs else None
    if libs and not tool:
        print('(llvm-addr2line not found: frames not symbolized)')

    for th, fs in zip(threads, frames):
        tid = first(th, TH_ID)
        print(f'\n== thread {tid} "{text(first(th, TH_NAME))}"{"  CRASHED" if tid == crash_tid else ""}')
        if tid == crash_tid:
            regs = {text(first(r, 1)): first(r, 2, 0) for r in (fields(v) for f, v in th if f == TH_REGS)}
            print('  ' + '  '.join(f'{k} {regs[k]:#x}' for k in ('pc', 'lr', 'sp', 'x0', 'x1', 'x2') if k in regs))
        for n, fr in enumerate(fs):
            rel = first(fr, FR_REL_PC, 0)
            lib = text(first(fr, FR_FILE)).rsplit('/', 1)[-1]
            fn = text(first(fr, FR_FUNC))
            line = f'  #{n:02d} {rel:#010x} {lib}' + (f' {fn}+{first(fr, FR_FUNC_OFF, 0)}' if fn else '')
            bid = text(first(fr, FR_BUILD_ID))
            if tool and bid in libs:
                line += f'  [{symbolize(tool, libs[bid], rel if n else rel + 4)}]'
            print(line)

    if a.logcat:
        for f, v in top:
            if f == T_LOGS:
                buf = fields(v)
                print(f'\n== log buffer {text(first(buf, 1))}')
                for g, m in buf:
                    if g == 2:
                        m = fields(m)  # LogMessage: 1 timestamp, 4 priority, 7 tag, 8 message
                        print(f'{text(first(m, 1))} {first(m, 4)} {text(first(m, 7))}: {text(first(m, 8)).rstrip()}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
