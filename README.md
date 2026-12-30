# X1Perf RayLab 0.7.1 — Adreno large-scene ray-query benchmark

This release continues the working 0.6.0 code and adds a larger synthetic scene so the Adreno's acceleration-structure build and ray-query path are no longer measured against a single triangle.

## What's new

- Builds one BLAS containing an indexed **64 × 64 grid (8,192 triangles)**.
- Builds one TLAS instance referencing that BLAS.
- Uploads mesh data through host-visible/coherent Vulkan buffers, then releases temporary CPU-side native buffers.
- Dispatches **1,048,576 ray queries** (16,384 invocations × 64 rays per invocation).
- Uses deterministic pseudo-random ray positions: half should hit the grid and half should miss it.
- Validates the hit count per invocation, as well as the total hit count.
- Reports BLAS/TLAS build timing, ray-query dispatch timing and effective million-rays-per-second throughput.
- Re-checks Minecraft 26.2's push-descriptor requirement using the Vulkan 1.4 `pushDescriptor` feature bit, in addition to `maxPushDescriptors`.
- Retains the Win32 external-handle audit and standalone Minecraft Vulkan physical-device checks.

## Important interpretation

This is still a **standalone Vulkan test**, not an in-game benchmark. The scene is a flat grid, not chunk meshes, blocks, entities, texture materials or a DIRT RT workload. The result is useful for checking the acceleration-structure and ray-query path with a larger primitive count; it is not a prediction of Minecraft FPS.

The test does not prove that a Fabric mod can use Minecraft's live `VkDevice`, queue, command buffer or render targets. Minecraft 26.2's Blaze3D abstraction is designed to cover graphics backends, but the public rendering surface documented by Fabric does not itself expose a standard compute dispatch API. The in-game Vulkan compute path may therefore require a carefully scoped mixin into Minecraft's Vulkan backend and must be tested against the exact 26.2 client jar. Avoid creating a second Vulkan device inside Minecraft unless a later design specifically requires it.

## Push-descriptor check correction

RayLab 0.6.0 reported push descriptors based on the Vulkan 1.4 promotion and the `maxPushDescriptors` property. Vulkan 1.4 also exposes an explicit `VkPhysicalDeviceVulkan14Features.pushDescriptor` feature bit. RayLab 0.7.0 queries that bit and requires it to be true before calling the physical-device prerequisite check a pass. This is a reporting correction; the 0.6.0 standalone ray-query test itself was unaffected.

## Route choice

The project continues with Route B as the target architecture: use Minecraft's existing Vulkan backend/device in-process where an appropriate integration hook exists. Minecraft 26.2 documents Vulkan 1.2, dynamic rendering and push descriptors as its current baseline. Fabric also cautions that mods should use Blaze3D rather than raw OpenGL so they remain backend-independent.

References:

- Minecraft 26.2 Vulkan support notes: https://www.minecraft.net/en-us/article/minecraft-java-edition-26-2
- Fabric 26.2 modding notes: https://fabricmc.net/2026/06/15/262.html
- Fabric rendering basics: https://docs.fabricmc.net/develop/rendering/basic-concepts
- Vulkan 1.4 push-descriptor promotion: https://docs.vulkan.org/refpages/latest/refpages/source/VK_KHR_push_descriptor.html

## Run on the Galaxy Book4 Edge

Requirements:

- Windows 11 ARM64
- Java 25 (already used by the earlier RayLab releases)
- Existing Gradle 9.8.2 wrapper cache from prior releases
- The Qualcomm Adreno Vulkan driver and ray-query extensions demonstrated by RayLab 0.4.0–0.6.0

Extract the ZIP, open PowerShell in the `X1Perf-RayLab-0.7.1` folder, and run:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\run-raylab.ps1
```

The launcher locates Gradle 9.8.2 in the user's wrapper cache. It saves the report as `raylab-report.txt`. The launcher keeps native-command stderr warnings from aborting PowerShell, but still checks Gradle's exit code.

No Visual Studio, CMake or C++ toolchain is required.

## Next milestone

After this benchmark is verified on the device, the next milestone should be a small Fabric 26.2 diagnostic mod that reports the selected graphics backend and inspects the live Blaze3D/Vulkan device object from inside Minecraft. Only after identifying a safe in-process handle/command submission point should the project attempt a ray-query compute dispatch in a live frame.
