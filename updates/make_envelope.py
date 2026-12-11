"""Package an already-signed manifest for the single-file distribution index."""
import base64
import hashlib
import json
from pathlib import Path
import sys

body, sig, sha256, output = map(Path, sys.argv[1:])
b = body.read_bytes()
s = sig.read_text(encoding='ascii').strip()
h = sha256.read_text(encoding='ascii').strip()
assert 0 < len(b) <= 16384 and 64 <= len(base64.b64decode(s, validate=True)) <= 80
assert hashlib.sha256(b).hexdigest() == h
output.write_text(json.dumps(dict(body=base64.b64encode(b).decode(),
                                  signature=s, sha256=h), separators=(',',':'))+'\n', encoding='ascii')
