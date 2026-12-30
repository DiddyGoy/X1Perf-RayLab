# RayLab 0.7.1

- Fixed a host-side readback allocation failure in the 1,048,576-ray benchmark.
- The 64 KiB output readback buffer is now allocated with LWJGL `memAlloc` instead of the per-thread `MemoryStack`.
- The small mapped-pointer output holder remains on `MemoryStack`.
- The readback allocation is always released with `memFree`, including when mapping or copying fails.
- Geometry, acceleration-structure construction, dispatch size, shader and validation logic are otherwise unchanged from 0.7.0.

The 0.7.0 failure occurred at `readOutputCounts` after mesh upload and compute-pipeline creation. It was a CPU-side temporary-allocation issue, not evidence of GPU-memory exhaustion or a ray-query failure.
