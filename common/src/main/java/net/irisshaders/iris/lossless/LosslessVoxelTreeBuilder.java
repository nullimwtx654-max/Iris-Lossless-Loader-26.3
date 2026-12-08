package net.irisshaders.iris.lossless;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.AzaleaBlock;
import net.minecraft.world.level.block.BambooSaplingBlock;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.GlassBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.TintedGlassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Stripped shadow-only 64-tree hierarchical voxel occupancy builder for the Iris Lossless Loader.
 * Packs opaque shadow-casting blocks (and leaves) into a compact GPU RGBA8 texture with a strict
 * per-tick budget so chunk loading never stutters.
 */
public final class LosslessVoxelTreeBuilder {
	public static final int TEX_WIDTH = 2048;
	public static final int TEX_HEIGHT = 256;
	public static final int SECTION_HEIGHT = 16; // 256 blocks vertical coverage
	public static final int GRID_RADIUS = 6;     // 13 x 13 chunks = 208 x 208 blocks
	public static final int GRID_DIAMETER = GRID_RADIUS * 2 + 1;
	private static final int TOTAL_SECTIONS = GRID_DIAMETER * SECTION_HEIGHT * GRID_DIAMETER;

	private static final int NORMAL_MAX_SECTIONS_PER_TICK = 12;
	private static final long NORMAL_BUDGET_NS = 550_000L;
	private static final int WARMUP_MAX_SECTIONS_PER_TICK = 64;
	private static final long WARMUP_BUDGET_NS = 2_200_000L;
	private static final int MAX_NODES = (TEX_WIDTH * TEX_HEIGHT) / 2 - TOTAL_SECTIONS;

	private final int[] sectionDir = new int[TOTAL_SECTIONS];
	private final int[] nodeLo = new int[MAX_NODES];
	private final int[] nodeHi = new int[MAX_NODES];
	private final boolean[] sectionBuilt = new boolean[TOTAL_SECTIONS];
	private final long[] tmpLeaves = new long[64];

	private int nodeCount = 0;
	private int builtCount = 0;
	private int scanCursor = 0;
	private int centerChunkX = Integer.MIN_VALUE;
	private int centerChunkZ = Integer.MIN_VALUE;
	private int minBlockY = -64;

	private boolean gpuDirty = true;
	private int uploadCooldownTicks = 0;
	private int textureId = 0;
	private ByteBuffer uploadBuffer;
	private long lastTickGameTime = Long.MIN_VALUE;

	public void reset() {
		centerChunkX = Integer.MIN_VALUE;
		centerChunkZ = Integer.MIN_VALUE;
		nodeCount = 0;
		builtCount = 0;
		scanCursor = 0;
		for (int i = 0; i < TOTAL_SECTIONS; i++) {
			sectionDir[i] = 0xFFFFFFFF;
			sectionBuilt[i] = false;
		}
		gpuDirty = true;
		uploadCooldownTicks = 0;
		lastTickGameTime = Long.MIN_VALUE;
	}

	private boolean lastVegEnabled = true;

	public void tick(ClientLevel level, double camX, double camY, double camZ, boolean includeVegetation) {
		if (level == null) {
			return;
		}
		long gameTime = level.getGameTime();
		if (gameTime == lastTickGameTime) {
			return;
		}
		lastTickGameTime = gameTime;
		if (uploadCooldownTicks > 0) {
			uploadCooldownTicks--;
		}

		int pcx = ((int) Math.floor(camX)) >> 4;
		int pcz = ((int) Math.floor(camZ)) >> 4;
		int worldMinY = level.getMinY();
		int desiredMinY = Math.max(worldMinY, (((int) Math.floor(camY) - 112) >> 4) << 4);

		if (includeVegetation != lastVegEnabled) {
			lastVegEnabled = includeVegetation;
			reset();
		}
		if (centerChunkX == Integer.MIN_VALUE
			|| Math.abs(pcx - centerChunkX) >= 2
			|| Math.abs(pcz - centerChunkZ) >= 2
			|| Math.abs(desiredMinY - minBlockY) >= 32) {
			centerChunkX = pcx;
			centerChunkZ = pcz;
			minBlockY = desiredMinY;
			nodeCount = 0;
			builtCount = 0;
			scanCursor = 0;
			for (int i = 0; i < TOTAL_SECTIONS; i++) {
				sectionDir[i] = 0xFFFFFFFF;
				sectionBuilt[i] = false;
			}
			gpuDirty = true;
		}

		boolean warming = builtCount < (TOTAL_SECTIONS / 2);
		int maxSections = warming ? WARMUP_MAX_SECTIONS_PER_TICK : NORMAL_MAX_SECTIONS_PER_TICK;
		long budgetNs = warming ? WARMUP_BUDGET_NS : NORMAL_BUDGET_NS;
		long startNs = System.nanoTime();

		int processed = 0;
		int minCx = centerChunkX - GRID_RADIUS;
		int minCz = centerChunkZ - GRID_RADIUS;
		int minSecY = minBlockY >> 4;

		while (processed < maxSections && (System.nanoTime() - startNs) < budgetNs) {
			int idx = scanCursor;
			scanCursor = (scanCursor + 1) % TOTAL_SECTIONS;

			int lx = idx % GRID_DIAMETER;
			int rem = idx / GRID_DIAMETER;
			int lz = rem % GRID_DIAMETER;
			int ly = rem / GRID_DIAMETER;

			int cx = minCx + lx;
			int cz = minCz + lz;
			int secWorldY = minSecY + ly;

			LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
			if (chunk == null) {
				if (!sectionBuilt[idx]) {
					sectionBuilt[idx] = true;
					builtCount++;
				}
				processed++;
				continue;
			}

			int secArrayIdx = secWorldY - (level.getMinY() >> 4);
			LevelChunkSection[] sections = chunk.getSections();
			if (secArrayIdx < 0 || secArrayIdx >= sections.length) {
				if (sectionDir[idx] != 0xFFFFFFFF) {
					sectionDir[idx] = 0xFFFFFFFF;
					gpuDirty = true;
				}
				if (!sectionBuilt[idx]) {
					sectionBuilt[idx] = true;
					builtCount++;
				}
				processed++;
				continue;
			}

			LevelChunkSection sec = sections[secArrayIdx];
			if (sec == null || sec.hasOnlyAir()) {
				if (sectionDir[idx] != 0xFFFFFFFF) {
					sectionDir[idx] = 0xFFFFFFFF;
					gpuDirty = true;
				}
				if (!sectionBuilt[idx]) {
					sectionBuilt[idx] = true;
					builtCount++;
				}
				processed++;
				continue;
			}

			// Rebuild only unbuilt sections (or slow 2-section/tick background refresh when ready)
			if (sectionBuilt[idx] && processed >= 2) {
				break;
			}

			long coarseMask = 0L;
			int leafCount = 0;
			for (int cz4 = 0; cz4 < 4; cz4++) {
				for (int cy4 = 0; cy4 < 4; cy4++) {
					for (int cx4 = 0; cx4 < 4; cx4++) {
						long leafMask = 0L;
						int bx0 = cx4 << 2;
						int by0 = cy4 << 2;
						int bz0 = cz4 << 2;
						for (int dz = 0; dz < 4; dz++) {
							for (int dy = 0; dy < 4; dy++) {
								for (int dx = 0; dx < 4; dx++) {
									BlockState st = sec.getBlockState(bx0 + dx, by0 + dy, bz0 + dz);
									if (castsOpaqueShadow(st, includeVegetation)) {
										int bit = dx | (dy << 2) | (dz << 4);
										leafMask |= (1L << bit);
									}
								}
							}
						}
						if (leafMask != 0L) {
							int cBit = cx4 | (cy4 << 2) | (cz4 << 4);
							coarseMask |= (1L << cBit);
							tmpLeaves[leafCount++] = leafMask;
						}
					}
				}
			}

			if (coarseMask == 0L) {
				if (sectionDir[idx] != 0xFFFFFFFF) {
					sectionDir[idx] = 0xFFFFFFFF;
					gpuDirty = true;
				}
			} else if (nodeCount + 1 + leafCount < MAX_NODES) {
				int base = nodeCount;
				nodeLo[nodeCount] = (int) coarseMask;
				nodeHi[nodeCount] = (int) (coarseMask >>> 32);
				nodeCount++;
				for (int i = 0; i < leafCount; i++) {
					long lm = tmpLeaves[i];
					nodeLo[nodeCount] = (int) lm;
					nodeHi[nodeCount] = (int) (lm >>> 32);
					nodeCount++;
				}
				sectionDir[idx] = base;
				gpuDirty = true;
			}

			if (!sectionBuilt[idx]) {
				sectionBuilt[idx] = true;
				builtCount++;
			}
			processed++;
		}
	}

	private static boolean castsOpaqueShadow(BlockState state, boolean includeVegetation) {
		if (state == null || state.isAir()) {
			return false;
		}
		if (!state.getFluidState().isEmpty() && !state.canOcclude()) {
			return false;
		}
		Block block = state.getBlock();
		if (block instanceof StainedGlassBlock || block instanceof StainedGlassPaneBlock
			|| block instanceof GlassBlock || block instanceof TintedGlassBlock || block == Blocks.ICE) {
			return false;
		}
		// Fuzzy-grass fix: exclude all thin ground vegetation/flowers/crops/saplings
		if (block == Blocks.BARRIER || block == Blocks.LIGHT) {
			return false;
		}
		boolean isVeg = (block == Blocks.SHORT_GRASS || block == Blocks.TALL_GRASS || block == Blocks.FERN
			|| block == Blocks.LARGE_FERN || block == Blocks.DEAD_BUSH || block == Blocks.VINE
			|| block == Blocks.GLOW_LICHEN || block == Blocks.SUGAR_CANE || block instanceof BambooStalkBlock
			|| block instanceof BambooSaplingBlock || block instanceof AzaleaBlock
			|| state.is(BlockTags.FLOWERS) || state.is(BlockTags.SAPLINGS) || state.is(BlockTags.CROPS));
		if (isVeg) {
			return includeVegetation;
		}
		if (block instanceof SnowLayerBlock && state.getValue(SnowLayerBlock.LAYERS) <= 2) {
			return false;
		}
		if (block instanceof LeavesBlock || state.is(BlockTags.LEAVES)) {
			return true;
		}
		if (state.canOcclude()) {
			return true;
		}
		// Include non-full blocks with real shapes (fences, walls, doors, lanterns, bars, chests)
		// so the 4x4x4 micro-voxelizer refines them inside the 32x20x32 window
		try {
			return !state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
		} catch (Exception ignored) {
			return false;
		}
	}

	public int uploadIfDirty() {
		if (textureId == 0) {
			textureId = GL11.glGenTextures();
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, TEX_WIDTH, TEX_HEIGHT, 0,
				GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
			uploadBuffer = ByteBuffer.allocateDirect(TEX_WIDTH * TEX_HEIGHT * 4).order(ByteOrder.nativeOrder());
			gpuDirty = true;
		}

		if (!gpuDirty || uploadCooldownTicks > 0) {
			return textureId;
		}

		uploadBuffer.clear();
		// Directory: 1 uint32 per section (packed as 1 RGBA8 texel)
		for (int i = 0; i < TOTAL_SECTIONS; i++) {
			putU32(uploadBuffer, sectionDir[i]);
		}
		// Nodes: 2 RGBA8 texels per 64-bit node (lo, hi)
		for (int i = 0; i < nodeCount; i++) {
			putU32(uploadBuffer, nodeLo[i]);
			putU32(uploadBuffer, nodeHi[i]);
		}

		int totalTexels = TOTAL_SECTIONS + nodeCount * 2;
		int rows = Math.min(TEX_HEIGHT, (totalTexels + TEX_WIDTH - 1) / TEX_WIDTH);
		uploadBuffer.limit(rows * TEX_WIDTH * 4);
		uploadBuffer.position(0);

		GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
		GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
		GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, TEX_WIDTH, rows,
			GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, uploadBuffer);

		gpuDirty = false;
		uploadCooldownTicks = 4;
		return textureId;
	}

	private static void putU32(ByteBuffer buf, int v) {
		buf.put((byte) (v & 0xFF));
		buf.put((byte) ((v >>> 8) & 0xFF));
		buf.put((byte) ((v >>> 16) & 0xFF));
		buf.put((byte) ((v >>> 24) & 0xFF));
	}

	public int getGridMinBlockX() {
		return (centerChunkX - GRID_RADIUS) << 4;
	}

	public int getGridMinBlockY() {
		return minBlockY;
	}

	public int getGridMinBlockZ() {
		return (centerChunkZ - GRID_RADIUS) << 4;
	}

	public int getTotalSections() {
		return TOTAL_SECTIONS;
	}

	public void cleanup() {
		if (textureId != 0) {
			GL11.glDeleteTextures(textureId);
			textureId = 0;
		}
		reset();
	}
}
