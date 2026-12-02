#!/usr/bin/env python3
import hashlib
import json
import pathlib
import re
import struct
import sys
import zipfile

apk, output, bridge = map(pathlib.Path, sys.argv[1:])
output.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(apk) as source:
    dex_names = sorted((n for n in source.namelist() if n.startswith('classes') and n.endswith('.dex')), key=lambda n: int(n[7:-4] or '1'))
    if not dex_names:
        raise SystemExit('No DEX in payload')
    manifest = []
    import shutil
    shutil.copyfile(apk, output / 'worker.jar')
    data = bridge.read_bytes()
    if not data.startswith(b'dex\n') or len(data) > 262144:
        raise SystemExit('Invalid system bridge')
    (output / 'payload.bin').write_bytes(b'FPDEX001' + struct.pack('<II', 1, len(data)) + data)
    manifest.append({'name': 'system-bridge.dex', 'size': len(data), 'sha256': hashlib.sha256(data).hexdigest()})
    manifest.append({'name': 'worker.jar', 'size': apk.stat().st_size, 'sha256': hashlib.sha256(apk.read_bytes()).hexdigest()})
    with zipfile.ZipFile(output / 'resources.apk', 'w', zipfile.ZIP_STORED) as resources:
        for info in source.infolist():
            signature = re.fullmatch(r'META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))', info.filename, re.IGNORECASE)
            if info.filename not in dex_names and not signature:
                resources.writestr(info, source.read(info.filename))
(output / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
