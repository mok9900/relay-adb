#!/usr/bin/env python3
"""Count actual JUnit XML without guesses."""
import sys, pathlib, xml.etree.ElementTree as E, json
count=dict(tests=0,failures=0,errors=0,skipped=0)
paths=list(pathlib.Path(sys.argv[1]).rglob("TEST-*.xml"))
if not paths:
    raise SystemExit("No JUnit XML found")
for path in paths:
    root=E.parse(path).getroot()
    if root.tag!="testsuite":
        continue
    for field in count:
        count[field]+=int(root.attrib.get(field,"0"))
print(json.dumps(count))
if count["tests"]==0 or count["failures"] or count["errors"]:
    raise SystemExit("Missing or failing test cases")
