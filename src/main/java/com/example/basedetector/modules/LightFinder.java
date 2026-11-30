package com.example.addon.modules; // change to your addon's package

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Categories;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.LightType;
import net.minecraft.world.chunk.WorldChunk;

import java.util.*;

/**
 * Finds artificial light under the deepslate layer using BLOCK LIGHT levels
 * (works even if anti-xray hides/fakes the light-emitting blocks themselves).
 * One flag per cluster of lights, reports X and Z only.
 */
public class LightFinder extends Module {
    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Integer> minY = sg.add(new IntSetting.Builder()
        .name("min-y").description("Lowest Y to scan.")
        .defaultValue(-64).range(-64, 320).sliderRange(-64, 64).build());

    private final Setting<Integer> maxY = sg.add(new IntSetting.Builder()
        .name("max-y").description("Highest Y to scan (deepslate layer ends around 0).")
        .defaultValue(0).range(-64, 320).sliderRange(-64, 64).build());

    private final Setting<Integer> minLight = sg.add(new IntSetting.Builder()
        .name("min-light").description("Minimum block light level to count as a hit.")
        .defaultValue(8).range(1, 15).sliderRange(1, 15).build());

    private final Setting<Integer> minLights = sg.add(new IntSetting.Builder()
        .name("min-hits").description("Hits needed in a cluster before it gets flagged.")
        .defaultValue(3).range(1, 50).sliderRange(1, 20).build());

    private final Setting<Integer> clusterDistance = sg.add(new IntSetting.Builder()
        .name("cluster-distance").description("Hits closer than this (blocks) merge into one base.")
        .defaultValue(32).range(8, 128).sliderRange(8, 64).build());

    private final Setting<Integer> naturalRadius = sg.add(new IntSetting.Builder()
        .name("natural-radius").description("Ignore a hit if lava/magma/amethyst is within this many blocks.")
        .defaultValue(6).range(0, 16).sliderRange(0, 16).build());

    private final Setting<Boolean> ignoreSoul = sg.add(new BoolSetting.Builder()
        .name("ignore-soul-lights").description("Ignore soul lanterns/soul fire (ancient cities).")
        .defaultValue(false).build());

    private final Setting<Integer> chunkRadius = sg.add(new IntSetting.Builder()
        .name("chunk-radius").description("How many chunks around you to scan.")
        .defaultValue(8).range(1, 16).sliderRange(1, 16).build());

    private final Set<Long> scanned = new HashSet<>();
    private final List<BlockPos> hits = new ArrayList<>();
    private final Set<Long> flaggedClusters = new HashSet<>();

    public LightFinder() {
        super(Categories.World, "light-finder", "Finds artificial light under deepslate.");
    }

    @Override
    public void onActivate() {
        scanned.clear();
        hits.clear();
        flaggedClusters.clear();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.world == null || mc.player == null) return;

        ChunkPos pc = mc.player.getChunkPos();
        int r = chunkRadius.get();
        boolean newHits = false;

        // scan at most one new chunk per tick to keep it smooth
        outer:
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int cx = pc.x + dx, cz = pc.z + dz;
                long key = ChunkPos.toLong(cx, cz);
                if (scanned.contains(key)) continue;

                WorldChunk chunk = mc.world.getChunkManager().getWorldChunk(cx, cz);
                if (chunk == null) continue;

                scanned.add(key);
                newHits |= scanChunk(chunk);
                break outer;
            }
        }

        if (newHits) cluster();
    }

    private boolean scanChunk(WorldChunk chunk) {
        boolean found = false;
        int bx = chunk.getPos().getStartX(), bz = chunk.getPos().getStartZ();
        int lo = Math.max(minY.get(), mc.world.getBottomY());
       int hi = Math.min(maxY.get(), mc.world.getBottomY() + mc.world.getHeight() - 1);
        BlockPos.Mutable pos = new BlockPos.Mutable();

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                for (int y = lo; y <= hi; y++) {
                    pos.set(bx + x, y, bz + z);

                    int light = mc.world.getLightLevel(LightType.BLOCK, pos);
                    if (light < minLight.get()) continue;

                    BlockState state = chunk.getBlockState(pos);
                    if (ignoreSoul.get() && isSoul(state.getBlock())) continue;
                    if (isNaturalLight(state.getBlock())) continue;
                    if (nearNatural(pos)) continue;

                    hits.add(pos.toImmutable());
                    found = true;
                }
            }
        }
        return found;
    }

    private boolean isNaturalLight(Block b) {
        return b == Blocks.LAVA || b == Blocks.MAGMA_BLOCK || b == Blocks.GLOW_LICHEN
            || b == Blocks.AMETHYST_CLUSTER || b == Blocks.LARGE_AMETHYST_BUD
            || b == Blocks.MEDIUM_AMETHYST_BUD || b == Blocks.SMALL_AMETHYST_BUD
            || b == Blocks.BUDDING_AMETHYST;
    }

    private boolean isSoul(Block b) {
        return b == Blocks.SOUL_LANTERN || b == Blocks.SOUL_FIRE || b == Blocks.SOUL_TORCH
            || b == Blocks.SOUL_WALL_TORCH || b == Blocks.SOUL_CAMPFIRE;
    }

    private boolean nearNatural(BlockPos center) {
        int rad = naturalRadius.get();
        if (rad <= 0) return false;
        BlockPos.Mutable p = new BlockPos.Mutable();
        for (int x = -rad; x <= rad; x += 2) {
            for (int y = -rad; y <= rad; y += 2) {
                for (int z = -rad; z <= rad; z += 2) {
                    p.set(center.getX() + x, center.getY() + y, center.getZ() + z);
                    if (isNaturalLight(mc.world.getBlockState(p).getBlock())) return true;
                }
            }
        }
        return false;
    }

    /** Greedy clustering: one flag per group of nearby hits. */
    private void cluster() {
        List<List<BlockPos>> groups = new ArrayList<>();
        int d2 = clusterDistance.get() * clusterDistance.get();

        for (BlockPos h : hits) {
            List<BlockPos> home = null;
            for (List<BlockPos> g : groups) {
                for (BlockPos o : g) {
                    if (h.getSquaredDistance(o) <= d2) { home = g; break; }
                }
                if (home != null) break;
            }
            if (home == null) { home = new ArrayList<>(); groups.add(home); }
            home.add(h);
        }

        for (List<BlockPos> g : groups) {
            if (g.size() < minLights.get()) continue;

            long sx = 0, sz = 0;
            for (BlockPos p : g) { sx += p.getX(); sz += p.getZ(); }
            int cx = (int) (sx / g.size()), cz = (int) (sz / g.size());

            // dedupe by coarse 64x64 cell so the same base isn't re-flagged
            long id = ChunkPos.toLong(Math.floorDiv(cx, 64), Math.floorDiv(cz, 64));
            if (!flaggedClusters.add(id)) continue;

            onFlag(cx, cz);
        }
    }

    /**
     * Hook: plug this into your existing flag system (toast + 4x4 flat chunk
     * grid at Y 50). X and Z only, no Y.
     */
    private void onFlag(int x, int z) {
        info("Light base at X: " + x + " Z: " + z);
        // TODO: call your existing flag/toast/renderer here, e.g.
        // BaseDetector.addFlag(x, z);
    }
}
