# OpenCV 4.12.0

Checked 2026-11-30. Android runtime: `org.opencv:opencv:4.12.0` from Maven Central.
Apache-2.0; upstream LICENSE and COPYRIGHT are preserved here and bundled in APK assets.

Sources checked:
- https://github.com/opencv/opencv/tree/4.12.0
- https://github.com/opencv/opencv/blob/4.12.0/samples/python/lk_homography.py
- https://docs.opencv.org/4.12.0/javadoc/org/opencv/video/Video.html
- https://docs.opencv.org/4.12.0/javadoc/org/opencv/calib3d/Calib3d.html
- https://opencv.org/blog/enhanced-opencv-for-android-support-arm-performance-gains/

`VisualBoardTracker` uses the library's `goodFeaturesToTrack`, forward/backward
`calcOpticalFlowPyrLK`, RANSAC `findHomography`, and `perspectiveTransform`.
The upstream LK homography example was consulted for the algorithm, not copied.
Application-specific acceptance rules require distributed support, photometric
agreement and bounded corner motion. After occlusion the retained reference must
match the current image again; large motion requires model reacquisition.
The reference image stays fixed to avoid accumulating transforms across frames.
No runtime download or network permission is needed.

Instrumented tests use AndroidX runner 1.7.0 (test APK only):
https://developer.android.com/jetpack/androidx/releases/test#runner-1.7.0

Checked again 2026-12-04 for ADR-030. The fixed reference now also provides ORB
(1500 features, Hamming) descriptors. Mutual ratio matches and RANSAC may recover
fresh geometry after LK failure, with independent indexed checker-grid validation
using cornerSubPix. Bounds are checked before seeding. Reference transforms are
not accumulated and no descriptor match is treated as a cached observation.

Additional official references consulted (library algorithms, no sample code copied):
- https://docs.opencv.org/4.12.0/dc/dc3/tutorial_py_matcher.html
- https://docs.opencv.org/4.12.0/d1/de0/tutorial_py_feature_homography.html
