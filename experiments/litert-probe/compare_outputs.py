"""Compare web-probe.html's Chrome --dump-dom output with Android binary tensors."""
from pathlib import Path
from html import unescape
import base64
import json
import math
import re
import struct
import sys


def main(web_html: Path, android_dir: Path) -> int:
    page = web_html.read_text()
    match = re.search(r'<pre id="result">(.*?)</pre>', page, re.S)
    if not match:
        raise ValueError("result element missing")
    payload = unescape(match.group(1))
    if payload == "pending" or payload.startswith("ERROR"):
        raise ValueError(payload[:1000])
    outputs = json.loads(payload)
    worst = 0.0
    for fixture in ("blank", "board"):
        for item in outputs[fixture]:
            count = item["length"]
            width = {832: 13, 128: 2, 192: 3}[count]
            web = base64.b64decode(item["base64"])
            android = (android_dir / f"{fixture}-{width}.bin").read_bytes()
            if len(web) != count * 4 or len(android) != len(web):
                raise ValueError(f"size mismatch: {fixture}-{width}")
            values = zip(struct.unpack(f"<{count}f", web), struct.unpack(f"<{count}f", android))
            deltas = [abs(a - b) if math.isfinite(a) and math.isfinite(b) else float("inf") for a, b in values]
            maximum = max(deltas)
            worst = max(worst, maximum)
            print(f"{fixture}-{width}: {count} floats; max_abs={maximum:.9g}")
    print(f"worst max_abs={worst:.9g}")
    return 0 if worst <= 1e-5 else 1


if __name__ == "__main__":
    raise SystemExit(main(Path(sys.argv[1]), Path(sys.argv[2])))
