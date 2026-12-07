# Full-game failure regression

Captured locally with user authorization on 2026-12-04, game
ca1c3c2e-b20b-4963-a587-8affa223eb6b, run aa2205c0-47bf-4e00-8745-f2c2f10d3229.
No images, names or video included. Original selected Nano probabilities, unmodified.

`full-game-selected.bin.gz`: big-endian count, then 1743 records of int sequence,
long elapsedMs, boolean hasProbabilities, optional 832 float32 values.
Only this run is included. ALIGNING 1/2 must not update the live tracker.

Before: history remains empty at sequence 152 and to the end. After: sequence 160
confirms e4 e5 Nf3 Nc6. Remaining old observations are still allowed to abstain;
this is not a claim that the entire game is automatically reconstructed.
All emitted moves must be an actual prefix of the separately video-verified game.

## Native model replay fixture

`full-game-native-opening.bin.gz`: actual HONOR VER-N49 output from
`FullGameReplayDeviceTest.firstMovesThroughActualModelsAndCameraPolicy`, 04.12.2026.
Big-endian count, then 241 records: long videoMs, boolean twoPlyCorroborated,
boolean hasProbabilities, optional 832 float32 values. Uncompressed SHA-256:
`077a52e2a6c6847bd3b416e9c723c36a79965d84afd6dcc265b6f3e091092e2b`.

Nano V6, LiteRT geometry and OpenCV 4.12 execute on the device. The 720×1280
recording is resized to 360×640 and padded 60 px on either side to reconstruct
the 480×640 analysis coordinates. Its missing side margins and video compression
make it different from the original camera YUV. No expected positions enter inference.

The corrected live path confirms 11 plies through Bg5 at 102202 ms. It abstains
after an approximately eight-second inconsistent interval and three further
plies beyond the last observed Be6: historical recovery is a separate layer.
The initial target of 14 plies in the live-only device test **failed**; this fixture
preserves that limitation rather than marking the entire opening as recovered.

`full-game-native-alternative.bin.gz` has the same format and 241 records, from
the replay with the dense ORB fallback. Uncompressed SHA-256:
`db6138614940fb399c6c41af432a62e745e69aa7bdbb89ea0d084806a754c777`.
It reproduces the plausible wrong reply around 67 s that originally erased the
observed parent and froze at Bc4. The bounded history set must recover the same
11-ply prefix while preserving genuinely conflicting histories until expiry.

`qxg7-false-recovery.txt.gz` is an unchanged gzip copy of the existing local
`app/src/androidTest/assets/qxg7-false-recovery.txt` capture (the false Rf3/gxf3
case). The new sequence test checks that repeating this one uncorroborated input
cannot seed a two-ply chain. The existing Android recovery test independently
checks that it is not two historical witnesses.

## Historical gap with actual later evidence

`src/test/fixtures/recovery/full-game-opening-gap.bin.gz` contains all 69 measured
frames from 106202 through 140202 ms of the 140-second native replay, including
inconsistent inputs. Its format matches `PauseRecoveryTest.recordedFrames`:
int count, UTF run, long sequence, long video elapsedMs, long video timestampNs,
int payload size, unmodified EvidenceCodec payload. Timestamps refer to distinct
video frames, not a live CameraX run. Uncompressed SHA-256:
`8f48159245c58758f95c02df3fc1991d61fc6feabefbcc77d4e2c2313946b078`.

Anchor: automatically confirmed prefix through Bg5 from the same replay. At
120202 the production search budget is exhausted; no edit is allowed. Through
129202 the complete window proves Be6 Bxe6 fxe6 O-O h6 at horizon 6 (14544 nodes).
The later endpoint unsupported from the old anchor returns NO_PATH and cannot reuse that proof.
The native test reads the actual prefix and raw payloads from device files;
the expected SAN is used only in assertions. No Room history is changed.

## Real-time controller replay: unresolved opening

`src/test/fixtures/recovery/full-game-realtime-opening.bin.gz` contains the exact
14 Room EvidenceCodec payloads, sequences 93–106, from the isolated acceptance
database `protocol-replay-1796415893582.db`, run
`e2db0d10-cd9b-4611-a5cf-f455460e265e`. Compressed SHA-256:
`1749054a18013376384b7d4a6884fb3a3ccb4f88475185845e9ec99566f4098e`.
Format: Java UTF actual issue anchor FEN, int count; then long sequence, long
actual phone elapsedMs, long video timestampNs, int payload length, raw payload.
No probabilities, input ordering or timestamps were altered. Unlike the preceding
fixed-step fixtures, real processing time advances this replay's freshness clock.

The actual confirmed basis is e4 e5. Correct Nc6 and Bc4 observations are
3038 ms apart across one inconsistent image, outside the 3000 ms live lifetime.
With sequences 96–106 the bounded historical search retains four legal histories;
including 93–95 leaves two. Neither is UNIQUE, neither authorizes a history edit.
`AutomaticProtocolEvidenceTest` preserves both negative cases. This fixture is
not evidence that the full game was automatically recovered.

## Chain context through the actual Room recovery path (05.12.2026)

`src/test/fixtures/recovery/full-game-chain-context.bin.gz` contains sequences
130–148 (all 19 frames) from `protocol-replay-1796454685645.db`, run
`0ac3e7e3-791d-4243-b8c2-816fae72a4bb`. Compressed SHA-256:
`6ebc5178714459ce9510b34c0ea44ab1650258a30a7d7c698bc241a098cfe711`.
Format: Java UTF run, UTF actual issue anchor FEN, UTF actual anchor SAN;
long context sequence, long first bad sequence, int count; then for every row
long sequence/elapsedMs/wallMs/imageTimestampNs, UTF kind, int selectedInput,
int payload length and unchanged EvidenceCodec bytes. Every row's before/after
history equals the saved 11-ply anchor; this was checked when extracting it.

The issue starts at 131, but the preserved observed-chain source is 130.
`RecordedChainContextDeviceTest` writes this whole interval to an isolated Room,
reads it through RecoveryWindows, compares every raw payload, and invokes the
production six-ply search. The UNIQUE five-ply continuation is evaluated only
after search. A stale endpoint cannot write history; a fresh test endpoint
atomically produces 16 plies and resolves the issue. Fixture clocks are controlled
test inputs; the separate full replay tests actual SystemClock freshness.

## Single-step context, still ambiguous (05.12.2026)

`src/test/fixtures/recovery/full-game-single-step-context.bin.gz` contains
all raw frames 89–101 from `protocol-replay-1796456227649.db`, run
`4e26adb6-ea5e-41ae-b2a2-d2e8e0043e8d`. SHA-256:
`de72d0bf2e9c4b645f12e3f31162ea8787d7fef01ec922e666cb02b9be8c631a`.
Format matches `full-game-realtime-opening.bin.gz`: UTF anchor FEN, int count,
then long sequence/elapsed/imageTimestamp, int payload size and unchanged bytes.

The saved issue starts at 91 and correctly includes context from 89. Frames
89 and 90 separately see the boards after Bc4 and Bc5, with two Nano inputs
each; neither position repeats in that window. They do not become the paired
checkpoints required by HistoryRecovery. The complete raw interval yields
AMBIGUOUS with four histories, not a confirmed SAN list. This is a remaining
limitation, guarded by AutomaticProtocolEvidenceTest; not evidence of 117-ply
automatic recognition. Source moves are used only in read-only evaluation.

## Dense historical video and original contradiction (05.12.2026)

`src/test/fixtures/recovery/full-game-dense-video-opening.bin.gz` contains 413
unchanged outputs from device pass `video-protocol-1796458795928`, decoded video
PTS 0–109900 ms. SHA-256:
`8dddfe2e7611f63cb66b63f5e6ea66ec8e83c6cac3675bbf2f2ddbd4e2c9d848`.
Format: UTF run ID; EOF-delimited rows of long sequence, long imageTimestampNs,
int payload length, raw EvidenceCodec bytes. It proves the opening through Be6,
not the whole game. Expected SAN is checked only after VideoHistory finishes.

`src/test/fixtures/recovery/full-game-original-reachable-conflict.bin.gz` retains
original camera rows 384/385 from `protocol-replay-1796456227649.db` and the same
run as above in the single-step context section. SHA-256:
`4056f88c445366d750c16c04c94882478f4dae8fc37c376421fc2f030c002205`.
Format: UTF run ID, int count; long sequence/elapsedMs/imageTimestampNs,
int payload length, unchanged EvidenceCodec bytes. Its color map is reachable
within six plies from the position after ply 34, yet conflicts with the reference
continuation. The audit MUST reject, even when supplied all 117 reference SAN.
This fixture cannot be discarded as a mathematically impossible observation.
