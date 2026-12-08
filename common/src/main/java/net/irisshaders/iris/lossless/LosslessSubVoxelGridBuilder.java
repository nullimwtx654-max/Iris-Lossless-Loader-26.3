package net.irisshaders.iris.lossless;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.AzaleaBlock;
import net.minecraft.world.level.block.BambooSaplingBlock;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.BeaconBeamBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.GlassBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.TintedGlassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Subdivides a 32x20x32 block window around the player into 4x4x4 = 64 micro-voxels per block
 * from each block's actual VoxelShape boxes, so every non-full block that needs it (stairs,
 * slabs, fences, walls, doors, trapdoors, chests, iron bars, lanterns, chains, modded shapes)
 * casts true sub-block shadows in Iris packs—while excluding grass/flowers to prevent fuzziness.
 */
public final class LosslessSubVoxelGridBuilder {
	public static final int SIZE_X = 32;
	public static final int SIZE_Y = 20;
	public static final int SIZE_Z = 32;
	public static final int TEX_WIDTH = 2048;
	private static final int TOTAL_BLOCKS = SIZE_X * SIZE_Y * SIZE_Z;
	private static final int TEX_HEIGHT = (TOTAL_BLOCKS * 2 + TEX_WIDTH - 1) / TEX_WIDTH; // 20 rows

	private final Map<BlockState, Long> stateMaskCache = new HashMap<>(512);
	private final long[] blockMasks = new long[TOTAL_BLOCKS];
	private final short[] cutoutIds = new short[TOTAL_BLOCKS];

	private int minX = Integer.MIN_VALUE;
	private int minY = Integer.MIN_VALUE;
	private int minZ = Integer.MIN_VALUE;
	private int glTextureId = 0;
	private int cutoutTexId = 0;
	private boolean allocated = false;
	private boolean dirty = true;
	private int tickCounter = 0;
	private long lastTickTime = Long.MIN_VALUE;
	private ByteBuffer uploadBuf;
	private ByteBuffer cutoutBuf;

	public void reset() {
		minX = Integer.MIN_VALUE;
		minY = Integer.MIN_VALUE;
		minZ = Integer.MIN_VALUE;
		dirty = true;
		tickCounter = 0;
		lastTickTime = Long.MIN_VALUE;
	}

	public void tick(ClientLevel level, int playerBlockX, int playerBlockY, int playerBlockZ) {
		if (level == null) {
			return;
		}
		long gt = level.getGameTime();
		if (gt == lastTickTime) {
			return;
		}
		lastTickTime = gt;

		int targetMinX = playerBlockX - (SIZE_X / 2);
		int targetMinY = playerBlockY - (SIZE_Y / 2) + 2;
		int targetMinZ = playerBlockZ - (SIZE_Z / 2);

		boolean moved = Math.abs(targetMinX - minX) >= 3
			|| Math.abs(targetMinY - minY) >= 2
			|| Math.abs(targetMinZ - minZ) >= 3;

		if (!moved && (++tickCounter % 10 != 0) && !dirty) {
			return;
		}

		minX = targetMinX;
		minY = targetMinY;
		minZ = targetMinZ;

		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int idx = 0;
		for (int dy = 0; dy < SIZE_Y; dy++) {
			int wy = minY + dy;
			for (int dz = 0; dz < SIZE_Z; dz++) {
				int wz = minZ + dz;
				for (int dx = 0; dx < SIZE_X; dx++) {
					pos.set(minX + dx, wy, wz);
					BlockState st = level.getBlockState(pos);
					blockMasks[idx] = getOrComputeMask(st);
					cutoutIds[idx] = (short) LosslessAlphaMaskAtlas.getCutoutMaskId(st);
					idx++;
				}
			}
		}
		dirty = true;
	}

	private long getOrComputeMask(BlockState state) {
		if (state == null || state.isAir()) {
			return 0L;
		}
		Long cached = stateMaskCache.get(state);
		if (cached != null) {
			return cached;
		}
		long mask = computeSubVoxelMask(state);
		if (stateMaskCache.size() < 4096) {
			stateMaskCache.put(state, mask);
		}
		return mask;
	}

	public static long computeSubVoxelMask(BlockState state) {
		if (state == null || state.isAir()) {
			return 0L;
		}
		if (!state.getFluidState().isEmpty() && !state.canOcclude()) {
			return 0L;
		}
		Block block = state.getBlock();
		if (block instanceof StainedGlassBlock || block instanceof StainedGlassPaneBlock
			|| block instanceof GlassBlock || block instanceof TintedGlassBlock || block instanceof BeaconBeamBlock
			|| block == Blocks.ICE) {
			return 0L;
		}
		// Fuzzy-grass fix: never voxelize thin ground plants/flowers/crops/grass
		if (block == Blocks.SHORT_GRASS || block == Blocks.TALL_GRASS || block == Blocks.FERN
			|| block == Blocks.LARGE_FERN || block == Blocks.DEAD_BUSH || block == Blocks.VINE
			|| block == Blocks.GLOW_LICHEN || block == Blocks.SUGAR_CANE || block == Blocks.BARRIER
			|| block == Blocks.LIGHT || block instanceof BambooStalkBlock || block instanceof BambooSaplingBlock
			|| block instanceof AzaleaBlock || state.is(BlockTags.FLOWERS) || state.is(BlockTags.SAPLINGS)
			|| state.is(BlockTags.CROPS)) {
			return 0L;
		}
		if (block instanceof SnowLayerBlock) {
			int layers = state.getValue(SnowLayerBlock.LAYERS);
			if (layers <= 2) {
				return 0L;
			}
		}
		if (state.is(BlockTags.LEAVES)) {
			return 0xFFFFFFFFFFFFFFFFL;
		}

		VoxelShape shape;
		try {
			if (state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
				return 0xFFFFFFFFFFFFFFFFL;
			}
			// Use visual VoxelShape so every non-full block that needs it (fences, walls, stairs, slabs,
			// doors, chests, beds, chains, lanterns, bars, etc.) gets 4x4x4 micro-voxel collision
			shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
			if (shape.isEmpty()) {
				shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
				if (shape.isEmpty()) {
					return 0L;
				}
			}
		} catch (Exception ignored) {
			return state.canOcclude() ? 0xFFFFFFFFFFFFFFFFL : 0L;
		}

		List<AABB> boxes = shape.toAabbs();
		long mask = 0L;
		for (AABB box : boxes) {
			int minMx = Math.max(0, Math.min(3, (int) Math.floor(box.minX * 4.0 + 0.0001)));
			int maxMx = Math.max(0, Math.min(3, (int) Math.floor((box.maxX - 0.0001) * 4.0)));
			int minMy = Math.max(0, Math.min(3, (int) Math.floor(box.minY * 4.0 + 0.0001)));
			int maxMy = Math.max(0, Math.min(3, (int) Math.floor((box.maxY - 0.0001) * 4.0)));
			int minMz = Math.max(0, Math.min(3, (int) Math.floor(box.minZ * 4.0 + 0.0001)));
			int maxMz = Math.max(0, Math.min(3, (int) Math.floor((box.maxZ - 0.0001) * 4.0)));
			for (int my = minMy; my <= maxMy; my++) {
				double ovY = Math.min(box.maxY, (my + 1) * 0.25) - Math.max(box.minY, my * 0.25);
				if (ovY < 0.05 && maxMy != minMy) continue;
				for (int mz = minMz; mz <= maxMz; mz++) {
					double ovZ = Math.min(box.maxZ, (mz + 1) * 0.25) - Math.max(box.minZ, mz * 0.25);
					if (ovZ < 0.05 && maxMz != minMz) continue;
					for (int mx = minMx; mx <= maxMx; mx++) {
						double ovX = Math.min(box.maxX, (mx + 1) * 0.25) - Math.max(box.minX, mx * 0.25);
						if (ovX < 0.05 && maxMx != minMx) continue;
						mask |= (1L << ((my << 4) | (mz << 2) | mx));
					}
				}
			}
		}
		return mask;
	}

	public int uploadIfDirty() {
		if (glTextureId == 0) {
			glTextureId = GL11.glGenTextures();
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTextureId);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, TEX_WIDTH, TEX_HEIGHT, 0,
				GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
			uploadBuf = ByteBuffer.allocateDirect(TEX_HEIGHT * TEX_WIDTH * 4).order(ByteOrder.LITTLE_ENDIAN);
			allocated = true;
			dirty = true;
		}
		if (!dirty) {
			return glTextureId;
		}

		uploadBuf.clear();
		for (int i = 0; i < TOTAL_BLOCKS; i++) {
			long m = blockMasks[i];
			uploadBuf.putInt((int) (m & 0xFFFFFFFFL));
			uploadBuf.putInt((int) ((m >>> 32) & 0xFFFFFFFFL));
		}
		while (uploadBuf.hasRemaining()) {
			uploadBuf.put((byte) 0);
		}
		uploadBuf.flip();

		GL11.glBindTexture(GL11.GL_TEXTURE_2D, glTextureId);
		GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
		GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, TEX_WIDTH, TEX_HEIGHT,
			GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, uploadBuf);

		// Upload compact 32x(20*32) = 32x640 RGBA8 cutout-ID grid
		if (cutoutTexId == 0) {
			cutoutTexId = GL11.glGenTextures();
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, cutoutTexId);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, SIZE_X, SIZE_Y * SIZE_Z, 0,
				GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
			cutoutBuf = ByteBuffer.allocateDirect(TOTAL_BLOCKS * 4).order(ByteOrder.nativeOrder());
		}
		cutoutBuf.clear();
		for (int i = 0; i < TOTAL_BLOCKS; i++) {
			int id = cutoutIds[i] & 0xFFFF;
			cutoutBuf.put((byte) (id & 0xFF));
			cutoutBuf.put((byte) ((id >>> 8) & 0xFF));
			cutoutBuf.put((byte) 0);
			cutoutBuf.put((byte) 255);
		}
		cutoutBuf.flip();
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, cutoutTexId);
		GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
		GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, SIZE_X, SIZE_Y * SIZE_Z,
			GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, cutoutBuf);

		dirty = false;
		return glTextureId;
	}

	public int getCutoutTextureId() {
		return cutoutTexId;
	}

	public boolean isReady() {
		return minX != Integer.MIN_VALUE;
	}

	public int getMinX() { return minX; }
	public int getMinY() { return minY; }
	public int getMinZ() { return minZ; }

	public void cleanup() {
		if (glTextureId != 0) {
			GL11.glDeleteTextures(glTextureId);
			glTextureId = 0;
		}
		if (cutoutTexId != 0) {
			GL11.glDeleteTextures(cutoutTexId);
			cutoutTexId = 0;
		}
		allocated = false;
		reset();
	}
}
