# Camera regression fixture

`fxe6-upright.png`: user-provided physical board captured on HONOR VER-N49,
2026-12-02, CameraX upright pixels (480×640), no synthetic pieces or edits.
Position after 19... fxe6 in the test SAN sequence. Used only in the test APK.
Expected placement: `r5k1/p5pp/2p1pn2/8/8/2P5/P4PPP/R1BQ2K1`.

The original v2 localization fails; a 90° localization-only view passes the
unchanged geometry threshold. Nano's raw classification is not perfect:
the original replay misses c6 and invents rooks f8/f1. The guarded tracker
must nevertheless keep the confirmed history and suggest only fxe6.
See `docs/SPARSE_ACQUISITION.md` and `SparseAcquisitionDeviceTest`.

`nb6-upright.png`: first accepted CameraX upright frame from the diagnostic
restart on 2026-12-02, physical position after 21... Nb6. Expected placement:
`r5k1/p5pp/1np1p3/8/2P5/5Q2/P4PPP/R1B3K1`. Exact PNG bytes are compared on
Mac and Android; the crop uses the production fit/padding. The rotated crop
recovers all 64 labels. This is a new capture, not the missing original
per-frame image from the earlier failing session.

`g2-fresh.png`, `g2-crop.png`, `g2-fit.json`: a new opt-in CameraX capture on
2026-12-04 after e4 d5 exd5 Qxd5 Nc3 Qxg2, with the user-confirmed black queen g2.
The crop is the actual Nano classifier input, without synthetic pieces or edits.
Used only in test APK; LiteModelProbeTest reads these assets and an explicitly
supplied, hash-checked local Lite model (never included in APK).
See docs/CONFLICT_GUARD_AND_LITE.md for accuracy, timings and freshness limits.
