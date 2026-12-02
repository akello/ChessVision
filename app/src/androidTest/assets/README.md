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
