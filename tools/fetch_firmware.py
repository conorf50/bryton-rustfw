#!/usr/bin/env python3
"""Download the stock Rider S510 firmware from Bryton's own update server and check it against known hashes.

  tools/fetch_firmware.py [--dest DIR]        default DIR = firmware/<ver> (R041 or R039)
  tools/fetch_firmware.py --from-readback FILE
      no download: use your own unit's firmware, read back in Engineer Mode with tools/iaprecover.py (for when
      Bryton no longer serves a supported release). Only IMG.raw is produced; that is all build.py needs.
  tools/fetch_firmware.py selftest            a fake download, no network (check.sh)

Gets img.bin (what the Bryton Active app downloads), writes IMG.raw (= img.bin decompressed, what the patches
apply to) and checks both against firmware/SHA256SUMS. If Bryton has published a newer release, the hashes
will not match: nothing is written to DIR until both hashes match (iaprecover.py --write-vanilla trusts what is
there), and then by rename.
"""
import hashlib, os, re, sys, urllib.request, zlib

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # progress.py, also under python3 -I
from progress import tqdm

URL = 'https://corp.brytonsport.com/device/riders510/'
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..')
# (img.bin key in SHA256SUMS, IMG.raw key in SHA256SUMS, IMG.raw size in bytes)
KNOWN = {
    'R039': ('img.bin', 'IMG.raw', 4026368),
    'R041': ('R041/img.bin', 'R041/IMG.raw', 4030464),
}


def get(name):
    with urllib.request.urlopen(URL + name, timeout=60) as r:
        total = int(r.headers.get('Content-Length') or 0)
        out = bytearray()
        with tqdm(total=total, unit='B', unit_scale=True, desc=name) as bar:
            while chunk := r.read(65536):
                out += chunk
                bar.update(len(chunk))
    return bytes(out)


def save(dest, name, data):
    """Write dest/name whole or not at all: a temporary file, then a rename."""
    os.makedirs(dest, exist_ok=True)
    tmp = os.path.join(dest, name + '.part')
    with open(tmp, 'wb') as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, os.path.join(dest, name))


def main(args, fetch=get):
    want = dict(reversed(line.split()) for line in open(os.path.join(ROOT, 'firmware', 'SHA256SUMS')) if line.strip())
    dest_arg = args[args.index('--dest') + 1] if '--dest' in args else None
    if '--from-readback' in args:
        blob = open(args[args.index('--from-readback') + 1], 'rb').read()
        for ver in ('R041', 'R039'):
            _img_k, raw_k, size = KNOWN[ver]
            if raw_k in want and hashlib.sha256(blob[:size]).hexdigest() == want[raw_k]:
                dest = dest_arg or os.path.join(ROOT, 'firmware', ver)
                save(dest, 'IMG.raw', blob[:size])
                return print(f'IMG.raw  OK (stock {ver}, from your unit) -> {dest}')
        sys.exit('This readback is not a known stock release (R039/R041); cannot be used.')
    info = fetch('release.ini').decode(errors='replace').split('[BootLoader]')[0].strip()
    print(info)
    m = re.search(r'\b(R\d{3})\b', info)
    ver = m.group(1) if m else 'R039'
    if ver not in KNOWN:
        sys.exit(f'Unsupported stock release {ver} (known: {", ".join(sorted(KNOWN))}). Nothing saved.')
    img_k, raw_k, _size = KNOWN[ver]
    dest = dest_arg or os.path.join(ROOT, 'firmware', ver)
    img = fetch('img.bin')
    raw = zlib.decompressobj(16 + 15).decompress(img)       # img.bin = gzip + zero padding + 4-byte sum
    files = (('img.bin', img_k, img), ('IMG.raw', raw_k, raw))
    ok = True
    for name, key, data in files:
        good = key in want and hashlib.sha256(data).hexdigest() == want[key]
        ok &= good
        print(f'{name:8} {len(data):>8} B  {f"OK (stock {ver})" if good else f"DOES NOT MATCH {ver}"}')
    if not ok:
        sys.exit(f'Does not match known hashes for {ver}. Nothing saved.')
    for name, _key, data in files:
        save(dest, name, data)
    print(f'saved to {dest}')


def selftest():
    """A fake download against a fake SHA256SUMS: a wrong one leaves DIR empty, a right one lands whole."""
    import gzip, tempfile
    global ROOT
    raw = b'stock image'
    img = gzip.compress(raw) + bytes(8)
    served = {'release.ini': b'[Firmware]\nR039\n[BootLoader]\n', 'img.bin': img}
    old = ROOT
    try:
        with tempfile.TemporaryDirectory() as d:
            ROOT = d
            os.makedirs(os.path.join(d, 'firmware'))
            dest = os.path.join(d, 'out')
            sums = f'{hashlib.sha256(img).hexdigest()}  img.bin\n\n{hashlib.sha256(raw + b"!").hexdigest()}  IMG.raw\n'
            open(os.path.join(d, 'firmware', 'SHA256SUMS'), 'w').write(sums)
            try:
                main(['--dest', dest], served.__getitem__)
                raise AssertionError('a wrong IMG.raw was accepted')
            except SystemExit:
                pass
            assert not os.path.exists(dest), os.listdir(dest)
            sums = f'{hashlib.sha256(img).hexdigest()}  img.bin\n\n{hashlib.sha256(raw).hexdigest()}  IMG.raw\n'
            open(os.path.join(d, 'firmware', 'SHA256SUMS'), 'w').write(sums)
            main(['--dest', dest], served.__getitem__)
            assert sorted(os.listdir(dest)) == ['IMG.raw', 'img.bin']
            assert open(os.path.join(dest, 'IMG.raw'), 'rb').read() == raw
    finally:
        ROOT = old
    print('fetch_firmware selftest OK')


if __name__ == '__main__':
    selftest() if sys.argv[1:] == ['selftest'] else main(sys.argv[1:])
