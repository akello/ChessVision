"""Check published GAME events against a user-confirmed SAN sequence.
Usage: python3 scripts/check_live_move_log.py logfile 'e4 e5 ...'
This validates event order, not the physical time at which moves were played.
"""
import json
import re
import sys
from pathlib import Path

expected = sys.argv[2].split()
events = []
pattern = re.compile(r'^(\d\d-\d\d \d\d:\d\d:\d\d\.\d+) .*?GAME moves=(.*?)\s+provisional=(\S+) fen=(.*)$')
for line in Path(sys.argv[1]).read_text().splitlines():
    match = pattern.search(line)
    if not match:
        continue
    stamp, moves, provisional, fen = match.groups()
    sans = re.sub(r'\d+\.(\.\.)?', ' ', moves).split()
    candidate = None if provisional == 'null' else provisional
    shown = sans + ([candidate] if candidate else [])
    events.append({'time': stamp, 'confirmed': sans, 'provisional': candidate,
                   'fen': fen, 'expectedPrefix': shown == expected[:len(shown)]})
if not events:
    raise ValueError('No GAME events found')
report = {'expected': expected, 'events': events,
          'unexpectedEvents': sum(not event['expectedPrefix'] for event in events),
          'lastConfirmed': events[-1]['confirmed'], 'lastProvisional': events[-1]['provisional']}
print(json.dumps(report, indent=2))
raise SystemExit(1 if report['unexpectedEvents'] else 0)
