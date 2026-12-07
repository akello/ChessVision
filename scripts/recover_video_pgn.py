"""Experimental local legal-history beam for a calibrated physical-board video.

The output is a hypothesis for review, never a confirmed PGN. Usage:
  PYTHONPATH=<local deps> python3 scripts/recover_video_pgn.py observations.npz end-second
"""
import collections
import json
import os
from pathlib import Path
import sys
import time

import chess
import cv2
import numpy as np


LABELS = ".PNBRQKpnbrqk"
IMAGE_TO_CHESS = [chess.square(index % 8, 7 - index // 8) for index in range(64)]
GROUP = np.array([0] + [1] * 6 + [2] * 6)


def board_labels(board):
    return np.array([LABELS.index(board.piece_at(square).symbol())
                     if board.piece_at(square) else 0 for square in IMAGE_TO_CHESS], dtype=np.int8)


def likelihood(board, observation):
    groups, types = observation
    labels = board_labels(board)
    squares = np.arange(64)
    score = groups[squares, GROUP[labels]].sum()
    occupied = labels != 0
    score += .18 * types[squares[occupied], labels[occupied]].sum()
    return float(score)


def checkpoints(logits, motion, end, stride=3):
    probabilities = np.exp(logits - logits.max(-1, keepdims=True))
    probabilities /= probabilities.sum(-1, keepdims=True)
    frames = os.getenv("VISUAL_FRAMES")
    start_second = int(os.getenv("START_SECOND", "0"))
    previous = None
    if frames:
        corners = json.loads((Path(frames).parent / "corners.json").read_text())
        source = np.float32([corners[name] for name in ("a8", "h8", "h1", "a1")])
        target = np.float32([[0, 0], [384, 0], [384, 384], [0, 384]])
        transform = cv2.getPerspectiveTransform(source, target)
        if start_second:
            anchor = cv2.imread(str(Path(frames) / f"{start_second:06}.jpg"))
            previous = cv2.warpPerspective(anchor, transform, (384, 384))
    for second in range(max(stride, start_second + stride), min(end, len(logits) - 2), stride):
        square_change = None
        if frames:
            frame = cv2.imread(str(Path(frames) / f"{second:06}.jpg"))
            warped = cv2.warpPerspective(frame, transform, (384, 384))
            if previous is not None:
                difference = np.abs(warped.astype(np.int16) - previous.astype(np.int16)).mean(-1)
                changed_fraction = (difference > 30).mean()
                square_change = np.array([
                    difference[row*48+4:(row+1)*48-4, col*48+4:(col+1)*48-4].mean()
                    for row in range(8) for col in range(8)], dtype=np.float32)
            else:
                changed_fraction = 1
            if changed_fraction < float(os.getenv("CHANGE_MIN", ".025")):
                continue
        if np.median(motion[second-1:second+2]) > float(os.getenv("MOTION_MAX", ".045")):
            continue
        if frames:
            previous = warped
        p = np.median(probabilities[second-1:second+2], axis=0)
        p /= p.sum(-1, keepdims=True)
        groups = np.stack([p[:, 0], p[:, 1:7].sum(-1), p[:, 7:].sum(-1)], axis=-1)
        yield second, (np.log(np.maximum(groups, .015)),
                       np.log(np.maximum(p, .015))), square_change


def san_line(history):
    board = chess.Board()
    sans = []
    for uci in history:
        move = chess.Move.from_uci(uci)
        sans.append(board.san(move))
        board.push(move)
    return " ".join(sans)


def main():
    if len(sys.argv) != 3:
        raise SystemExit(__doc__)
    data = np.load(sys.argv[1])
    end = int(sys.argv[2])
    width = int(os.getenv("BEAM_WIDTH", "128"))
    prefix = os.getenv("PREFIX_SAN", "").split()
    initial_board = chess.Board()
    initial_history = []
    for san in prefix:
        move = initial_board.parse_san(san)
        initial_history.append(move.uci())
        initial_board.push(move)
    beam = [(0.0, initial_board, tuple(initial_history))]
    started = time.monotonic()
    for second, observation, square_change in checkpoints(data["logits"], data["motion"], end):
        next_beam = []
        for previous_score, board, history in beam:
            base = likelihood(board, observation)
            next_beam.append((previous_score + base, board, history))
            for move in board.legal_moves:
                successor = board.copy(stack=False)
                successor.push(move)
                score = previous_score + likelihood(successor, observation) - float(os.getenv("MOVE_PENALTY", "2"))
                if square_change is not None:
                    from_image = 8 * (7 - chess.square_rank(move.from_square)) + chess.square_file(move.from_square)
                    to_image = 8 * (7 - chess.square_rank(move.to_square)) + chess.square_file(move.to_square)
                    score += float(os.getenv("VISUAL_WEIGHT", "0")) * (
                        square_change[from_image] + square_change[to_image])
                next_beam.append((score, successor, history + (move.uci(),)))
        next_beam.sort(key=lambda candidate: candidate[0], reverse=True)
        beam = []
        per_position = collections.Counter()
        for candidate in next_beam:
            fen = candidate[1].fen()
            if per_position[fen] >= 2:
                continue
            beam.append(candidate)
            per_position[fen] += 1
            if len(beam) >= width:
                break
        top = beam[0][0]
        beam = [(score - top, board, history) for score, board, history in beam]
        if second % 15 == 0:
            print(f"t={second:4} beam={len(beam)} plies={len(beam[0][2])} "
                  f"elapsed={time.monotonic()-started:.1f}s {san_line(beam[0][2])}", flush=True)
    print("BEST", len(beam[0][2]), san_line(beam[0][2]))
    print("ALTERNATIVES")
    for score, _, history in beam[:5]:
        print(round(score, 2), len(history), san_line(history))


if __name__ == "__main__":
    main()
