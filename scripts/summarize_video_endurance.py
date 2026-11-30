"""Summarize sampled INFERENCE and device telemetry during one VIDEO_STARTED/FINALIZED interval.
Usage: python3 scripts/summarize_video_endurance.py log device.jsonl [year]
Counts include ROI retries; neither these rates nor sampled timings are accepted-frame FPS.
"""
import datetime
import json
import math
from pathlib import Path
import re
import statistics
import sys
from zoneinfo import ZoneInfo

year = int(sys.argv[3]) if len(sys.argv) > 3 else 2026
lines = Path(sys.argv[1]).read_text().splitlines()
def stamp(value):
    return datetime.datetime.strptime(f'{year}-' + value, '%Y-%m-%d %H:%M:%S.%f')
starts = [line for line in lines if 'VIDEO_STARTED' in line]
ends = [line for line in lines if 'VIDEO_FINALIZED' in line]
if len(starts) != 1 or len(ends) != 1:
    raise ValueError('Require exactly one completed recording interval')
start, end = stamp(starts[0][:18]), stamp(ends[0][:18])
if end <= start:
    raise ValueError('Invalid recording interval')
duration = (end - start).total_seconds()
rows = []
for line in lines:
    match = re.search(r'INFERENCE count=(\d+) ms=([\d.]+).*geometry=(\S+)', line)
    if not match:
        continue
    elapsed = (stamp(line[:18]) - start).total_seconds()
    if 0 <= elapsed <= duration:
        rows.append({'time': line[:18], 'elapsedSeconds': elapsed,
                     'count': int(match[1]), 'ms': float(match[2]), 'geometry': match[3]})
if not rows:
    raise ValueError('No inference samples during video')
def summary(selected):
    values = sorted(row['ms'] for row in selected)
    if not values:
        return {'samples': 0}
    result = {'samples': len(values), 'medianMs': statistics.median(values),
              'p95SampledMs': values[math.ceil(.95 * len(values)) - 1], 'maxSampledMs': max(values),
              'lostSamples': sum(row['geometry'] == 'lost' for row in selected)}
    if len(selected) > 1:
        elapsed = selected[-1]['elapsedSeconds'] - selected[0]['elapsedSeconds']
        if elapsed > 0:
            result['classifierCallsPerSecondBetweenSamples'] = (selected[-1]['count'] - selected[0]['count']) / elapsed
    return result
first = summary([r for r in rows if r['elapsedSeconds'] < 300])
last = summary([r for r in rows if r['elapsedSeconds'] >= duration - 300])
report = {'startLocal': start.isoformat(), 'endLocal': end.isoformat(),
          'eventDurationSeconds': duration, 'finalizeLog': ends[0],
          'firstFiveMinutes': first, 'lastFiveMinutes': last,
          'comparisonWindowsOverlap': duration < 600,
          'fiveMinuteBins': [{'fromSeconds': left, 'toSeconds': min(left + 300, duration),
              **summary([r for r in rows if left <= r['elapsedSeconds'] < left + 300])}
              for left in range(0, math.ceil(duration), 300)],
          'sampledInferences': rows,
          'analysisErrors': [line for line in lines if 'ANALYSIS_FAILED' in line or 'CAMERA_FAILED' in line],
          'limitations': 'Periodic samples, not all analyzed frames. Classifier counts include ROI retries. Device samples carry UTC timestamps; logcat local time is Europe/Moscow in this experiment.'}
if duration >= 600 and first.get('samples') and last.get('samples'):
    report['lastVsFirstMedianChangePercent'] = (last['medianMs'] / first['medianMs'] - 1) * 100
device_rows = [json.loads(s) for s in Path(sys.argv[2]).read_text().splitlines() if s.strip()]
start_utc = start.replace(tzinfo=ZoneInfo('Europe/Moscow')).astimezone(datetime.timezone.utc)
end_utc = end.replace(tzinfo=ZoneInfo('Europe/Moscow')).astimezone(datetime.timezone.utc)
report['deviceSamples'] = [r for r in device_rows if start_utc <= datetime.datetime.fromisoformat(r['timeUTC']) <= end_utc]
print(json.dumps(report, indent=2))
