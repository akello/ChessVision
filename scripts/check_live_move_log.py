"""Check published GAME events against a user-confirmed SAN sequence.
Usage: python3 scripts/check_live_move_log.py logfile 'e4 e5 ...'
This validates event order, not the physical time at which moves were played.
Withdrawals are reported separately from direct transitions into confirmed history.
Their cause (hand occlusion, uncertain recognition, etc.) cannot be inferred from this log.
"""
import json
import re
import sys
from pathlib import Path
from datetime import datetime

expected = sys.argv[2].split()
events = []
session = 0
pattern = re.compile(r'^(\d\d-\d\d \d\d:\d\d:\d\d\.\d+) .*?GAME moves=(.*?)\s+provisional=(\S+) fen=(.*)$')
for line in Path(sys.argv[1]).read_text().splitlines():
    if 'CAMERA_READY' in line:
        session += 1
    match = pattern.search(line)
    if not match:
        continue
    stamp, moves, provisional, fen = match.groups()
    sans = re.sub(r'\d+\.(\.\.)?', ' ', moves).split()
    candidate = None if provisional == 'null' else provisional
    shown = sans + ([candidate] if candidate else [])
    events.append({'time': stamp, 'session': session, 'confirmed': sans, 'provisional': candidate,
                   'fen': fen, 'expectedPrefix': shown == expected[:len(shown)]})
if not events:
    raise ValueError('No GAME events found')
withdrawals = []
direct_confirmations = 0
for index in range(1, len(events)):
    previous, current = events[index - 1:index + 1]
    candidate = previous['provisional']
    if not candidate or previous['session'] != current['session']:
        continue
    prefix = previous['confirmed'] + [candidate]
    if current['confirmed'][:len(prefix)] == prefix:
        direct_confirmations += 1
        continue
    if current['confirmed'] != previous['confirmed'] or current['provisional'] == candidate:
        continue
    withdrawal = {'time': current['time'], 'candidate': candidate,
                  'replacement': current['provisional'], 'outcome': 'unresolved'}
    for later in events[index + 1:]:
        if later['session'] != current['session']:
            break
        if later['confirmed'][:len(prefix)] == prefix:
            outcome = 'confirmed'
        elif later['confirmed'] != previous['confirmed']:
            outcome = 'history changed'
        elif later['provisional'] == candidate:
            outcome = 'reappeared'
        else:
            continue
        # Logcat omits the year; use a leap-year anchor for intervals within this recording.
        fmt = '%Y-%m-%d %H:%M:%S.%f'
        start = datetime.strptime('2000-' + current['time'], fmt)
        end = datetime.strptime('2000-' + later['time'], fmt)
        if end < start and start.month == 12 and end.month == 1:
            end = end.replace(year=2001)
        elapsed = (end - start).total_seconds()
        withdrawal.update(outcome=outcome, outcomeTime=later['time'], elapsedMs=round(elapsed * 1000))
        break
    withdrawals.append(withdrawal)
report = {'expected': expected, 'events': events,
          'unexpectedEvents': sum(not event['expectedPrefix'] for event in events),
          'provisionalWithdrawals': withdrawals, 'directConfirmations': direct_confirmations,
          'lastConfirmed': events[-1]['confirmed'], 'lastProvisional': events[-1]['provisional']}
print(json.dumps(report, indent=2))
raise SystemExit(1 if report['unexpectedEvents'] else 0)
