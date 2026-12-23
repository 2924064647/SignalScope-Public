"""Zip a directory of .class files into a jar (the JBR ships no jar.exe).

Usage: jar.py <classes_dir> <out.jar>
"""
import os
import sys
import zipfile

src, out = sys.argv[1], sys.argv[2]
FIXED_TIME = (1980, 1, 1, 0, 0, 0)
with zipfile.ZipFile(out, 'w', compression=zipfile.ZIP_DEFLATED) as z:
    for root, dirs, files in os.walk(src):
        dirs.sort()
        for f in sorted(files):
            if not f.endswith('.class'):
                continue
            p = os.path.join(root, f)
            arc = os.path.relpath(p, src).replace('\\', '/')
            # Reproducible archives: fixed timestamp and sorted traversal.
            zi = zipfile.ZipInfo(arc, date_time=FIXED_TIME)
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.external_attr = 0o600 << 16
            with open(p, 'rb') as fh:
                z.writestr(zi, fh.read())
print('jarred', out)
