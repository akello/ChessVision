# Actual delayed Lite review, 2026-12-04

`hidden-six-g2-lite-review.bin.gz`: two different live camera frames, run
`ce18168c-1282-41fc-a32e-ac43ff506f0e`, sequences 3/4, batch
`f838b0f0-6f55-4ad1-bf91-a387b13a0da7`. Complete original EvidenceCodec payloads
from review_frames, with their original source capture timestamps; no expected
labels or probabilities inserted. Each frame has fresh full and crop Lite inputs.

SHA-256 `0ffc32a36da65c2b0946e42cf49b21299c308a021246312b7db42ad825edaf0f`.
Gzip big-endian format matches the other recovery fixtures: int count, then for
each frame long sequence, long elapsedMs, long imageTimestampNs, int byte length,
EvidenceCodec bytes. Test run/batch identifiers are assigned explicitly on import.

Physical board: after `e4 d5 exd5 Qxd5 Nc3 Qxg2`; user had confirmed black queen g2.
Paired with `hidden-six-g2-wrong-color.bin.gz`, exhaustive search returns exactly
this six-ply history after proving the Nano checkpoint unreachable within six.
See docs/ASYNC_LITE_REVIEW.md for the pinned model, licenses and device results.
