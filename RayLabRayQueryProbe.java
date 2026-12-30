package com.x1perf.raylab;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.util.shaderc.Shaderc.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.memAddress;
import static org.lwjgl.system.MemoryUtil.memAlloc;
import static org.lwjgl.system.MemoryUtil.memCopy;
import static org.lwjgl.system.MemoryUtil.memFree;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.VK13.*;
import static org.lwjgl.vulkan.VK14.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;

/**
 * RayLab 0.7.1: benchmarks ray queries against a multi-triangle synthetic scene,
 * checks Minecraft 26.2 native-Vulkan physical-device prerequisites, and retains
 * the Vulkanite/Win32 external-handle capability audit.
 */
public final class RayLabRayQueryProbe {
    private static final String TARGET_NAME = "adreno";
    private static final int GRID_CELLS = 64;
    private static final int TRIANGLE_COUNT = GRID_CELLS * GRID_CELLS * 2;
    private static final int COMPUTE_INVOCATIONS = 16_384;
    private static final int RAYS_PER_INVOCATION = 64;
    private static final int COMPUTE_LOCAL_SIZE = 64;
    private static final int TOTAL_RAYS = COMPUTE_INVOCATIONS * RAYS_PER_INVOCATION;
    private static final int EXPECTED_HITS_PER_INVOCATION = RAYS_PER_INVOCATION / 2;
    private static final String[] REQUIRED_DEVICE_EXTENSIONS = {
            "VK_KHR_deferred_host_operations",
            "VK_KHR_acceleration_structure",
            "VK_KHR_ray_query",
            "VK_KHR_buffer_device_address"
    };

    private record GpuBuffer(long buffer, long memory, long size, long deviceAddress) {}
    private record MeshData(ByteBuffer vertexBytes, ByteBuffer indexBytes, int vertexCount, int triangleCount) {}
    private record AccelerationStructure(long handle, GpuBuffer storage, GpuBuffer scratch,
                                         long deviceAddress, long scratchAddress, long buildScratchSize) {}
    private record ComputeResources(long descriptorSetLayout, long descriptorPool, long descriptorSet,
                                    long pipelineLayout, long shaderModule, long pipeline,
                                    GpuBuffer outputBuffer) {}

    private RayLabRayQueryProbe() {}

    public static void main(String[] args) {
        StringBuilder report = new StringBuilder(12_000);
        VkInstance instance = null;
        VkDevice device = null;
        long commandPool = VK_NULL_HANDLE;
        long queryPool = VK_NULL_HANDLE;
        ComputeResources computeResources = null;
        List<GpuBuffer> buffers = new ArrayList<>();
        List<Long> accelerationStructures = new ArrayList<>();
        boolean vulkanLoaded = false;
        int exitCode = 0;

        line(report, "X1Perf RayLab 0.7.1 - Adreno large-scene ray-query benchmark");
        line(report, "Generated: " + Instant.now());
        line(report, "Java: " + System.getProperty("java.version"));
        line(report, "OS: " + System.getProperty("os.name") + " / " + System.getProperty("os.arch"));
        line(report, "Geometry: " + GRID_CELLS + "x" + GRID_CELLS + " quad grid, " + TRIANGLE_COUNT + " indexed triangles, one TLAS instance");
        line(report, "Ray workload: " + TOTAL_RAYS + " rays (" + COMPUTE_INVOCATIONS + " invocations x " + RAYS_PER_INVOCATION + " rays)");
        line(report, "Ray pattern: deterministic pseudo-random positions; 50% inside grid, 50% outside");
        line(report, "");

        try {
            int loaderVersion = VK.getInstanceVersionSupported();
            vulkanLoaded = true;
            line(report, "Vulkan loader API: " + version(loaderVersion));

            try (MemoryStack stack = stackPush()) {
                VkApplicationInfo app = VkApplicationInfo.calloc(stack)
                        .sType$Default()
                        .pApplicationName(stack.UTF8("X1Perf RayLab 0.7.1"))
                        .applicationVersion(1)
                        .pEngineName(stack.UTF8("X1Perf RayLab"))
                        .engineVersion(1)
                        .apiVersion(Math.min(loaderVersion, VK_API_VERSION_1_4));

                VkInstanceCreateInfo instanceInfo = VkInstanceCreateInfo.calloc(stack)
                        .sType$Default()
                        .pApplicationInfo(app);
                PointerBuffer pInstance = stack.mallocPointer(1);
                check(vkCreateInstance(instanceInfo, null, pInstance), "vkCreateInstance");
                instance = new VkInstance(pInstance.get(0), instanceInfo);

                VkPhysicalDevice physical = selectQualcommAdreno(instance, stack, report);
                if (physical == null) {
                    throw new IllegalStateException("Native Qualcomm Adreno Vulkan device was not found. No fallback device was selected.");
                }

                Set<String> availableExtensions = enumerateDeviceExtensions(physical, stack);
                for (String extension : REQUIRED_DEVICE_EXTENSIONS) {
                    if (!availableExtensions.contains(extension)) {
                        throw new IllegalStateException("Required device extension is missing: " + extension);
                    }
                }

                VkPhysicalDeviceRayQueryFeaturesKHR supportedRayQuery = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack)
                        .sType$Default();
                VkPhysicalDeviceAccelerationStructureFeaturesKHR supportedAcceleration = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                        .sType$Default();
                VkPhysicalDeviceBufferDeviceAddressFeatures supportedAddress = VkPhysicalDeviceBufferDeviceAddressFeatures.calloc(stack)
                        .sType$Default();
                VkPhysicalDeviceFeatures2 supported = VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType$Default()
                        .pNext(supportedRayQuery.address());
                supportedRayQuery.pNext(supportedAcceleration.address());
                supportedAcceleration.pNext(supportedAddress.address());
                vkGetPhysicalDeviceFeatures2(physical, supported);

                line(report, "Feature support:");
                line(report, "  rayQuery = " + supportedRayQuery.rayQuery());
                line(report, "  accelerationStructure = " + supportedAcceleration.accelerationStructure());
                line(report, "  bufferDeviceAddress = " + supportedAddress.bufferDeviceAddress());
                if (!supportedRayQuery.rayQuery() || !supportedAcceleration.accelerationStructure() || !supportedAddress.bufferDeviceAddress()) {
                    throw new IllegalStateException("One or more required ray-query features are not supported.");
                }

                VkPhysicalDeviceProperties physicalProperties = VkPhysicalDeviceProperties.calloc(stack);
                vkGetPhysicalDeviceProperties(physical, physicalProperties);
                reportVulkaniteCompatibility(physical, availableExtensions, physicalProperties.apiVersion(),
                        supportedRayQuery.rayQuery(), supportedAcceleration.accelerationStructure(),
                        supportedAddress.bufferDeviceAddress(), stack, report);
                reportMinecraftVulkanCompatibility(physical, availableExtensions, physicalProperties.apiVersion(), stack, report);
                float timestampPeriod = physicalProperties.limits().timestampPeriod();

                VkPhysicalDeviceAccelerationStructurePropertiesKHR accelerationProperties = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack)
                        .sType$Default();
                VkPhysicalDeviceProperties2 properties2 = VkPhysicalDeviceProperties2.calloc(stack)
                        .sType$Default()
                        .pNext(accelerationProperties.address());
                vkGetPhysicalDeviceProperties2(physical, properties2);
                int scratchAlignment = Math.max(1, accelerationProperties.minAccelerationStructureScratchOffsetAlignment());
                line(report, "Acceleration-structure scratch alignment: " + scratchAlignment + " bytes");
                line(report, "GPU timestamp period: " + timestampPeriod + " ns/tick");

                IntBuffer queueFamilyCount = stack.ints(0);
                vkGetPhysicalDeviceQueueFamilyProperties(physical, queueFamilyCount, null);
                VkQueueFamilyProperties.Buffer queueFamilies = VkQueueFamilyProperties.calloc(queueFamilyCount.get(0), stack);
                vkGetPhysicalDeviceQueueFamilyProperties(physical, queueFamilyCount, queueFamilies);
                int queueFamily = findTimestampGraphicsComputeQueue(queueFamilies);
                if (queueFamily < 0) throw new IllegalStateException("No graphics+compute queue with timestamp support was found.");
                int timestampValidBits = queueFamilies.get(queueFamily).timestampValidBits();
                line(report, "Selected queue family: " + queueFamily + " (timestampValidBits=" + timestampValidBits + ")");

                FloatBuffer queuePriority = stack.floats(1.0f);
                VkDeviceQueueCreateInfo.Buffer queueCreateInfos = VkDeviceQueueCreateInfo.calloc(1, stack);
                queueCreateInfos.get(0)
                        .sType$Default()
                        .queueFamilyIndex(queueFamily)
                        .pQueuePriorities(queuePriority);

                PointerBuffer enabledExtensions = stack.mallocPointer(REQUIRED_DEVICE_EXTENSIONS.length);
                for (String extension : REQUIRED_DEVICE_EXTENSIONS) {
                    enabledExtensions.put(memAddress(stack.UTF8(extension)));
                }
                enabledExtensions.flip();

                VkPhysicalDeviceRayQueryFeaturesKHR enableRayQuery = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack)
                        .sType$Default().rayQuery(true);
                VkPhysicalDeviceAccelerationStructureFeaturesKHR enableAcceleration = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                        .sType$Default().accelerationStructure(true);
                VkPhysicalDeviceBufferDeviceAddressFeatures enableAddress = VkPhysicalDeviceBufferDeviceAddressFeatures.calloc(stack)
                        .sType$Default().bufferDeviceAddress(true);
                enableRayQuery.pNext(enableAcceleration.address());
                enableAcceleration.pNext(enableAddress.address());

                VkDeviceCreateInfo deviceCreateInfo = VkDeviceCreateInfo.calloc(stack)
                        .sType$Default()
                        .pNext(enableRayQuery.address())
                        .pQueueCreateInfos(queueCreateInfos)
                        .ppEnabledExtensionNames(enabledExtensions);
                PointerBuffer pDevice = stack.mallocPointer(1);
                check(vkCreateDevice(physical, deviceCreateInfo, null, pDevice), "vkCreateDevice");
                device = new VkDevice(pDevice.get(0), physical, deviceCreateInfo);
                line(report, "Logical device: CREATED");
                line(report, "Enabled: rayQuery, accelerationStructure, bufferDeviceAddress");

                PointerBuffer pQueue = stack.mallocPointer(1);
                vkGetDeviceQueue(device, queueFamily, 0, pQueue);
                VkQueue queue = new VkQueue(pQueue.get(0), device);
                if (queue.address() == VK_NULL_HANDLE) throw new IllegalStateException("Device queue is null.");
                line(report, "Device queue: acquired");

                VkPhysicalDeviceMemoryProperties memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack);
                vkGetPhysicalDeviceMemoryProperties(physical, memoryProperties);

                // A 64x64 tiled plane creates 8,192 indexed triangles in one BLAS.
                // Rays target deterministic pseudo-random points across this grid.
                MeshData mesh = createGridMesh();
                ByteBuffer vertexBytes = mesh.vertexBytes();
                ByteBuffer indexBytes = mesh.indexBytes();
                GpuBuffer vertexBuffer;
                GpuBuffer indexBuffer;
                int meshInputBytes = vertexBytes.remaining() + indexBytes.remaining();

                int inputUsage = VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR
                        | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
                try {
                    vertexBuffer = createBuffer(device, physical, memoryProperties, vertexBytes.remaining(), inputUsage,
                            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, stack, buffers, "vertex buffer");
                    uploadBuffer(device, vertexBuffer, vertexBytes, stack, "vertex buffer");
                    indexBuffer = createBuffer(device, physical, memoryProperties, indexBytes.remaining(), inputUsage,
                            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, stack, buffers, "index buffer");
                    uploadBuffer(device, indexBuffer, indexBytes, stack, "index buffer");
                } finally {
                    memFree(vertexBytes);
                    memFree(indexBytes);
                }
                line(report, "Mesh upload: PASS (" + mesh.vertexCount() + " vertices, " + mesh.triangleCount()
                        + " triangles, " + meshInputBytes + " input bytes)");

                VkAccelerationStructureGeometryTrianglesDataKHR triangles = VkAccelerationStructureGeometryTrianglesDataKHR.calloc(stack)
                        .sType$Default()
                        .vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
                        .vertexStride(3L * Float.BYTES)
                        .maxVertex(mesh.vertexCount() - 1)
                        .indexType(VK_INDEX_TYPE_UINT32);
                triangles.vertexData(address -> address.deviceAddress(vertexBuffer.deviceAddress()));
                triangles.indexData(address -> address.deviceAddress(indexBuffer.deviceAddress()));

                VkAccelerationStructureGeometryKHR.Buffer blasGeometries = VkAccelerationStructureGeometryKHR.calloc(1, stack);
                blasGeometries.get(0)
                        .sType$Default()
                        .geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                        .flags(VK_GEOMETRY_OPAQUE_BIT_KHR)
                        .geometry(data -> data.triangles(triangles));

                VkAccelerationStructureBuildGeometryInfoKHR.Buffer blasSizeInfo = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
                blasSizeInfo.get(0)
                        .sType$Default()
                        .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .geometryCount(1)
                        .pGeometries(blasGeometries);
                VkAccelerationStructureBuildSizesInfoKHR blasSizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                        .sType$Default();
                vkGetAccelerationStructureBuildSizesKHR(device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                        blasSizeInfo.get(0), stack.ints(TRIANGLE_COUNT), blasSizes);

                AccelerationStructure blas = createAccelerationStructure(device, memoryProperties, blasSizes,
                        VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, scratchAlignment, stack, buffers, accelerationStructures, "BLAS");
                line(report, "BLAS allocation: " + blasSizes.accelerationStructureSize() + " bytes");
                line(report, "BLAS scratch requirement: " + blasSizes.buildScratchSize() + " bytes");

                // Instance references the BLAS through its device address. VkAccelerationStructureInstanceKHR is 64 bytes.
                ByteBuffer instanceBytes = stack.malloc(64).order(ByteOrder.nativeOrder());
                instanceBytes.putFloat(1).putFloat(0).putFloat(0).putFloat(0);
                instanceBytes.putFloat(0).putFloat(1).putFloat(0).putFloat(0);
                instanceBytes.putFloat(0).putFloat(0).putFloat(1).putFloat(0);
                instanceBytes.putInt(0xFF000000); // customIndex=0, mask=0xFF
                instanceBytes.putInt(0);          // SBT record offset=0, flags=0
                instanceBytes.putLong(blas.deviceAddress());
                instanceBytes.flip();
                GpuBuffer instanceBuffer = createBuffer(device, physical, memoryProperties, 64, inputUsage,
                        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, stack, buffers, "TLAS instance buffer");
                uploadBuffer(device, instanceBuffer, instanceBytes, stack, "TLAS instance buffer");

                VkAccelerationStructureGeometryInstancesDataKHR instancesData = VkAccelerationStructureGeometryInstancesDataKHR.calloc(stack)
                        .sType$Default()
                        .arrayOfPointers(false);
                instancesData.data(address -> address.deviceAddress(instanceBuffer.deviceAddress()));
                VkAccelerationStructureGeometryKHR.Buffer tlasGeometries = VkAccelerationStructureGeometryKHR.calloc(1, stack);
                tlasGeometries.get(0)
                        .sType$Default()
                        .geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR)
                        .flags(0)
                        .geometry(data -> data.instances(instancesData));

                VkAccelerationStructureBuildGeometryInfoKHR.Buffer tlasSizeInfo = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
                tlasSizeInfo.get(0)
                        .sType$Default()
                        .type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .geometryCount(1)
                        .pGeometries(tlasGeometries);
                VkAccelerationStructureBuildSizesInfoKHR tlasSizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                        .sType$Default();
                vkGetAccelerationStructureBuildSizesKHR(device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                        tlasSizeInfo.get(0), stack.ints(1), tlasSizes);

                AccelerationStructure tlas = createAccelerationStructure(device, memoryProperties, tlasSizes,
                        VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, scratchAlignment, stack, buffers, accelerationStructures, "TLAS");
                line(report, "TLAS allocation: " + tlasSizes.accelerationStructureSize() + " bytes");
                line(report, "TLAS scratch requirement: " + tlasSizes.buildScratchSize() + " bytes");

                VkCommandPoolCreateInfo commandPoolInfo = VkCommandPoolCreateInfo.calloc(stack)
                        .sType$Default()
                        .flags(VK_COMMAND_POOL_CREATE_TRANSIENT_BIT)
                        .queueFamilyIndex(queueFamily);
                LongBuffer pCommandPool = stack.mallocLong(1);
                check(vkCreateCommandPool(device, commandPoolInfo, null, pCommandPool), "vkCreateCommandPool");
                commandPool = pCommandPool.get(0);

                computeResources = createComputeResources(device, tlas, memoryProperties, stack, buffers, report);

                VkQueryPoolCreateInfo queryPoolInfo = VkQueryPoolCreateInfo.calloc(stack)
                        .sType$Default()
                        .queryType(VK_QUERY_TYPE_TIMESTAMP)
                        .queryCount(6);
                LongBuffer pQueryPool = stack.mallocLong(1);
                check(vkCreateQueryPool(device, queryPoolInfo, null, pQueryPool), "vkCreateQueryPool");
                queryPool = pQueryPool.get(0);

                VkCommandBufferAllocateInfo commandAllocateInfo = VkCommandBufferAllocateInfo.calloc(stack)
                        .sType$Default()
                        .commandPool(commandPool)
                        .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                        .commandBufferCount(1);
                PointerBuffer pCommandBuffer = stack.mallocPointer(1);
                check(vkAllocateCommandBuffers(device, commandAllocateInfo, pCommandBuffer), "vkAllocateCommandBuffers");
                VkCommandBuffer commandBuffer = new VkCommandBuffer(pCommandBuffer.get(0), device);

                VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                        .sType$Default()
                        .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
                check(vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer");
                vkCmdResetQueryPool(commandBuffer, queryPool, 0, 6);

                vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, queryPool, 0);
                recordBuild(commandBuffer, blas, blasSizeInfo, TRIANGLE_COUNT, stack, "BLAS");
                vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, queryPool, 1);

                VkMemoryBarrier.Buffer asBarrier = VkMemoryBarrier.calloc(1, stack);
                asBarrier.get(0)
                        .sType$Default()
                        .srcAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR)
                        .dstAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
                vkCmdPipelineBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        0, asBarrier, null, null);

                vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, queryPool, 2);
                recordBuild(commandBuffer, tlas, tlasSizeInfo, 1, stack, "TLAS");
                vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, queryPool, 3);

                // Make the completed TLAS visible to ray-query operations in the compute stage.
                VkMemoryBarrier.Buffer tlasToComputeBarrier = VkMemoryBarrier.calloc(1, stack);
                tlasToComputeBarrier.get(0)
                        .sType$Default()
                        .srcAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR)
                        .dstAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
                vkCmdPipelineBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        0, tlasToComputeBarrier, null, null);

                vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, queryPool, 4);
                vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE, computeResources.pipeline());
                vkCmdBindDescriptorSets(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE,
                        computeResources.pipelineLayout(), 0, stack.longs(computeResources.descriptorSet()), null);
                int workgroups = (COMPUTE_INVOCATIONS + COMPUTE_LOCAL_SIZE - 1) / COMPUTE_LOCAL_SIZE;
                vkCmdDispatch(commandBuffer, workgroups, 1, 1);
                vkCmdWriteTimestamp(commandBuffer, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, queryPool, 5);

                // Make shader writes available to host reads after queue completion.
                VkMemoryBarrier.Buffer computeToHostBarrier = VkMemoryBarrier.calloc(1, stack);
                computeToHostBarrier.get(0)
                        .sType$Default()
                        .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_HOST_READ_BIT);
                vkCmdPipelineBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_PIPELINE_STAGE_HOST_BIT,
                        0, computeToHostBarrier, null, null);

                check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");

                PointerBuffer pCommandBuffers = stack.mallocPointer(1).put(commandBuffer.address());
                pCommandBuffers.flip();
                VkSubmitInfo.Buffer submitInfo = VkSubmitInfo.calloc(1, stack);
                submitInfo.get(0).sType$Default().pCommandBuffers(pCommandBuffers);
                check(vkQueueSubmit(queue, submitInfo, VK_NULL_HANDLE), "vkQueueSubmit");
                check(vkQueueWaitIdle(queue), "vkQueueWaitIdle");

                LongBuffer timestampValues = stack.mallocLong(6);
                check(vkGetQueryPoolResults(device, queryPool, 0, 6, timestampValues, Long.BYTES,
                        VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT), "vkGetQueryPoolResults");
                long mask = timestampValidBits >= 64 ? -1L : ((1L << timestampValidBits) - 1L);
                long blasStart = timestampValues.get(0) & mask;
                long blasEnd = timestampValues.get(1) & mask;
                long tlasStart = timestampValues.get(2) & mask;
                long tlasEnd = timestampValues.get(3) & mask;
                long rayStart = timestampValues.get(4) & mask;
                long rayEnd = timestampValues.get(5) & mask;
                long blasTicks = (blasEnd - blasStart) & mask;
                long tlasTicks = (tlasEnd - tlasStart) & mask;
                long rayTicks = (rayEnd - rayStart) & mask;
                double blasMs = blasTicks * (double) timestampPeriod / 1_000_000.0;
                double tlasMs = tlasTicks * (double) timestampPeriod / 1_000_000.0;
                double rayMs = rayTicks * (double) timestampPeriod / 1_000_000.0;

                int[] hitCounts = readOutputCounts(device, computeResources.outputBuffer(), COMPUTE_INVOCATIONS, stack);
                int invalidResults = 0;
                int totalObservedHits = 0;
                for (int count : hitCounts) {
                    totalObservedHits += count;
                    if (count != EXPECTED_HITS_PER_INVOCATION) invalidResults++;
                }

                long blasAddress = getAccelerationStructureAddress(device, blas.handle(), stack);
                long tlasAddress = getAccelerationStructureAddress(device, tlas.handle(), stack);
                line(report, "");
                line(report, "BLAS build: PASS");
                line(report, "  device address: 0x" + Long.toUnsignedString(blasAddress, 16));
                line(report, "  timestamp start (masked): " + blasStart);
                line(report, "  timestamp end (masked): " + blasEnd);
                line(report, "  GPU timestamp delta ticks: " + blasTicks);
                line(report, "  GPU build interval: " + String.format(Locale.ROOT, "%.6f ms", blasMs));
                line(report, "TLAS build: PASS");
                line(report, "  device address: 0x" + Long.toUnsignedString(tlasAddress, 16));
                line(report, "  timestamp start (masked): " + tlasStart);
                line(report, "  timestamp end (masked): " + tlasEnd);
                line(report, "  GPU timestamp delta ticks: " + tlasTicks);
                line(report, "  GPU build interval: " + String.format(Locale.ROOT, "%.6f ms", tlasMs));
                line(report, "Ray-query compute dispatch: SUBMITTED");
                line(report, "  invocations: " + COMPUTE_INVOCATIONS);
                line(report, "  workgroups: " + workgroups);
                line(report, "  rays per invocation: " + RAYS_PER_INVOCATION);
                line(report, "  total ray queries: " + TOTAL_RAYS);
                line(report, "  GPU timestamp start (masked): " + rayStart);
                line(report, "  GPU timestamp end (masked): " + rayEnd);
                line(report, "  GPU timestamp delta ticks: " + rayTicks);
                line(report, "  GPU dispatch interval: " + String.format(Locale.ROOT, "%.6f ms", rayMs));
                double millionRaysPerSecond = rayMs > 0.0 ? TOTAL_RAYS / (rayMs * 1000.0) : 0.0;
                line(report, "  effective ray-query rate: " + String.format(Locale.ROOT, "%.3f million rays/s", millionRaysPerSecond));
                line(report, "Ray-query result validation: " + (invalidResults == 0 ? "PASS" : "FAIL"));
                line(report, "  expected hits per invocation: " + EXPECTED_HITS_PER_INVOCATION);
                line(report, "  observed total hits: " + totalObservedHits);
                line(report, "  expected total hits: " + (COMPUTE_INVOCATIONS * EXPECTED_HITS_PER_INVOCATION));
                line(report, "  invocations with unexpected hit counts: " + invalidResults);
                line(report, "");
                if (invalidResults != 0) {
                    throw new IllegalStateException("Ray-query result validation failed for " + invalidResults + " invocations.");
                }
                if (rayTicks == 0) {
                    throw new IllegalStateException("Ray-query dispatch timestamp interval was zero; refusing to report a throughput result.");
                }
                line(report, "RESULT: PASS - multi-triangle BLAS/TLAS built, rayQueryEXT compute shader dispatched, and hit/miss output validated on the native Qualcomm Vulkan device.");
                line(report, "LIMIT: this is a synthetic planar grid and repeated-ray workload, not Minecraft chunk geometry or a measure of shader-pack performance.");
                line(report, "INTEROP LIMIT: Vulkan external-handle properties are capability queries only; no OpenGL import/export or Minecraft rendering context was created.");
            }
        } catch (Throwable error) {
            exitCode = 1;
            line(report, "");
            line(report, "ERROR: " + error.getClass().getName() + ": " + error.getMessage());
            StackTraceElement[] frames = error.getStackTrace();
            for (int i = 0; i < Math.min(frames.length, 28); i++) line(report, "  at " + frames[i]);
            if (frames.length > 28) line(report, "  ... stack trace truncated ...");
        } finally {
            if (device != null) {
                vkDeviceWaitIdle(device);
                if (computeResources != null) {
                    if (computeResources.pipeline() != VK_NULL_HANDLE) vkDestroyPipeline(device, computeResources.pipeline(), null);
                    if (computeResources.pipelineLayout() != VK_NULL_HANDLE) vkDestroyPipelineLayout(device, computeResources.pipelineLayout(), null);
                    if (computeResources.descriptorPool() != VK_NULL_HANDLE) vkDestroyDescriptorPool(device, computeResources.descriptorPool(), null);
                    if (computeResources.descriptorSetLayout() != VK_NULL_HANDLE) vkDestroyDescriptorSetLayout(device, computeResources.descriptorSetLayout(), null);
                    if (computeResources.shaderModule() != VK_NULL_HANDLE) vkDestroyShaderModule(device, computeResources.shaderModule(), null);
                }
                for (long accelerationStructure : accelerationStructures) {
                    if (accelerationStructure != VK_NULL_HANDLE) vkDestroyAccelerationStructureKHR(device, accelerationStructure, null);
                }
                for (GpuBuffer buffer : buffers) {
                    if (buffer.buffer() != VK_NULL_HANDLE) vkDestroyBuffer(device, buffer.buffer(), null);
                    if (buffer.memory() != VK_NULL_HANDLE) vkFreeMemory(device, buffer.memory(), null);
                }
                if (queryPool != VK_NULL_HANDLE) vkDestroyQueryPool(device, queryPool, null);
                if (commandPool != VK_NULL_HANDLE) vkDestroyCommandPool(device, commandPool, null);
                vkDestroyDevice(device, null);
            }
            if (instance != null) vkDestroyInstance(instance, null);
            if (vulkanLoaded) VK.destroy();
        }

        String output = report.toString();
        System.out.print(output);
        try {
            Path reportPath = Path.of("raylab-report.txt").toAbsolutePath();
            Files.writeString(reportPath, output);
            System.out.println("Report saved to: " + reportPath);
        } catch (IOException ioError) {
            System.err.println("Could not save raylab-report.txt: " + ioError.getMessage());
            exitCode = Math.max(exitCode, 1);
        }
        if (exitCode != 0) System.exit(exitCode);
    }


    private static MeshData createGridMesh() {
        int side = GRID_CELLS + 1;
        int vertexCount = side * side;
        int indexCount = TRIANGLE_COUNT * 3;
        ByteBuffer vertices = memAlloc(Math.multiplyExact(vertexCount, 3 * Float.BYTES))
                .order(ByteOrder.nativeOrder());
        for (int y = 0; y <= GRID_CELLS; y++) {
            float py = -1.0f + (2.0f * y / GRID_CELLS);
            for (int x = 0; x <= GRID_CELLS; x++) {
                float px = -1.0f + (2.0f * x / GRID_CELLS);
                vertices.putFloat(px).putFloat(py).putFloat(0.0f);
            }
        }
        vertices.flip();

        ByteBuffer indices = memAlloc(Math.multiplyExact(indexCount, Integer.BYTES))
                .order(ByteOrder.nativeOrder());
        for (int y = 0; y < GRID_CELLS; y++) {
            for (int x = 0; x < GRID_CELLS; x++) {
                int p00 = y * side + x;
                int p10 = p00 + 1;
                int p01 = p00 + side;
                int p11 = p01 + 1;
                // Two consistently wound triangles per cell, facing +Z.
                indices.putInt(p00).putInt(p10).putInt(p11);
                indices.putInt(p00).putInt(p11).putInt(p01);
            }
        }
        indices.flip();
        return new MeshData(vertices, indices, vertexCount, TRIANGLE_COUNT);
    }

    private static ComputeResources createComputeResources(
            VkDevice device,
            AccelerationStructure tlas,
            VkPhysicalDeviceMemoryProperties memoryProperties,
            MemoryStack stack,
            List<GpuBuffer> buffers,
            StringBuilder report) {
        GpuBuffer output = createBuffer(device, null, memoryProperties,
                (long) COMPUTE_INVOCATIONS * Integer.BYTES,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                stack, buffers, "ray-query output buffer");

        long shaderModule = createRayQueryShaderModule(device, stack, report);

        VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
        bindings.get(0)
                .binding(0)
                .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                .descriptorCount(1)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
        bindings.get(1)
                .binding(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);

        VkDescriptorSetLayoutCreateInfo layoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType$Default()
                .pBindings(bindings);
        LongBuffer pLayout = stack.mallocLong(1);
        check(vkCreateDescriptorSetLayout(device, layoutInfo, null, pLayout), "vkCreateDescriptorSetLayout");
        long descriptorSetLayout = pLayout.get(0);

        VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
        poolSizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
        poolSizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
        VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                .sType$Default()
                .maxSets(1)
                .pPoolSizes(poolSizes);
        LongBuffer pPool = stack.mallocLong(1);
        check(vkCreateDescriptorPool(device, poolInfo, null, pPool), "vkCreateDescriptorPool");
        long descriptorPool = pPool.get(0);

        VkDescriptorSetAllocateInfo setAllocateInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType$Default()
                .descriptorPool(descriptorPool)
                .pSetLayouts(stack.longs(descriptorSetLayout));
        LongBuffer pDescriptorSet = stack.mallocLong(1);
        check(vkAllocateDescriptorSets(device, setAllocateInfo, pDescriptorSet), "vkAllocateDescriptorSets");
        long descriptorSet = pDescriptorSet.get(0);

        VkWriteDescriptorSetAccelerationStructureKHR asDescriptor = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
                .sType$Default()
                .pAccelerationStructures(stack.longs(tlas.handle()))
                .accelerationStructureCount(1);
        VkDescriptorBufferInfo.Buffer outputInfo = VkDescriptorBufferInfo.calloc(1, stack);
        outputInfo.get(0).buffer(output.buffer()).offset(0).range(output.size());

        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
        writes.get(0)
                .sType$Default()
                .pNext(asDescriptor.address())
                .dstSet(descriptorSet)
                .dstBinding(0)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR);
        writes.get(1)
                .sType$Default()
                .dstSet(descriptorSet)
                .dstBinding(1)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .pBufferInfo(outputInfo);
        vkUpdateDescriptorSets(device, writes, null);

        VkPipelineLayoutCreateInfo pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType$Default()
                .pSetLayouts(stack.longs(descriptorSetLayout));
        LongBuffer pPipelineLayout = stack.mallocLong(1);
        check(vkCreatePipelineLayout(device, pipelineLayoutInfo, null, pPipelineLayout), "vkCreatePipelineLayout");
        long pipelineLayout = pPipelineLayout.get(0);

        VkPipelineShaderStageCreateInfo stageInfo = VkPipelineShaderStageCreateInfo.calloc(stack)
                .sType$Default()
                .stage(VK_SHADER_STAGE_COMPUTE_BIT)
                .module(shaderModule)
                .pName(stack.UTF8("main"));
        VkComputePipelineCreateInfo.Buffer pipelineInfo = VkComputePipelineCreateInfo.calloc(1, stack);
        pipelineInfo.get(0)
                .sType$Default()
                .stage(stageInfo)
                .layout(pipelineLayout)
                .basePipelineIndex(-1);
        LongBuffer pPipeline = stack.mallocLong(1);
        check(vkCreateComputePipelines(device, VK_NULL_HANDLE, pipelineInfo, null, pPipeline), "vkCreateComputePipelines");
        long pipeline = pPipeline.get(0);

        line(report, "Compute pipeline: CREATED");
        line(report, "  descriptor set: TLAS + storage output buffer");
        line(report, "  shader: GLSL rayQueryEXT compiled to SPIR-V by LWJGL shaderc");
        line(report, "  local size: " + COMPUTE_LOCAL_SIZE);
        return new ComputeResources(descriptorSetLayout, descriptorPool, descriptorSet,
                pipelineLayout, shaderModule, pipeline, output);
    }

    private static long createRayQueryShaderModule(VkDevice device, MemoryStack stack, StringBuilder report) {
        String source = """
                #version 460
                #extension GL_EXT_ray_query : require
                layout(local_size_x = 64, local_size_y = 1, local_size_z = 1) in;
                layout(set = 0, binding = 0) uniform accelerationStructureEXT sceneAS;
                layout(set = 0, binding = 1, std430) buffer OutputBuffer { uint hitCounts[]; } outputData;
                uint hash32(uint value) {
                    value = value * 747796405u + 2891336453u;
                    uint word = ((value >> ((value >> 28u) + 4u)) ^ value) * 277803737u;
                    return (word >> 22u) ^ word;
                }
                void main() {
                    uint invocation = gl_GlobalInvocationID.x;
                    uint hitCount = 0u;
                    for (uint rayIndex = 0u; rayIndex < 64u; ++rayIndex) {
                        uint globalRay = invocation * 64u + rayIndex;
                        uint hx = hash32(globalRay * 2u + 1u);
                        uint hy = hash32(globalRay * 2u + 2u);
                        float fx = float(hx & 0x00FFFFFFu) / 16777215.0;
                        float fy = float(hy & 0x00FFFFFFu) / 16777215.0;
                        bool shouldHit = (globalRay & 1u) == 0u;
                        float rayX = shouldHit ? mix(-0.98, 0.98, fx) : mix(1.5, 2.5, fx);
                        float rayY = mix(-0.98, 0.98, fy);
                        vec3 origin = vec3(rayX, rayY, -2.0);
                        rayQueryEXT query;
                        rayQueryInitializeEXT(query, sceneAS, gl_RayFlagsOpaqueEXT, 0xFFu,
                                              origin, 0.001, vec3(0.0, 0.0, 1.0), 10.0);
                        while (rayQueryProceedEXT(query)) { }
                        uint intersectionType = rayQueryGetIntersectionTypeEXT(query, true);
                        if (intersectionType != gl_RayQueryCommittedIntersectionNoneEXT) {
                            hitCount++;
                        }
                    }
                    outputData.hitCounts[invocation] = hitCount;
                }
                """;

        long compiler = shaderc_compiler_initialize();
        if (compiler == 0) throw new IllegalStateException("shaderc_compiler_initialize returned null.");
        long options = 0;
        long compilation = 0;
        try {
            options = shaderc_compile_options_initialize();
            if (options == 0) throw new IllegalStateException("shaderc_compile_options_initialize returned null.");
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            compilation = shaderc_compile_into_spv(compiler, source, shaderc_compute_shader,
                    "raylab_rayquery.comp", "main", options);
            if (compilation == 0) throw new IllegalStateException("shaderc_compile_into_spv returned null.");
            int status = shaderc_result_get_compilation_status(compilation);
            if (status != shaderc_compilation_status_success) {
                throw new IllegalStateException("Ray-query GLSL compilation failed: " + shaderc_result_get_error_message(compilation));
            }
            ByteBuffer spirv = shaderc_result_get_bytes(compilation, shaderc_result_get_length(compilation));
            if (spirv == null || !spirv.hasRemaining() || (spirv.remaining() & 3) != 0) {
                throw new IllegalStateException("shaderc returned an empty or malformed SPIR-V module.");
            }
            VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack)
                    .sType$Default()
                    .pCode(spirv);
            LongBuffer pModule = stack.mallocLong(1);
            check(vkCreateShaderModule(device, moduleInfo, null, pModule), "vkCreateShaderModule(ray-query compute shader)");
            line(report, "Ray-query shader compilation: PASS (" + spirv.remaining() + " SPIR-V bytes)");
            return pModule.get(0);
        } finally {
            if (compilation != 0) shaderc_result_release(compilation);
            if (options != 0) shaderc_compile_options_release(options);
            shaderc_compiler_release(compiler);
        }
    }

    private static int[] readOutputCounts(VkDevice device, GpuBuffer output, int count, MemoryStack stack) {
        int byteCount = Math.multiplyExact(count, Integer.BYTES);
        // The large-scene workload needs 64 KiB for readback, which can exceed LWJGL's
        // default per-thread MemoryStack capacity after Vulkan setup allocations.
        // Keep only the tiny mapped-pointer holder on MemoryStack; allocate the
        // readback byte buffer from the native heap and always release it.
        ByteBuffer hostBytes = memAlloc(byteCount).order(ByteOrder.nativeOrder());
        try {
            PointerBuffer mapped = stack.mallocPointer(1);
            check(vkMapMemory(device, output.memory(), 0, byteCount, 0, mapped), "vkMapMemory(ray-query output)");
            try {
                memCopy(mapped.get(0), memAddress(hostBytes), byteCount);
            } finally {
                vkUnmapMemory(device, output.memory());
            }
            IntBuffer values = hostBytes.asIntBuffer();
            int[] result = new int[count];
            for (int i = 0; i < count; i++) result[i] = values.get(i);
            return result;
        } finally {
            memFree(hostBytes);
        }
    }

    private static AccelerationStructure createAccelerationStructure(
            VkDevice device,
            VkPhysicalDeviceMemoryProperties memoryProperties,
            VkAccelerationStructureBuildSizesInfoKHR sizes,
            int type,
            int scratchAlignment,
            MemoryStack stack,
            List<GpuBuffer> buffers,
            List<Long> accelerationStructures,
            String label) {
        GpuBuffer storage = createBuffer(device, null, memoryProperties,
                sizes.accelerationStructureSize(),
                VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, stack, buffers, label + " storage");

        VkAccelerationStructureCreateInfoKHR createInfo = VkAccelerationStructureCreateInfoKHR.calloc(stack)
                .sType$Default()
                .buffer(storage.buffer())
                .offset(0)
                .size(sizes.accelerationStructureSize())
                .type(type);
        long[] pHandle = new long[1];
        check(vkCreateAccelerationStructureKHR(device, createInfo, null, pHandle), "vkCreateAccelerationStructureKHR(" + label + ")");
        long handle = pHandle[0];
        accelerationStructures.add(handle);

        long rawScratchSize = Math.max(1L, sizes.buildScratchSize());
        GpuBuffer scratch = createBuffer(device, null, memoryProperties,
                rawScratchSize + Math.max(1, scratchAlignment),
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, stack, buffers, label + " scratch");
        long alignedScratchAddress = alignUp(scratch.deviceAddress(), scratchAlignment);
        long scratchOffset = alignedScratchAddress - scratch.deviceAddress();
        if (scratchOffset + rawScratchSize > scratch.size()) {
            throw new IllegalStateException(label + " scratch allocation is too small after address alignment.");
        }

        long address = getAccelerationStructureAddress(device, handle, stack);
        return new AccelerationStructure(handle, storage, scratch, address, alignedScratchAddress, rawScratchSize);
    }

    private static void recordBuild(VkCommandBuffer commandBuffer,
                                    AccelerationStructure accelerationStructure,
                                    VkAccelerationStructureBuildGeometryInfoKHR.Buffer sizeInfo,
                                    int primitiveCount,
                                    MemoryStack stack,
                                    String label) {
        VkAccelerationStructureBuildGeometryInfoKHR.Buffer buildInfo = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
        buildInfo.get(0).set(sizeInfo.get(0))
                .dstAccelerationStructure(accelerationStructure.handle())
                .scratchData(address -> address.deviceAddress(accelerationStructure.scratchAddress()));
        VkAccelerationStructureBuildRangeInfoKHR rangeInfo = VkAccelerationStructureBuildRangeInfoKHR.calloc(stack)
                .primitiveCount(primitiveCount)
                .primitiveOffset(0)
                .firstVertex(0)
                .transformOffset(0);
        PointerBuffer pRangeInfos = stack.mallocPointer(1).put(rangeInfo.address());
        pRangeInfos.flip();
        vkCmdBuildAccelerationStructuresKHR(commandBuffer, buildInfo, pRangeInfos);
    }

    private static GpuBuffer createBuffer(VkDevice device,
                                          VkPhysicalDevice physical,
                                          VkPhysicalDeviceMemoryProperties memoryProperties,
                                          long requestedSize,
                                          int usage,
                                          int requiredMemoryFlags,
                                          MemoryStack stack,
                                          List<GpuBuffer> buffers,
                                          String label) {
        VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
                .sType$Default()
                .size(requestedSize)
                .usage(usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
        LongBuffer pBuffer = stack.mallocLong(1);
        check(vkCreateBuffer(device, bufferInfo, null, pBuffer), "vkCreateBuffer(" + label + ")");
        long buffer = pBuffer.get(0);

        VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
        vkGetBufferMemoryRequirements(device, buffer, requirements);
        int memoryTypeIndex;
        try {
            memoryTypeIndex = findMemoryType(memoryProperties, requirements.memoryTypeBits(), requiredMemoryFlags);
        } catch (IllegalStateException noExactType) {
            if ((requiredMemoryFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) == 0) {
                vkDestroyBuffer(device, buffer, null);
                throw noExactType;
            }
            // Integrated GPUs can expose a host-visible unified heap. Fall back only when
            // no device-local-only compatible type exists, and make the choice explicit.
            memoryTypeIndex = findMemoryType(memoryProperties, requirements.memoryTypeBits(),
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        }

        VkMemoryAllocateFlagsInfo addressFlags = VkMemoryAllocateFlagsInfo.calloc(stack)
                .sType$Default()
                .flags(VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
        VkMemoryAllocateInfo allocateInfo = VkMemoryAllocateInfo.calloc(stack)
                .sType$Default()
                .pNext(addressFlags.address())
                .allocationSize(requirements.size())
                .memoryTypeIndex(memoryTypeIndex);
        LongBuffer pMemory = stack.mallocLong(1);
        check(vkAllocateMemory(device, allocateInfo, null, pMemory), "vkAllocateMemory(" + label + ")");
        long memory = pMemory.get(0);
        check(vkBindBufferMemory(device, buffer, memory, 0), "vkBindBufferMemory(" + label + ")");

        VkBufferDeviceAddressInfo addressInfo = VkBufferDeviceAddressInfo.calloc(stack)
                .sType$Default()
                .buffer(buffer);
        long deviceAddress = vkGetBufferDeviceAddress(device, addressInfo);
        if (deviceAddress == 0) {
            vkDestroyBuffer(device, buffer, null);
            vkFreeMemory(device, memory, null);
            throw new IllegalStateException("vkGetBufferDeviceAddress returned zero for " + label);
        }
        GpuBuffer result = new GpuBuffer(buffer, memory, requestedSize, deviceAddress);
        buffers.add(result);
        return result;
    }

    private static void uploadBuffer(VkDevice device, GpuBuffer destination, ByteBuffer source,
                                     MemoryStack stack, String label) {
        PointerBuffer mapped = stack.mallocPointer(1);
        check(vkMapMemory(device, destination.memory(), 0, source.remaining(), 0, mapped), "vkMapMemory(" + label + ")");
        memCopy(memAddress(source), mapped.get(0), source.remaining());
        vkUnmapMemory(device, destination.memory());
    }

    private static int findMemoryType(VkPhysicalDeviceMemoryProperties properties, int compatibleBits, int requiredFlags) {
        VkMemoryType.Buffer memoryTypes = properties.memoryTypes();
        for (int i = 0; i < properties.memoryTypeCount(); i++) {
            if ((compatibleBits & (1 << i)) != 0 && (memoryTypes.get(i).propertyFlags() & requiredFlags) == requiredFlags) {
                return i;
            }
        }
        throw new IllegalStateException("No compatible Vulkan memory type for required flags 0x" + Integer.toHexString(requiredFlags));
    }

    private static long getAccelerationStructureAddress(VkDevice device, long handle, MemoryStack stack) {
        VkAccelerationStructureDeviceAddressInfoKHR addressInfo = VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack)
                .sType$Default()
                .accelerationStructure(handle);
        long address = vkGetAccelerationStructureDeviceAddressKHR(device, addressInfo);
        if (address == 0) throw new IllegalStateException("vkGetAccelerationStructureDeviceAddressKHR returned zero.");
        return address;
    }

    private static long alignUp(long value, int alignment) {
        long a = Math.max(1, alignment);
        long remainder = Long.remainderUnsigned(value, a);
        return remainder == 0 ? value : value + (a - remainder);
    }

    private static VkPhysicalDevice selectQualcommAdreno(VkInstance instance, MemoryStack stack, StringBuilder report) {
        IntBuffer count = stack.ints(0);
        check(vkEnumeratePhysicalDevices(instance, count, null), "vkEnumeratePhysicalDevices(count)");
        if (count.get(0) == 0) throw new IllegalStateException("No Vulkan physical devices found.");
        PointerBuffer devices = stack.mallocPointer(count.get(0));
        check(vkEnumeratePhysicalDevices(instance, count, devices), "vkEnumeratePhysicalDevices(list)");
        line(report, "Physical devices found: " + count.get(0));
        for (int i = 0; i < count.get(0); i++) {
            VkPhysicalDevice candidate = new VkPhysicalDevice(devices.get(i), instance);
            VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(candidate, properties);
            String name = properties.deviceNameString();
            line(report, "  [" + i + "] " + name + " | Vulkan " + version(properties.apiVersion()));
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.startsWith("qualcomm") && lower.contains(TARGET_NAME)) {
                VkPhysicalDeviceDriverProperties driver = VkPhysicalDeviceDriverProperties.calloc(stack).sType$Default();
                VkPhysicalDeviceProperties2 properties2 = VkPhysicalDeviceProperties2.calloc(stack)
                        .sType$Default()
                        .pNext(driver.address());
                vkGetPhysicalDeviceProperties2(candidate, properties2);
                line(report, "Selected physical device: " + name);
                line(report, "Native driver: " + driver.driverNameString());
                line(report, "Driver info: " + driver.driverInfoString());
                return candidate;
            }
        }
        return null;
    }

    private static Set<String> enumerateDeviceExtensions(VkPhysicalDevice physical, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        check(vkEnumerateDeviceExtensionProperties(physical, (ByteBuffer) null, count, null), "vkEnumerateDeviceExtensionProperties(count)");
        VkExtensionProperties.Buffer properties = VkExtensionProperties.calloc(count.get(0), stack);
        check(vkEnumerateDeviceExtensionProperties(physical, (ByteBuffer) null, count, properties), "vkEnumerateDeviceExtensionProperties(list)");
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < properties.remaining(); i++) names.add(properties.get(i).extensionNameString());
        return names;
    }

    private static void reportVulkaniteCompatibility(
            VkPhysicalDevice physical,
            Set<String> extensions,
            int apiVersion,
            boolean rayQuery,
            boolean accelerationStructure,
            boolean bufferDeviceAddress,
            MemoryStack stack,
            StringBuilder report) {
        line(report, "");
        line(report, "Vulkanite Modified 26.2 compatibility checks:");
        line(report, "  Target: Windows Win32 external handles");
        line(report, "  Device Vulkan API: " + version(apiVersion));

        boolean hasRtPipelineExtension = extensions.contains("VK_KHR_ray_tracing_pipeline");
        boolean hasDescriptorIndexing = extensions.contains("VK_EXT_descriptor_indexing") || apiVersion >= VK_API_VERSION_1_2;

        VkPhysicalDeviceRayTracingPipelineFeaturesKHR rayPipelineFeatures = null;
        VkPhysicalDeviceDescriptorIndexingFeatures descriptorFeatures = null;
        if (hasRtPipelineExtension) {
            rayPipelineFeatures = VkPhysicalDeviceRayTracingPipelineFeaturesKHR.calloc(stack).sType$Default();
        }
        if (hasDescriptorIndexing) {
            descriptorFeatures = VkPhysicalDeviceDescriptorIndexingFeatures.calloc(stack).sType$Default();
        }

        // Query additional feature structures only when the driver advertises their
        // extension or the corresponding feature set is promoted to core Vulkan.
        VkPhysicalDeviceFeatures2 features2 = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
        long featureChain = 0L;
        if (rayPipelineFeatures != null) {
            featureChain = rayPipelineFeatures.address();
            if (descriptorFeatures != null) rayPipelineFeatures.pNext(descriptorFeatures.address());
        } else if (descriptorFeatures != null) {
            featureChain = descriptorFeatures.address();
        }
        features2.pNext(featureChain);
        vkGetPhysicalDeviceFeatures2(physical, features2);

        boolean rayTracingPipeline = rayPipelineFeatures != null && rayPipelineFeatures.rayTracingPipeline();
        boolean descriptorArray = descriptorFeatures != null && descriptorFeatures.runtimeDescriptorArray();
        boolean descriptorPartiallyBound = descriptorFeatures != null && descriptorFeatures.descriptorBindingPartiallyBound();
        boolean descriptorVariableCount = descriptorFeatures != null && descriptorFeatures.descriptorBindingVariableDescriptorCount();
        boolean sampledImageNonUniform = descriptorFeatures != null && descriptorFeatures.shaderSampledImageArrayNonUniformIndexing();
        boolean descriptorIndexingFeatures = descriptorArray && descriptorPartiallyBound
                && descriptorVariableCount && sampledImageNonUniform;

        line(report, "  Feature checks:");
        line(report, "    rayTracingPipeline = " + (hasRtPipelineExtension ? rayTracingPipeline : "not queryable (extension missing)"));
        line(report, "    descriptorIndexing.runtimeDescriptorArray = " + descriptorArray);
        line(report, "    descriptorIndexing.partiallyBound = " + descriptorPartiallyBound);
        line(report, "    descriptorIndexing.variableDescriptorCount = " + descriptorVariableCount);
        line(report, "    descriptorIndexing.sampledImageArrayNonUniform = " + sampledImageNonUniform);

        int core11 = VK_API_VERSION_1_1;
        int core12 = VK_API_VERSION_1_2;
        String[][] requirements = {
                {"VK_KHR_ray_tracing_pipeline", "0"},
                {"VK_KHR_acceleration_structure", "0"},
                {"VK_KHR_deferred_host_operations", "0"},
                {"VK_KHR_external_memory", Integer.toString(core11)},
                {"VK_KHR_external_memory_win32", "0"},
                {"VK_KHR_external_semaphore", Integer.toString(core11)},
                {"VK_KHR_external_semaphore_win32", "0"},
                {"VK_KHR_external_fence", Integer.toString(core11)},
                {"VK_KHR_external_fence_win32", "0"},
                {"VK_EXT_descriptor_indexing", Integer.toString(core12)},
                {"VK_KHR_spirv_1_4", Integer.toString(core12)},
                {"VK_KHR_shader_draw_parameters", Integer.toString(core11)},
                {"VK_KHR_get_memory_requirements2", Integer.toString(core11)},
                {"VK_KHR_get_physical_device_properties2", Integer.toString(core11)}
        };
        int satisfied = 0;
        line(report, "  Extension / core promotion checks:");
        for (String[] requirement : requirements) {
            String name = requirement[0];
            int promotedVersion = Integer.parseInt(requirement[1]);
            String status;
            if (extensions.contains(name)) {
                status = "ADVERTISED";
                satisfied++;
            } else if (promotedVersion != 0 && apiVersion >= promotedVersion) {
                status = "CORE in Vulkan " + version(promotedVersion);
                satisfied++;
            } else {
                status = "MISSING";
            }
            line(report, "    " + name + " = " + status);
        }
        int totalRequirements = requirements.length;

        boolean win32Memory = extensions.contains("VK_KHR_external_memory_win32");
        boolean win32Semaphore = extensions.contains("VK_KHR_external_semaphore_win32");
        boolean win32Fence = extensions.contains("VK_KHR_external_fence_win32");
        boolean memoryImportable = false;
        boolean memoryExportable = false;
        boolean memoryCompatible = false;
        boolean semaphoreImportable = false;
        boolean semaphoreExportable = false;
        boolean semaphoreCompatible = false;
        boolean fenceImportable = false;
        boolean fenceExportable = false;
        boolean fenceCompatible = false;

        line(report, "  Win32 external-handle property queries:");
        if (win32Memory) {
            VkPhysicalDeviceExternalBufferInfo bufferInfo = VkPhysicalDeviceExternalBufferInfo.calloc(stack)
                    .sType$Default()
                    .usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                    .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkExternalBufferProperties bufferProperties = VkExternalBufferProperties.calloc(stack).sType$Default();
            vkGetPhysicalDeviceExternalBufferProperties(physical, bufferInfo, bufferProperties);
            VkExternalMemoryProperties memory = bufferProperties.externalMemoryProperties();
            int memoryFlags = memory.externalMemoryFeatures();
            memoryImportable = (memoryFlags & VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) != 0;
            memoryExportable = (memoryFlags & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT) != 0;
            memoryCompatible = (memory.compatibleHandleTypes() & VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT) != 0;
            line(report, "    storage-buffer opaque Win32 handle: importable=" + memoryImportable
                    + ", exportable=" + memoryExportable + ", compatibleHandle=" + memoryCompatible
                    + " (flags=0x" + Integer.toHexString(memoryFlags) + ")");
        } else {
            line(report, "    storage-buffer opaque Win32 handle: SKIPPED (VK_KHR_external_memory_win32 not advertised)");
        }

        if (win32Semaphore) {
            VkPhysicalDeviceExternalSemaphoreInfo semaphoreInfo = VkPhysicalDeviceExternalSemaphoreInfo.calloc(stack)
                    .sType$Default()
                    .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkExternalSemaphoreProperties semaphoreProperties = VkExternalSemaphoreProperties.calloc(stack).sType$Default();
            vkGetPhysicalDeviceExternalSemaphoreProperties(physical, semaphoreInfo, semaphoreProperties);
            int semaphoreFlags = semaphoreProperties.externalSemaphoreFeatures();
            semaphoreImportable = (semaphoreFlags & VK_EXTERNAL_SEMAPHORE_FEATURE_IMPORTABLE_BIT) != 0;
            semaphoreExportable = (semaphoreFlags & VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT) != 0;
            semaphoreCompatible = (semaphoreProperties.compatibleHandleTypes() & VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT) != 0;
            line(report, "    opaque Win32 semaphore: importable=" + semaphoreImportable
                    + ", exportable=" + semaphoreExportable + ", compatibleHandle=" + semaphoreCompatible
                    + " (flags=0x" + Integer.toHexString(semaphoreFlags) + ")");
        } else {
            line(report, "    opaque Win32 semaphore: SKIPPED (VK_KHR_external_semaphore_win32 not advertised)");
        }

        if (win32Fence) {
            VkPhysicalDeviceExternalFenceInfo fenceInfo = VkPhysicalDeviceExternalFenceInfo.calloc(stack)
                    .sType$Default()
                    .handleType(VK_EXTERNAL_FENCE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkExternalFenceProperties fenceProperties = VkExternalFenceProperties.calloc(stack).sType$Default();
            vkGetPhysicalDeviceExternalFenceProperties(physical, fenceInfo, fenceProperties);
            int fenceFlags = fenceProperties.externalFenceFeatures();
            fenceImportable = (fenceFlags & VK_EXTERNAL_FENCE_FEATURE_IMPORTABLE_BIT) != 0;
            fenceExportable = (fenceFlags & VK_EXTERNAL_FENCE_FEATURE_EXPORTABLE_BIT) != 0;
            fenceCompatible = (fenceProperties.compatibleHandleTypes() & VK_EXTERNAL_FENCE_HANDLE_TYPE_OPAQUE_WIN32_BIT) != 0;
            line(report, "    opaque Win32 fence: importable=" + fenceImportable
                    + ", exportable=" + fenceExportable + ", compatibleHandle=" + fenceCompatible
                    + " (flags=0x" + Integer.toHexString(fenceFlags) + ")");
        } else {
            line(report, "    opaque Win32 fence: SKIPPED (VK_KHR_external_fence_win32 not advertised)");
        }

        boolean externalInteropReady = memoryImportable && memoryExportable && memoryCompatible
                && semaphoreImportable && semaphoreExportable && semaphoreCompatible
                && fenceImportable && fenceExportable && fenceCompatible;
        boolean rayQueryFallback = rayQuery && accelerationStructure && bufferDeviceAddress;
        boolean directVulkaniteRequirements = satisfied == totalRequirements && rayTracingPipeline
                && accelerationStructure && descriptorIndexingFeatures && externalInteropReady;

        line(report, "  Vulkanite listed prerequisites: " + satisfied + "/" + totalRequirements + " satisfied by extension or core promotion");
        line(report, "  Vulkan-side Win32 interop properties: " + (externalInteropReady ? "PASS" : "INCOMPLETE"));
        line(report, "  Direct Vulkanite prerequisite status: " + (directVulkaniteRequirements ? "PASS - candidate for GL interop testing" : "BLOCKED - see missing capabilities above"));
        line(report, "  Ray-query compute fallback: " + (rayQueryFallback ? "AVAILABLE" : "UNAVAILABLE"));
        line(report, "  Note: this does not test importing a Vulkan handle into an OpenGL memory object; a live GL-context interop test is a separate step.");
    }

    /**
     * Minecraft 26.2 documents Vulkan 1.2 plus dynamic rendering and push descriptors
     * as its current renderer requirements. Dynamic rendering is core in 1.3 and
     * push descriptors are core in 1.4; older API versions need the KHR extensions.
     * This is a physical-device capability check, not proof that a Fabric mod can
     * obtain Minecraft's live VkDevice or command buffers.
     */
    private static void reportMinecraftVulkanCompatibility(
            VkPhysicalDevice physical,
            Set<String> extensions,
            int apiVersion,
            MemoryStack stack,
            StringBuilder report) {
        boolean dynamicRenderingCore = apiVersion >= VK_API_VERSION_1_3;
        boolean dynamicRenderingExtension = extensions.contains("VK_KHR_dynamic_rendering");
        boolean canQueryDynamicRendering = dynamicRenderingCore || dynamicRenderingExtension;

        boolean pushDescriptorCore = apiVersion >= VK_API_VERSION_1_4;
        boolean pushDescriptorExtension = extensions.contains("VK_KHR_push_descriptor");
        boolean canQueryPushDescriptors = pushDescriptorCore || pushDescriptorExtension;

        boolean dynamicRendering = false;
        if (canQueryDynamicRendering) {
            VkPhysicalDeviceDynamicRenderingFeaturesKHR dynamicFeatures =
                    VkPhysicalDeviceDynamicRenderingFeaturesKHR.calloc(stack).sType$Default();
            VkPhysicalDeviceFeatures2 features2 = VkPhysicalDeviceFeatures2.calloc(stack)
                    .sType$Default()
                    .pNext(dynamicFeatures.address());
            vkGetPhysicalDeviceFeatures2(physical, features2);
            dynamicRendering = dynamicFeatures.dynamicRendering();
        }

        int maxPushDescriptors = 0;
        boolean pushDescriptorFeature = false;
        if (canQueryPushDescriptors) {
            VkPhysicalDevicePushDescriptorPropertiesKHR pushProperties =
                    VkPhysicalDevicePushDescriptorPropertiesKHR.calloc(stack).sType$Default();
            VkPhysicalDeviceProperties2 properties2 = VkPhysicalDeviceProperties2.calloc(stack)
                    .sType$Default()
                    .pNext(pushProperties.address());
            vkGetPhysicalDeviceProperties2(physical, properties2);
            maxPushDescriptors = pushProperties.maxPushDescriptors();

            if (pushDescriptorCore) {
                // In Vulkan 1.4 the promoted functionality has an explicit feature bit.
                VkPhysicalDeviceVulkan14Features vulkan14Features =
                        VkPhysicalDeviceVulkan14Features.calloc(stack).sType$Default();
                VkPhysicalDeviceFeatures2 features2 = VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType$Default()
                        .pNext(vulkan14Features.address());
                vkGetPhysicalDeviceFeatures2(physical, features2);
                pushDescriptorFeature = vulkan14Features.pushDescriptor();
            } else {
                // VK_KHR_push_descriptor predates the Vulkan 1.4 feature structure;
                // advertising the extension and a non-zero limit indicates availability.
                pushDescriptorFeature = pushDescriptorExtension && maxPushDescriptors > 0;
            }
        }

        boolean dynamicRenderingReady = canQueryDynamicRendering && dynamicRendering;
        boolean pushDescriptorsReady = canQueryPushDescriptors && pushDescriptorFeature && maxPushDescriptors > 0;
        boolean apiBaselineReady = apiVersion >= VK_API_VERSION_1_2;
        boolean minecraftVulkanPrerequisites = apiBaselineReady && dynamicRenderingReady && pushDescriptorsReady;

        line(report, "");
        line(report, "Minecraft 26.2 native-Vulkan backend prerequisites:");
        line(report, "  Documented baseline Vulkan 1.2: " + apiBaselineReady);
        line(report, "  Dynamic rendering: " + (canQueryDynamicRendering
                ? dynamicRendering + (dynamicRenderingCore ? " (core in Vulkan 1.3+)" : " (VK_KHR_dynamic_rendering)")
                : "NOT AVAILABLE (no core promotion or VK_KHR_dynamic_rendering)"));
        line(report, "  Push descriptor feature: " + (canQueryPushDescriptors
                ? pushDescriptorFeature + (pushDescriptorCore ? " (VkPhysicalDeviceVulkan14Features.pushDescriptor)" : " (VK_KHR_push_descriptor)")
                : "NOT AVAILABLE (no core promotion or VK_KHR_push_descriptor)"));
        line(report, "  maxPushDescriptors: " + maxPushDescriptors);
        line(report, "  Push descriptors: " + (pushDescriptorsReady ? "SUPPORTED" : "NOT SUPPORTED / INCOMPLETE"));
        line(report, "  Physical-device prerequisite result: " + (minecraftVulkanPrerequisites ? "PASS" : "INCOMPLETE"));
        line(report, "  Integration route: B - use Minecraft's existing Vulkan renderer/device where accessible");
        line(report, "  IMPORTANT: this standalone process creates its own VkInstance/VkDevice.");
        line(report, "  It does NOT prove that a Fabric mod can access Minecraft's live VkDevice, queues, render targets, or command buffers.");
    }

    private static int findTimestampGraphicsComputeQueue(VkQueueFamilyProperties.Buffer families) {
        for (int i = 0; i < families.remaining(); i++) {
            VkQueueFamilyProperties family = families.get(i);
            boolean graphics = (family.queueFlags() & VK_QUEUE_GRAPHICS_BIT) != 0;
            boolean compute = (family.queueFlags() & VK_QUEUE_COMPUTE_BIT) != 0;
            if (family.queueCount() > 0 && graphics && compute && family.timestampValidBits() > 0) return i;
        }
        return -1;
    }

    private static String version(int version) {
        return VK_VERSION_MAJOR(version) + "." + VK_VERSION_MINOR(version) + "." + VK_VERSION_PATCH(version);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(operation + " failed with VkResult " + result);
    }

    private static void line(StringBuilder report, String value) {
        report.append(value).append(System.lineSeparator());
    }
}
