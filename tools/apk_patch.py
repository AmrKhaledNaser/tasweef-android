#!/usr/bin/env python3
"""Small updates: a patch holds only what changed between two APKs (most of each one, Python and ffmpeg, never does).
The app rebuilds the new APK from the one installed plus the patch, and checks it byte for byte (ApkPatch.kt).

  apk_patch.py make OLD.apk NEW.apk OUT.patch
  apk_patch.py release DIR        (in CI: patches from the last releases, and version.json; see build.yml)

Format: "TWP1", sha256 of old, sha256 of new, size of new (8 bytes), then a zlib stream of
  1 + offset(8) + length(8): copy from the old APK · 2 + length(4) + bytes: new bytes · 0: end (all big-endian)"""
import hashlib, json, os, struct, subprocess, sys, zipfile, zlib

KEEP = 6  # releases to make patches from; an older app downloads the whole APK

def parts(raw, path):
    """Each file inside an APK as two stretches of bytes: its header, and its content."""
    out = []
    with zipfile.ZipFile(path) as z:
        for i in sorted(z.infolist(), key=lambda i: i.header_offset):
            h = i.header_offset
            n, e = struct.unpack('<HH', raw[h + 26:h + 30])
            s = h + 30 + n + e
            out += [(h, s), (s, s + i.compress_size)]
    return out

def make(old_path, new_path, out_path):
    old, new = open(old_path, 'rb').read(), open(new_path, 'rb').read()
    where = {}
    for a, b in parts(old, old_path):
        if b - a >= 24: where.setdefault(hashlib.sha256(old[a:b]).digest(), a)
    ops, at = [], 0
    def data(a, b):
        if a >= b: return
        if ops and ops[-1][0] == 2: ops[-1][1] += new[a:b]
        else: ops.append([2, bytearray(new[a:b])])
    for a, b in parts(new, new_path):
        if a < at: continue
        data(at, a)
        off = where.get(hashlib.sha256(new[a:b]).digest()) if b - a >= 24 else None
        if off is None: data(a, b)
        elif ops and ops[-1][0] == 1 and ops[-1][1] + ops[-1][2] == off: ops[-1][2] += b - a
        else: ops.append([1, off, b - a])
        at = b
    data(at, len(new))
    z = zlib.compressobj(9)
    body = bytearray()
    for o in ops:
        body += z.compress(struct.pack('>BQQ', 1, o[1], o[2]) if o[0] == 1 else struct.pack('>BI', 2, len(o[1])) + bytes(o[1]))
    body += z.compress(b'\0') + z.flush()
    with open(out_path, 'wb') as f:
        f.write(b'TWP1' + hashlib.sha256(old).digest() + hashlib.sha256(new).digest() + struct.pack('>Q', len(new)) + body)
    return os.path.getsize(out_path)

def release(d):
    repo, tag, code = os.environ['GITHUB_REPOSITORY'], os.environ['TAG'], int(os.environ['VERSION_CODE'])
    base = f'https://github.com/{repo}/releases/download/{tag}'
    info = {'code': code, 'name': os.environ['VERSION_NAME'],
            'url': f'{base}/tasweef.apk', 'size': os.path.getsize('tasweef.apk'),
            'url32': f'{base}/tasweef-32bit.apk', 'size32': os.path.getsize('tasweef-32bit.apk'), 'from': {}, 'from32': {}}
    os.makedirs(d, exist_ok=True)
    try:
        tags = json.loads(subprocess.check_output(['gh', 'api', f'repos/{repo}/releases?per_page={KEEP}']))
        tags = [r['tag_name'] for r in tags if r['tag_name'] != tag and '-build.' in r['tag_name']]
    except Exception as e:  # patches only make updates smaller: a release never waits for them
        print('::warning::no patches:', e); tags = []
    for t in tags:
        was = int(t.split('-build.')[1]) + 1  # its version code (see "Version" in build.yml)
        for apk, key, end in (('tasweef.apk', 'from', ''), ('tasweef-32bit.apk', 'from32', '-32bit')):
            try:
                old = os.path.join(os.environ.get('RUNNER_TEMP', '/tmp'), f'{was}-{apk}')
                subprocess.check_call(['gh', 'release', 'download', t, '-R', repo, '-p', apk, '-O', old, '--clobber'])
                name = f'from-{was}{end}.patch'
                size = make(old, apk, os.path.join(d, name))
                os.remove(old)
                info[key][str(was)] = {'url': f'{base}/{name}', 'size': size}
                print(f'::notice::{name} {size / 1048576:.2f} MB')
            except Exception as e:
                print(f'::warning::no patch from {t} for {apk}: {e}')
    json.dump(info, open('version.json', 'w'), separators=(',', ':'))
    print(open('version.json').read())

if __name__ == '__main__':
    if sys.argv[1] == 'make': print(make(*sys.argv[2:5]))
    else: release(sys.argv[2])
