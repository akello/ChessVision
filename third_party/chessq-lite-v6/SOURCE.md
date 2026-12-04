# ChessQ Lite V6 — offline historical review

Checked 2026-12-04 against the pinned distribution:
https://huggingface.co/joelseytre/chessq-lite/tree/a0393fdd5a7dfafd1a6d91e0d9b7c50aeacff025

Artifact: `cq-vit-s-644-v6-seed1-onnx-int8-r1.onnx`, 35,905,331 bytes.
SHA-256: `b5469a816bbc0c0574c4c02da6aff95286b1e3c90cb233e4e3d8750e1eed6e51`.
The original contract is retained as `contract.json`; input `image` float32
NCHW [1,3,644,644], ImageNet normalization / float-channel bilinear resize;
output `logits` float32 [1,64,13], classes `.PNBRQKpnbrqk`, squares a8…h1.
The optional direction output is not used. Runtime: ONNX Runtime Android 1.30.0,
CPU, intra/inter-op threads = 1, telemetry disabled; app has no network permission.

Weights: PolyForm Noncommercial 1.0.0, Copyright (c) 2026 Joël Seytre.
DINOv2 component: Apache-2.0, Meta AI. Original LICENSE, NOTICE and LICENSE-DINOv2
are retained here and in APK assets. This is a model license, independent of the
MIT recorder algorithm license. No ChessCam AGPL code was copied for this change.

Model is downloaded only at build setup, checked by Gradle and packaged locally.
It reuses the existing NanoInput preprocessing and PieceCrop geometry, with input
size from this contract. See docs/ASYNC_LITE_REVIEW.md for timing and limitations.
