"""Local, reproducible ChessQ Nano analysis of already extracted video JPEGs.

Usage: PYTHONPATH=<local deps> python3 scripts/infer_video_frames.py
       <frames-dir> <corners.json> <model.onnx> <output.npz>
No video or image data is sent to a service.
"""
import hashlib
import json
import os
import pathlib
import sys
import time

import cv2
import numpy as np
import onnxruntime as ort


def main():
    if len(sys.argv) != 5:
        raise SystemExit(__doc__)
    frames_dir, corners_file, model_file, output_file = map(pathlib.Path, sys.argv[1:])
    corners = json.loads(corners_file.read_text())
    source = np.float32([corners[name] for name in ("a8", "h8", "h1", "a1")])
    frames = sorted(frames_dir.glob("*.jpg"))
    if not frames:
        raise ValueError("No JPEG frames")
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    session = ort.InferenceSession(str(model_file), sess_options=options,
                                   providers=["CPUExecutionProvider"])
    input_shape = session.get_inputs()[0].shape
    assert input_shape[0:2] == [1, 3] and input_shape[2] == input_shape[3]
    board_size = input_shape[2]
    padding = float(os.getenv("BOARD_PADDING", "0"))
    inset = board_size * padding / (1 + 2 * padding)
    target = np.float32([[inset, inset], [board_size-inset, inset],
                         [board_size-inset, board_size-inset], [inset, board_size-inset]])
    homography = cv2.getPerspectiveTransform(source, target)
    assert session.get_outputs()[0].shape == [1, 64, 13]
    mean = np.array([.485, .456, .406], dtype=np.float32)
    std = np.array([.229, .224, .225], dtype=np.float32)
    timestamps = np.empty(len(frames), dtype=np.float32)
    logits = np.empty((len(frames), 64, 13), dtype=np.float32)
    motion = np.empty(len(frames), dtype=np.float32)
    previous = None
    started = time.monotonic()
    for index, frame in enumerate(frames):
        image = cv2.imread(str(frame))
        if image is None:
            raise ValueError(f"Unreadable JPEG: {frame}")
        board = cv2.warpPerspective(image, homography, (board_size, board_size))
        gray = cv2.cvtColor(board, cv2.COLOR_BGR2GRAY)
        motion[index] = 0 if previous is None else np.mean(
            cv2.absdiff(gray, previous), dtype=np.float64) / 255
        previous = gray
        rgb = cv2.cvtColor(board, cv2.COLOR_BGR2RGB).astype(np.float32) / 255
        normalized = ((rgb - mean) / std).transpose(2, 0, 1)[None]
        logits[index] = session.run(None, {"image": normalized})[0][0]
        timestamps[index] = float(frame.stem)
        if (index + 1) % 300 == 0:
            print(f"{index+1}/{len(frames)} frames, {time.monotonic()-started:.1f}s", flush=True)
    output_file.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(output_file, seconds=timestamps, logits=logits,
                        motion=motion, source_corners=source)
    report = {"frames": len(frames), "elapsedSeconds": time.monotonic() - started,
              "boardPadding": padding,
              "modelSha256": hashlib.sha256(model_file.read_bytes()).hexdigest(),
              "firstSecond": float(timestamps[0]), "lastSecond": float(timestamps[-1]),
              "sourceCorners": source.tolist()}
    output_file.with_suffix(".json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
