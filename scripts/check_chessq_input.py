"""Validate explicit debug capture: python3 scripts/check_chessq_input.py DIRECTORY.
Requires Pillow. No network calls; no image upload.
"""
import json
import sys
from pathlib import Path
from PIL import Image

root = Path(sys.argv[1])
meta = json.loads((root / 'metadata.json').read_text())
sensor = Image.open(root / 'sensor.png').convert('RGBA')
upright = Image.open(root / 'upright.png').convert('RGBA')
prepared = Image.open(root / 'input.png').convert('RGBA')
raw = (root / 'input.rgba').read_bytes()
rotations = {0: None, 90: Image.Transpose.ROTATE_270,
             180: Image.Transpose.ROTATE_180, 270: Image.Transpose.ROTATE_90}
rotation = rotations[meta['rotationDegrees']]
expected = sensor if rotation is None else sensor.transpose(rotation)
assert expected.size == upright.size and expected.tobytes() == upright.tobytes(), 'Rotation mismatch'
assert upright.size == (meta['frameWidth'], meta['frameHeight']), 'Frame dimensions mismatch'
assert prepared.size == (320, 320), 'Unexpected input dimensions'
assert len(raw) == 409600 and raw == prepared.tobytes(), 'Tensor is not the captured PNG in RGBA order'
x, y, width, height = meta['roi']
assert width > 0 and height > 0
print(json.dumps({'rotation_exact': True, 'rgba_exact': True, 'sensor_size': sensor.size,
                  'upright_size': upright.size, 'roi': meta['roi'],
                  'roi_inside_frame': x >= 0 and y >= 0 and x+width <= upright.width and y+height <= upright.height}, indent=2))
