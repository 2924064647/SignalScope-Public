"""API-level guard for the offline build.

Usage:
  python api24_check.py <dex-dir-or-apk> <api-versions.xml> <dexdump.exe> <allowlist.txt>

It compares Android framework method references in the compiled DEX against the
platform api-versions.xml.  Any method whose introduction level is above the
project's minSdk 24 must be in the reviewed allowlist.  This is the lightweight
offline substitute for Android lint's NewApi check (the SDK here has no lint).
"""
import os
import re
import subprocess
import sys
import tempfile
import zipfile
import xml.etree.ElementTree as ET

# The v1.24 package has ~1,780 framework method-ref shapes.  A much lower count
# means dexdump failed in a way that did not raise, or the wrong DEX/input was
# scanned; never let an empty scan print PASSED.
MIN_METHOD_REFS = 500


def main():
    if len(sys.argv) != 5:
        raise SystemExit(__doc__)
    dex_in, api_xml, dexdump, allow_file = sys.argv[1:5]
    with open(allow_file, encoding='utf-8-sig') as f:
        allow = {ln.strip() for ln in f if ln.strip() and not ln.startswith('#')}
    root = ET.parse(api_xml).getroot()
    classes = {}
    for c in root.findall('class'):
        cs = int(c.get('since', '1'))
        methods = {m.get('name'): int(m.get('since', str(cs))) for m in c.findall('method')}
        fields = {f.get('name'): int(f.get('since', str(cs))) for f in c.findall('field')}
        classes[c.get('name')] = (cs, methods, fields)

    temp = None
    if os.path.isdir(dex_in):
        dex_files = [os.path.join(dex_in, n) for n in os.listdir(dex_in) if n.endswith('.dex')]
    else:
        temp = tempfile.TemporaryDirectory()
        with zipfile.ZipFile(dex_in) as z:
            names = [n for n in z.namelist() if n.endswith('.dex')]
            for n in names:
                with open(os.path.join(temp.name, os.path.basename(n)), 'wb') as out:
                    out.write(z.read(n))
        dex_files = [os.path.join(temp.name, n) for n in names]
    refs = set()
    field_refs = set()
    pat = re.compile(r'\|[0-9a-f]+: [^\n]*?, (L[^;]+);\.([^:]+):([^ ]+) // method@')
    field_pat = re.compile(r'\|[0-9a-f]+: [^\n]*?, (L[^;]+);\.([^:]+):([^ ]+) // field@')
    for dex in dex_files:
        out = subprocess.run([dexdump, '-d', dex], capture_output=True, text=True,
                             encoding='utf-8', errors='replace', check=True).stdout
        for line in out.splitlines():
            m = pat.search(line)
            if m:
                refs.add(m.groups())
                continue
            m = field_pat.search(line)
            if m:
                field_refs.add(m.groups())
    if len(refs) < MIN_METHOD_REFS:
        print('API 24 CHECK FAILED: only %d method refs scanned (expected >= %d); '
              'refusing an empty/partial scan' % (len(refs), MIN_METHOD_REFS))
        raise SystemExit(1)
    bad = []
    unknown = set()
    for cls, name, desc in refs:
        cn = cls[1:]
        if not cn.startswith('android/'):
            continue
        if cn not in classes:
            unknown.add(cn)
            continue
        cs, methods, fields = classes[cn]
        since = methods.get(name + desc, cs)
        if since > 24 and '%s|%s|%s' % (cn, name, desc) not in allow:
            bad.append((since, cn, name, desc))
    for cls, name, desc in field_refs:
        cn = cls[1:]
        if not cn.startswith('android/'):
            continue
        if cn not in classes:
            unknown.add(cn)
            continue
        cs, methods, fields = classes[cn]
        since = fields.get(name, cs)
        if since > 24 and '%s|%s|%s' % (cn, name, desc) not in allow:
            bad.append((since, cn, name, desc))
    if unknown:
        print('API 24 CHECK FAILED: %d android/* class(es) missing from api-versions.xml '
              '(cannot verify their API level):' % len(unknown))
        for cn in sorted(unknown):
            print('  ' + cn)
        raise SystemExit(1)
    if bad:
        print('API 24 CHECK FAILED: %d unapproved framework calls:' % len(bad))
        for since, cn, name, desc in sorted(bad):
            print('  since %d  %s.%s%s' % (since, cn, name, desc))
        raise SystemExit(1)
    print('API 24 CHECK PASSED (%d framework method refs, %d field refs; '
          'no unapproved APIs)' % (len(refs), len(field_refs)))
    if temp is not None:
        temp.cleanup()


if __name__ == '__main__':
    main()
