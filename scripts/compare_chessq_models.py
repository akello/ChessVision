"""Offline ONNX comparison on locally saved camera inputs. No network or image uploads.

Usage: python compare_chessq_models.py MODEL_DIR MANIFEST_JSON OUTPUT_JSON
Manifest: [{"name": ..., "directory": ... , "truthFen": ...}]. Each directory
contains upright.png and fit.json from the pinned recorder BoardGeometry fit.
Model directory: lite/nano.json official contracts and matching lite/nano.onnx.
Preprocessing follows the official release contract and nano_predict.py:
https://huggingface.co/joelseytre/chessq-lite/tree/253a517920a3601a06f93b0bfb02b3fee96fc35f
"""
import hashlib
import json
import sys
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
from PIL import Image


def prepare(image, contract):
    inp = contract['input']
    rgb = np.asarray(image.convert('RGB'), dtype=np.float32) / 255
    channels = [np.asarray(Image.fromarray(c).resize(tuple(inp['resize']['size_wh']),
                Image.Resampling.BILINEAR)) for c in rgb.transpose(2, 0, 1)]
    mean = np.array(inp['normalization']['mean'], dtype=np.float32)[:, None, None]
    std = np.array(inp['normalization']['std'], dtype=np.float32)[:, None, None]
    return np.ascontiguousarray(((np.stack(channels) - mean) / std)[None])


def main():
    ort.disable_telemetry_events()
    models, manifest, output = map(Path, sys.argv[1:])
    samples = json.loads(manifest.read_text())
    rows = []
    for name in ['nano', 'lite']:
        contract = json.loads((models / f'{name}.json').read_text())
        model = models / f'{name}.onnx'
        digest = hashlib.sha256(model.read_bytes()).hexdigest()
        assert digest == contract['model']['artifact_sha256']
        options = ort.SessionOptions()
        options.intra_op_num_threads = 2
        session = ort.InferenceSession(str(model), options, providers=['CPUExecutionProvider'])
        for sample in samples:
            directory = Path(sample['directory'])
            source = Image.open(directory / 'upright.png').convert('RGB')
            fit = json.loads((directory / 'fit.json').read_text())
            xs, ys = zip(*fit['corners'])
            w, h = max(xs) - min(xs), max(ys) - min(ys)
            # Same standard 15% side/bottom, max(15% height,25% width) top padding as AutoCrop.
            rect = [min(xs) - .15*w, min(ys) - max(.15*h, .25*w), max(xs) + .15*w, max(ys) + .15*h]
            crop = source.crop(tuple(round(x) for x in rect))
            truth = ''.join('.' * int(c) if c.isdigit() else c for c in sample['truthFen'].split()[0] if c != '/')
            for kind, image in [('full', source), ('crop', crop)]:
                data = prepare(image, contract)
                start = time.perf_counter()
                logits = session.run(['logits'], {'image': data})[0]
                first_ms = 1000 * (time.perf_counter() - start)
                times = []
                for _ in range(3):
                    start = time.perf_counter()
                    logits = session.run(['logits'], {'image': data})[0]
                    times.append(1000 * (time.perf_counter() - start))
                assert logits.shape == (1,64,13) and np.isfinite(logits).all()
                symbols = contract['output']['class_symbols']
                prediction = ''.join(symbols[i] for i in logits[0].argmax(-1))
                probabilities = np.exp(logits[0] - logits[0].max(-1, keepdims=True))
                probabilities /= probabilities.sum(-1, keepdims=True)
                errors = [f'{chr(97+i%8)}{8-i//8}:{expected}>{got}'
                          for i,(expected,got) in enumerate(zip(truth,prediction)) if expected != got]
                row = dict(model=name, modelSha256=digest, sample=sample['name'], input=kind,
                           imageSha256=hashlib.sha256((directory/'upright.png').read_bytes()).hexdigest(),
                           crop=rect if kind=='crop' else None, correct=64-len(errors), errors=errors,
                           firstMs=first_ms, warmMs=times, classes=probabilities.reshape(-1).tolist())
                rows.append(row)
                print(name, sample['name'], kind, row['correct'], errors, 'ms',round(sum(times)/3),flush=True)
    Path(output).write_text(json.dumps({'runtime':ort.__version__,'device':'Mac CPU, 2 threads',
                                      'samples':samples,'rows':rows},indent=2)+'\n')


if __name__ == '__main__':
    main()
