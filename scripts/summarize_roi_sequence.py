"""Summarize paired ROI diagnostics against the user-confirmed e4 e5 position."""
import json
import re
import statistics
import sys
from collections import Counter
from pathlib import Path

rows = [json.loads(line) for line in Path(sys.argv[1]).read_text().splitlines()]
truth = re.sub(r'\d', lambda m: '.' * int(m[0]), 'rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR').replace('/', '')
symbols = '.PNBRQKpnbrqk'
report = {'frames': len(rows), 'durationMs': rows[-1]['timeMs'] - rows[0]['timeMs']}
for name in ['baseline', 'wide']:
    frames = [r[name] for r in rows]
    correct, occupied, empty = [], [], []
    histories = Counter()
    transitions = []
    previous = None
    for row, frame in zip(rows, frames):
        p = frame['classes']
        assert len(p) == 832
        observed = ''.join(symbols[max(range(13), key=lambda j: p[i*13+j])] for i in range(64))
        correct.append(sum(a == b for a, b in zip(observed, truth)))
        occupied.append(sum(a == b for a, b in zip(observed, truth) if b != '.'))
        empty.append(sum(a == b for a, b in zip(observed, truth) if b == '.'))
        shown = re.sub(r'\s+', ' ', re.sub(r'\d+\.(\.\.)?', ' ', frame['moves'])).strip()
        if frame['provisional']: shown = (shown + ' ' + frame['provisional']).strip()
        histories[shown] += 1
        if shown != previous:
            transitions.append({'timeMs': row['timeMs'], 'shownSAN': shown})
            previous = shown
    report[name] = {'acceptedFrames': sum(f['accepted'] for f in frames),
        'meanCorrectSquares': statistics.mean(correct), 'minCorrectSquares': min(correct),
        'maxCorrectSquares': max(correct), 'perfectFrames': correct.count(64),
        'meanCorrectOccupied': statistics.mean(occupied), 'meanCorrectEmpty': statistics.mean(empty),
        'meanInferenceMs': statistics.mean(f['inferenceMs'] for f in frames),
        'histories': dict(histories), 'transitions': transitions,
        'lastMoves': frames[-1]['moves'], 'lastProvisional': frames[-1]['provisional']}
print(json.dumps(report, indent=2))
