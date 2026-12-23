"""Add dex output (classes.dex, classes2.dex, ...) into an APK produced by aapt2 link.

Usage: pack.py <base.apk> <dex-or-dir> <out.apk>
"""
import os
import shutil
import sys
import zipfile

src_apk, dex_in, out_apk = sys.argv[1], sys.argv[2], sys.argv[3]

if os.path.isdir(dex_in):
    entries = [(n, os.path.join(dex_in, n)) for n in sorted(os.listdir(dex_in))
               if n.endswith('.dex')]
else:
    entries = [('classes.dex', dex_in)]

if not entries:
    raise SystemExit('no dex found in ' + dex_in)

shutil.copyfile(src_apk, out_apk)

with zipfile.ZipFile(out_apk, 'a', compression=zipfile.ZIP_DEFLATED, compresslevel=9) as az:
    existing = set(az.namelist())
    for name, path in entries:
        if name in existing:
            continue
        # Fixed timestamp so repeated builds of the same sources are byte-identical.
        zi = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = 0o600 << 16
        with open(path, 'rb') as fh:
            az.writestr(zi, fh.read())

print('packed:', ', '.join(n for n, _ in entries))
