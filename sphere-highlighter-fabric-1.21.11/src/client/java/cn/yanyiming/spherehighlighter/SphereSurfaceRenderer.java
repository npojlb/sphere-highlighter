package cn.yanyiming.spherehighlighter;

import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class SphereSurfaceRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("sphere_highlighter/renderer");

    private static final byte DOWN = 1;
    private static final byte UP = 1 << 1;
    private static final byte NORTH = 1 << 2;
    private static final byte SOUTH = 1 << 3;
    private static final byte WEST = 1 << 4;
    private static final byte EAST = 1 << 5;

    private final ExecutorService executor;
    private final AtomicBoolean building = new AtomicBoolean(false);
    private final AtomicInteger generation = new AtomicInteger();

    private volatile SurfaceCache cache = SurfaceCache.empty();
    private volatile RequestKey lastSubmitted;
    private int tickCounter;

    public SphereSurfaceRenderer() {
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "sphere-highlighter-surface-builder");
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        };
        executor = Executors.newSingleThreadExecutor(factory);
    }

    public void tick(MinecraftClient client) {
        if (++tickCounter % 10 != 0 || client.player == null || client.world == null) {
            return;
        }
        requestRebuild(client);
    }

    public void markDirty() {
        generation.incrementAndGet();
        lastSubmitted = null;
    }

    public void clearCache() {
        generation.incrementAndGet();
        cache = SurfaceCache.empty();
        lastSubmitted = null;
    }

    public void requestRebuild(MinecraftClient client) {
        if (client.player == null || client.world == null) {
            return;
        }

        ModConfig.Snapshot snapshot = ModConfig.snapshot();
        if (snapshot.spheres().isEmpty()) {
            clearCache();
            return;
        }

        BlockPos playerPos = client.player.getBlockPos();
        String dimension = client.world.getRegistryKey().getValue().toString();
        int anchorStep = 4;
        int anchorX = Math.floorDiv(playerPos.getX(), anchorStep) * anchorStep;
        int anchorY = Math.floorDiv(playerPos.getY(), anchorStep) * anchorStep;
        int anchorZ = Math.floorDiv(playerPos.getZ(), anchorStep) * anchorStep;

        RequestKey desired = new RequestKey(
                dimension,
                anchorX,
                anchorY,
                anchorZ,
                snapshot.renderDistance(),
                snapshot.revision());

        if (desired.equals(cache.key) || desired.equals(lastSubmitted) || !building.compareAndSet(false, true)) {
            return;
        }

        int requestGeneration = generation.get();
        lastSubmitted = desired;
        executor.execute(() -> {
            try {
                SurfaceCache built = build(desired, snapshot);
                if (generation.get() == requestGeneration) {
                    cache = built;
                } else {
                    lastSubmitted = null;
                }
            } catch (RuntimeException exception) {
                LOGGER.error("构建球域高亮表面时发生错误", exception);
                lastSubmitted = null;
            } finally {
                building.set(false);
            }
        });
    }

    public void render(WorldRenderContext context) {
        SurfaceCache current = cache;
        if (current.voxels.isEmpty()) {
            return;
        }

        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null) {
            return;
        }
        String dimension = client.world.getRegistryKey().getValue().toString();
        if (!Objects.equals(dimension, current.key.dimension)) {
            return;
        }

        ModConfig.Snapshot snapshot = ModConfig.snapshot();
        int alpha = Math.clamp(Math.round(snapshot.opacity() * 255.0f), 8, 220);
        int color = (alpha << 24) | 0x00FFFFFF;

        Vec3d camera = client.gameRenderer.getCamera().getCameraPos();
        MatrixStack matrices = context.matrices();
        matrices.push();
        matrices.translate(-camera.x, -camera.y, -camera.z);

        VertexConsumer vertices = context.consumers().getBuffer(RenderLayers.debugFilledBox());
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        for (SurfaceVoxel voxel : current.voxels) {
            drawVoxelFaces(vertices, matrix, voxel, color);
        }

        matrices.pop();
    }

    private static SurfaceCache build(RequestKey key, ModConfig.Snapshot snapshot) {
        List<SphereRegion> spheres = snapshot.spheres().stream()
                .filter(sphere -> key.dimension.equals(sphere.dimension))
                .toList();
        if (spheres.isEmpty()) {
            return new SurfaceCache(key, List.of());
        }

        int radius = key.renderDistance;
        SphereMath.Bounds local = new SphereMath.Bounds(
                key.anchorX - radius,
                key.anchorY - radius,
                key.anchorZ - radius,
                key.anchorX + radius,
                key.anchorY + radius,
                key.anchorZ + radius);

        SphereMath.Bounds sphereBounds = snapshot.mode() == OperationMode.INTERSECTION
                ? SphereMath.outerIntersectionBounds(spheres)
                : SphereMath.outerUnionBounds(spheres);
        if (sphereBounds == null) {
            return new SurfaceCache(key, List.of());
        }

        SphereMath.Bounds scan = local.intersect(sphereBounds);
        if (scan == null) {
            return new SurfaceCache(key, List.of());
        }

        int sizeX = scan.maxX() - scan.minX() + 3;
        int sizeY = scan.maxY() - scan.minY() + 3;
        int sizeZ = scan.maxZ() - scan.minZ() + 3;
        long total = (long) sizeX * sizeY * sizeZ;
        if (total > 12_000_000L) {
            throw new IllegalStateException("局部高亮体素数量异常：" + total);
        }

        boolean[] inside = new boolean[(int) total];
        int originX = scan.minX() - 1;
        int originY = scan.minY() - 1;
        int originZ = scan.minZ() - 1;

        for (int ix = 0; ix < sizeX; ix++) {
            int worldX = originX + ix;
            for (int iy = 0; iy < sizeY; iy++) {
                int worldY = originY + iy;
                for (int iz = 0; iz < sizeZ; iz++) {
                    int worldZ = originZ + iz;
                    inside[index(ix, iy, iz, sizeY, sizeZ)] =
                            SphereMath.containsResult(spheres, snapshot.mode(), worldX, worldY, worldZ);
                }
            }
        }

        List<SurfaceVoxel> voxels = new ArrayList<>();
        for (int ix = 1; ix < sizeX - 1; ix++) {
            for (int iy = 1; iy < sizeY - 1; iy++) {
                for (int iz = 1; iz < sizeZ - 1; iz++) {
                    if (!inside[index(ix, iy, iz, sizeY, sizeZ)]) {
                        continue;
                    }

                    byte faces = 0;
                    if (!inside[index(ix, iy - 1, iz, sizeY, sizeZ)]) faces |= DOWN;
                    if (!inside[index(ix, iy + 1, iz, sizeY, sizeZ)]) faces |= UP;
                    if (!inside[index(ix, iy, iz - 1, sizeY, sizeZ)]) faces |= NORTH;
                    if (!inside[index(ix, iy, iz + 1, sizeY, sizeZ)]) faces |= SOUTH;
                    if (!inside[index(ix - 1, iy, iz, sizeY, sizeZ)]) faces |= WEST;
                    if (!inside[index(ix + 1, iy, iz, sizeY, sizeZ)]) faces |= EAST;

                    if (faces != 0) {
                        voxels.add(new SurfaceVoxel(originX + ix, originY + iy, originZ + iz, faces));
                    }
                }
            }
        }

        return new SurfaceCache(key, List.copyOf(voxels));
    }

    private static int index(int x, int y, int z, int sizeY, int sizeZ) {
        return (x * sizeY + y) * sizeZ + z;
    }

    private static void drawVoxelFaces(VertexConsumer vertices, Matrix4f matrix, SurfaceVoxel voxel, int color) {
        float x0 = voxel.x;
        float y0 = voxel.y;
        float z0 = voxel.z;
        float x1 = x0 + 1.0f;
        float y1 = y0 + 1.0f;
        float z1 = z0 + 1.0f;
        byte faces = voxel.faces;

        if ((faces & DOWN) != 0) {
            quad(vertices, matrix, color,
                    x0, y0, z1, x1, y0, z1, x1, y0, z0, x0, y0, z0);
        }
        if ((faces & UP) != 0) {
            quad(vertices, matrix, color,
                    x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1);
        }
        if ((faces & NORTH) != 0) {
            quad(vertices, matrix, color,
                    x1, y0, z0, x1, y1, z0, x0, y1, z0, x0, y0, z0);
        }
        if ((faces & SOUTH) != 0) {
            quad(vertices, matrix, color,
                    x0, y0, z1, x0, y1, z1, x1, y1, z1, x1, y0, z1);
        }
        if ((faces & WEST) != 0) {
            quad(vertices, matrix, color,
                    x0, y0, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1);
        }
        if ((faces & EAST) != 0) {
            quad(vertices, matrix, color,
                    x1, y0, z1, x1, y1, z1, x1, y1, z0, x1, y0, z0);
        }
    }

    private static void quad(
            VertexConsumer vertices,
            Matrix4f matrix,
            int color,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            float x4, float y4, float z4
    ) {
        vertices.vertex(matrix, x1, y1, z1).color(color);
        vertices.vertex(matrix, x2, y2, z2).color(color);
        vertices.vertex(matrix, x3, y3, z3).color(color);
        vertices.vertex(matrix, x4, y4, z4).color(color);
    }

    private record RequestKey(
            String dimension,
            int anchorX,
            int anchorY,
            int anchorZ,
            int renderDistance,
            int revision
    ) {
    }

    private record SurfaceVoxel(int x, int y, int z, byte faces) {
    }

    private record SurfaceCache(RequestKey key, List<SurfaceVoxel> voxels) {
        static SurfaceCache empty() {
            return new SurfaceCache(new RequestKey("", 0, 0, 0, 0, -1), List.of());
        }
    }
}
