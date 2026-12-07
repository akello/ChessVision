"""Validate the curated camera PGN and its local regression anchors.

Usage: PYTHONPATH=<python-chess,numpy install> python3 scripts/verify_camera_game.py
The model-output archives in diagnostics/ are optional; when present, the
script also checks the recorded empty/white/black counts.
"""
import hashlib
import json
from pathlib import Path

import chess
import chess.pgn
import numpy as np


ROOT = Path(__file__).resolve().parents[1]
PGN = ROOT / "data/games/2026-12-05-camera-game.pgn"
ANCHORS = ROOT / "data/games/2026-12-05-camera-game-anchors.json"
DIAGNOSTICS = ROOT / "diagnostics/camera-game-2026-12-05"


def groups(board):
    result = []
    for rank in range(7, -1, -1):
        for file in range(8):
            piece = board.piece_at(chess.square(file, rank))
            result.append(0 if piece is None else 1 if piece.color else 2)
    return np.array(result)


def predicted_groups(logits):
    shifted = logits - logits.max(-1, keepdims=True)
    probabilities = np.exp(shifted)
    probabilities /= probabilities.sum(-1, keepdims=True)
    return np.stack((probabilities[:, 0], probabilities[:, 1:7].sum(-1),
                     probabilities[:, 7:].sum(-1)), axis=-1).argmax(-1)


def main():
    manifest = json.loads(ANCHORS.read_text())
    assert hashlib.sha256(PGN.read_bytes()).hexdigest() == manifest["pgnSha256"]
    with PGN.open() as source:
        game = chess.pgn.read_game(source)
        assert chess.pgn.read_game(source) is None
    assert game is not None and not game.errors
    positions = [chess.Board()]
    board = chess.Board()
    for move in game.mainline_moves():
        assert move in board.legal_moves
        board.push(move)
        positions.append(board.copy(stack=False))
    assert len(positions) == 70
    assert game.headers["Result"] == "1-0"
    assert board.is_checkmate() and board.outcome().winner == chess.WHITE
    assert board.fen() == "7k/1p2R2p/p4QpN/8/3P4/2P4P/q5PK/8 b - - 0 35"
    for anchor in manifest["anchors"]:
        assert positions[anchor["ply"]].fen() == anchor["fen"]
    for name in ("nano-padded-1fps.npz", "lite-1fps.npz"):
        archive = DIAGNOSTICS / name
        if not archive.exists():
            continue
        logits = np.load(archive)["logits"]
        for anchor in manifest["anchors"]:
            prediction = predicted_groups(logits[anchor["second"]])
            correct = int((prediction == groups(positions[anchor["ply"]])).sum())
            assert correct == anchor["correctEmptyWhiteBlack"][name]
    print("69 legal plies, white checkmate, 32 anchors verified")


if __name__ == "__main__":
    main()
