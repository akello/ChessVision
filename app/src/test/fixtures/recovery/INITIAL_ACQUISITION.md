# Recorded initial acquisition (2026-12-04)

First ten raw journal rows from game e5d54272-3852-4aad-90a3-febc9e069f9f,
run 28845b36-f348-495f-af80-24462dc9cf2f. No measured probability was modified.
Start position was confirmed on frame 10 after ALIGNING frames 8 and 9;
frames 2–7 had NO_OBSERVATION. Source code at capture: 8c28a36.
SHA-256 initial-acquisition.bin.gz:
c83ad7c32efc2b422832089ba507b23ff0475b12c777dd7430a246cf2b0e1c03

Gzip, big-endian: int count; per row long sequence/elapsedMs/wallMs/imageTimestampNs;
UTF kind/anchorFen/anchorMoves; boolean+optional UTF afterMoves/provisional;
int selectedInput/droppedCount/payloadLength; original EvidenceCodec payload.
All strings are ASCII (compatible with Java DataInputStream UTF).
The fixture contains model vectors, not camera images. See docs/INITIAL_RECORDING_START.md.
