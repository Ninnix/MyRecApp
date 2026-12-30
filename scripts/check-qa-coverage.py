#!/usr/bin/env python3
"""Check the numbered Android QA map against the pinned YouRec editor suite."""

import argparse
import csv
from pathlib import Path
import re
import subprocess


root = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--csv', type=Path, help='Write a row per reference method with links and remaining acceptance work')
args = parser.parse_args()
mapping = (root / 'docs/QA-COVERAGE.md').read_text()
reference = root / 'reference/YouRecApp'
source = 'Tests/EditorUITests.swift'
revision = re.search(r'YouRecApp/tree/([a-f0-9]{40})', mapping).group(1)
pinned = subprocess.check_output(['git', '-C', reference, 'show', f'{revision}:{source}'])
if pinned != (reference / source).read_bytes():
    parser.error(f'{source} differs from {revision}. Reconcile the case numbers before using the map.')
cases = [(n, match[1]) for n, line in enumerate(pinned.decode().splitlines(), 1)
         if (match := re.match(r'\s*func (test\w+)\(', line))]
runner = (root / 'scripts/test-device.py').read_text()
suites = set(re.findall(r"suite.add_argument\('--([\w-]+)'", runner))
suites.update(('editor tests', 'package license check', 'Check ordinary video import'))
suites.update(p.name for p in (root / 'scripts').glob('test-*.py'))

rows = []
for line in mapping.splitlines():
    if not re.match(r'^\| \d', line):
        continue
    numbers, workflow, checks, remaining = [s.strip() for s in line.strip('|').split('|')]
    limits = list(map(int, numbers.split('–')))
    if limits[0] != len(rows)+1 or not limits[0] <= limits[-1] <= len(cases):
        parser.error(f'Expected case {len(rows)+1}, found {numbers}')
    for check in checks.replace('`', '').split(', '):
        if check not in suites:
            parser.error(f'{numbers} names an unknown check: {check}')
    for number in range(limits[0], limits[-1]+1):
        lineno, name = cases[number-1]
        url = f'https://github.com/antirez/YouRecApp/blob/{revision}/{source}#L{lineno}'
        rows.append((number, name, workflow, checks, remaining, url))
if not rows or len(rows) != len(cases):
    parser.error(f'Mapped {len(rows)} of {len(cases)} reference scenarios')
if args.csv:
    with args.csv.open('w', newline='') as output:
        writer = csv.writer(output)
        writer.writerow(('Case', 'Method', 'Workflow', 'Related checks', 'Additional evidence', 'Reference'))
        writer.writerows(rows)
print(f'{len(rows)} editor scenarios mapped at {revision[:8]}. Device results must be verified separately.')
