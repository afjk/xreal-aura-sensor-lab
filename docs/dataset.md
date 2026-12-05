# AURA dataset v1

A capture is a directory named `capture_YYYYMMDD_HHMMSS_<UUID>`. The same Android producer serializes both recording modes. PC mode sends records over the existing authenticated ADB-forwarded connection and writes directly to the selected PC directory. Puck mode writes to app-specific external storage on the Puck's internal volume.

| File | Contents |
| --- | --- |
| metadata.json | Format `aura.dataset.v1`, UUID, mode, build, settings, clocks, start/end and completion state |
| calibration.json | Camera2 characteristics with source, native pixel space and unavailable fields |
| sensors.jsonl | Original Android sensor definitions/samples, GPS, GNSS, Android XR pose/status, power, clock pairs and loss events |
| frames.jsonl | One committed file per row, independent image sequence, camera and acquisition clocks, encoding, size and loss information |
| rgb/*.jpg | JPEG at the recorded pixel dimensions |
| depth/*.bin | Row-major little-endian DEPTH16. Low 13 bits are millimetres. Confidence code 0 is 100%, 1 is 0%, and codes 2–7 correspond to 1/7 through 6/7 |
| statistics.json | Periodic recording checkpoint and final statistics |

Metadata begins with `complete: false`. Writers publish each image before its index entry and finalize statistics before atomically replacing metadata. Interrupted directories can be inspected and recovered up to the last complete JSONL line. A clean close can still have missing samples. Inspect both statistics and the validator report.

Integer nanoseconds are decimal strings. A sample's device time is preserved. Camera2 REALTIME timestamps share the Android elapsed realtime domain. UNKNOWN timestamps are camera-specific. Reading a head pose timestamps the read, not the pose estimate. Only interpolate across measurements in a common clock domain within one tracking session and without intervening tracking loss. Paired clock readings bound PC-to-device offset and transport latency. They cannot establish fusion latency or hardware simultaneity.


## Record selection and integrity

Every frame index includes the camera ID, output dimensions, encoding, a per-stream selected frame number, capture and Android receive timestamps, and CRC32 of the exact file. A separate Camera2 frame number, crop and exposure come from a total capture result joined by the unmodified image timestamp. A bounded queue waits briefly for late results. Unmatched fields remain null. Camera-result events retain the hardware metadata for later matching. PC captures also annotate when the PC received the complete image payload. The device and PC monotonic clocks have different epochs.

The requested FPS limits delivery into the recording. The writer saves unchanged depth and confidence values at the selected cadence even when the preview suppresses duplicate ranges. Statistics distinguish rate-limited frames, frames selected but not written, queue drops, failed camera captures and unmatched capture results between received images. Callbacks outside the first/last image do not prove a loss. The hardware's own internal losses before Camera2 reports an exposure are unobservable.

Timestamp alignment in the validator compares a known-clock frame to the closest head-pose read. It reports how many frames fall between two tracking samples in the same uninterrupted XR session. The clock probes report bounds on PC monotonic minus Android elapsed time. Exposure, callback latency, XR prediction, optical calibration and actual motion must be considered when using these measurements for interpolation.

Calibration stores raw Camera2 fields with their reference, active-array rectangles and the output resolution. The static intrinsics use the Camera2 pre-correction pixel convention. Per-result changes, when exposed, are recorded in sensors.jsonl. The application does not infer optical intrinsics from a requested output width. A reported calibration is not an independent optical accuracy measurement. An extrinsic matrix maps column vectors into the named destination frame; translations are metres and quaternion components are ordered x, y, z, w. A gyro-based transform requires an explicit GYROSCOPE reference. Device-local XR pose plus time does not by itself provide the camera-to-head transform. [Camera2 characteristics](https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics)

The writer uses a bounded 8,192-entry event queue and at most eight queued images plus bounded Camera2 result matching. Disk and USB operations run on a writer thread. The local recorder checks remaining storage at each checkpoint and reserves 64 MiB. Journals are flushed regularly. A hard power loss can still discard recently buffered bytes. Inspect metadata, statistics, journal integrity and orphan files together. Puck exports copy into a staging directory before publishing the destination. The CLI never overwrites an existing exported capture.
