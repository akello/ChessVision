"""Experimental event-based chess-history hypotheses from local video observations.

This is a diagnostic search; its output is not a confirmed PGN.
Usage: PYTHONPATH=<local deps> python3 scripts/recover_video_events.py <diagnostics-dir> <end-second>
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

from recover_video_pgn import likelihood, san_line

PREFIX = 'd4 d5 Bf4 Bf5 e3 Nc6 Nf3 e6 c3 Nf6 Nbd2 Bd6 Bxd6 Qxd6 Bb5 a6 Ba4 O-O O-O e5 Bxc6 Qxc6 Nxe5'


def image_index(square):
    return 8 * (7 - chess.square_rank(square)) + chess.square_file(square)


def main():
    base, end = Path(sys.argv[1]), int(sys.argv[2])
    data = np.load(base / os.getenv('OBSERVATIONS', 'nano-1fps.npz'))
    logits, motion = data['logits'], data['motion']
    exp = np.exp(logits - logits.max(-1, keepdims=True))
    probs = exp / exp.sum(-1, keepdims=True)
    sparse = None
    if os.getenv('PADDED_STABLE'):
        selected = np.load(base / os.getenv('PADDED_STABLE'))
        selected_logits = selected['logits']
        selected_exp = np.exp(selected_logits - selected_logits.max(-1, keepdims=True))
        selected_probs = selected_exp / selected_exp.sum(-1, keepdims=True)
        sparse = {int(t): p for t, p in zip(selected['seconds'], selected_probs)}
    corners = json.loads((base / 'corners.json').read_text())
    H = cv2.getPerspectiveTransform(
        np.float32([corners[k] for k in ('a8', 'h8', 'h1', 'a1')]),
        np.float32([[0, 0], [384, 0], [384, 384], [0, 384]]))
    def frame(t):
        image = cv2.imread(str(base / 'frames-1fps' / f'{t:06}.jpg'))
        return cv2.warpPerspective(image, H, (384, 384)).astype(np.int16)
    z = motion < .022
    starts = np.r_[0, np.where(z[1:] != z[:-1])[0] + 1]
    ends = np.r_[starts[1:], len(z)]
    runs = [(int(a), int(b)) for a, b in zip(starts, ends) if z[a] and b-a >= 4]
    board = chess.Board()
    history = []
    for san in os.getenv('PREFIX_SAN', PREFIX).split():
        move = board.parse_san(san)
        history.append(move.uci())
        board.push(move)
    beam = [(0., board, tuple(history))]
    start = int(os.getenv('START_SECOND', '300'))
    previous = frame(start)
    previous_t = start
    started = time.monotonic()
    for a, b in runs:
        t = (a+b-1)//2
        if t <= start or t > end:
            continue
        image = frame(t)
        difference = np.abs(image - previous).mean(-1)
        changed = np.array([difference[r*48+4:(r+1)*48-4, c*48+4:(c+1)*48-4].mean()
                            for r in range(8) for c in range(8)])
        if changed.max() < 17 or (difference > 30).mean() < .018:
            continue
        p = (sparse[t] if sparse is not None and t in sparse else
             np.median(probs[max(a,t-2):min(b,t+3)],axis=0))
        p /= p.sum(-1,keepdims=True)
        groups = np.stack((p[:,0],p[:,1:7].sum(-1),p[:,7:].sum(-1)),axis=-1)
        obs = np.log(np.maximum(groups,.015)), np.log(np.maximum(p,.015))
        candidates = []
        for old_score, old_board, old_history in beam:
            base_score = old_score + .35*likelihood(old_board,obs)
            candidates.append((base_score,old_board,old_history))
            for m in old_board.legal_moves:
                src,dst = image_index(m.from_square),image_index(m.to_square)
                visual = float(changed[src]+changed[dst])
                if visual < 45 or min(changed[src],changed[dst]) < 15:
                    continue
                b1=old_board.copy(stack=False);b1.push(m)
                s1=old_score+.35*likelihood(b1,obs)+.11*visual-7
                h1=old_history+(m.uci(),)
                candidates.append((s1,b1,h1))
                if t-previous_t < 8 or np.count_nonzero(changed > 18) < 4:
                    continue
                for n in b1.legal_moves:
                    nsrc,ndst=image_index(n.from_square),image_index(n.to_square)
                    visual2=float(changed[nsrc]+changed[ndst])
                    if visual2<45 or min(changed[nsrc],changed[ndst])<15:
                        continue
                    b2=b1.copy(stack=False);b2.push(n)
                    s2=old_score+.35*likelihood(b2,obs)+.11*(visual+visual2)-14
                    candidates.append((s2,b2,h1+(n.uci(),)))
        candidates.sort(key=lambda x:x[0],reverse=True)
        beam=[];per_fen=collections.Counter()
        for candidate in candidates:
            fen=candidate[1].fen()
            if per_fen[fen]>=2:continue
            per_fen[fen]+=1;beam.append(candidate)
            if len(beam)==int(os.getenv('EVENT_BEAM_WIDTH', '96')):break
        maximum=beam[0][0]
        beam=[(score-maximum,board,hist) for score,board,hist in beam]
        print(f'{previous_t:4}->{t:4} max={changed.max():.0f} plies={len(beam[0][2])} {san_line(beam[0][2])}',flush=True)
        previous=image;previous_t=t
    print('BEST',len(beam[0][2]),san_line(beam[0][2]))
    for score, candidate_board, candidate_history in beam:
        piece = candidate_board.piece_at(chess.A2)
        if piece is not None and piece.color == chess.BLACK:
            print('BEST_BLACK_A2', round(score, 2), len(candidate_history),
                  candidate_board.fen(), san_line(candidate_history))
            break
    print('elapsed',time.monotonic()-started)

if __name__=='__main__':main()
