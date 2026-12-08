package net.irisshaders.iris.lossless;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.BeaconBeamBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Stripped shadow-only stained-glass grid for Iris Lossless Loader.
 * Feeds stained-glass RGB tints into shadowcolor0/shadowcolor1 so Complementary's
 * colored shadows and colored light shafts work without geometry shadow rendering.
 */
public final class LosslessColoredGlassGridBuilder {
	public static final int SIZE_XZ = 64;
	public static final int SIZE_Y = 48;
	public static final int TEX_WIDTH = SIZE_XZ * SIZE_Y; // 3072
	public static final int TEX_HEIGHT = SIZE_XZ;         // 64

	private final byte[] rgba = new byte[TEX_WIDTH * TEX_HEIGHT * 4];
	private int minX = Integer.MIN_VALUE;
	private int minY = Integer.MIN_VALUE;
	private int minZ = Integer.MIN_VALUE;
	private boolean hasColoredGlass = false;
	private boolean dirty = true;
	private int textureId = 0;
	private ByteBuffer uploadBuf;
	private long lastScanTick = Long.MIN_VALUE;

	public void reset() {
		minX = Integer.MIN_VALUE;
		minY = Integer.MIN_VALUE;
		minZ = Integer.MIN_VALUE;
		hasColoredGlass = false;
		dirty = true;
		lastScanTick = Long.MIN_VALUE;
	}

	public void tick(ClientLevel level, double camX, double camY, double camZ) {
		if (level == null) {
			return;
		}
		long gt = level.getGameTime();
		if (gt - lastScanTick < 10L && minX != Integer.MIN_VALUE) {
			return;
		}
		lastScanTick = gt;

		int newMinX = (((int) Math.floor(camX) - SIZE_XZ / 2) >> 4) << 4;
		int newMinY = Math.max(level.getMinY(), (((int) Math.floor(camY) - SIZE_Y / 2) >> 4) << 4);
		int newMinZ = (((int) Math.floor(camZ) - SIZE_XZ / 2) >> 4) << 4;

		minX = newMinX;
		minY = newMinY;
		minZ = newMinZ;

		java.util.Arrays.fill(rgba, (byte) 0);
		boolean foundAny = false;

		int startCx = minX >> 4;
		int startCz = minZ >> 4;
		int startSy = minY >> 4;
		int minWorldSy = level.getMinY() >> 4;

		for (int czOff = 0; czOff < SIZE_XZ / 16; czOff++) {
			for (int cxOff = 0; cxOff < SIZE_XZ / 16; cxOff++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(startCx + cxOff, startCz + czOff);
				if (chunk == null) {
					continue;
				}
				LevelChunkSection[] sections = chunk.getSections();
				for (int syOff = 0; syOff < SIZE_Y / 16; syOff++) {
					int sIdx = (startSy + syOff) - minWorldSy;
					if (sIdx < 0 || sIdx >= sections.length) {
						continue;
					}
					LevelChunkSection sec = sections[sIdx];
					if (sec == null || sec.hasOnlyAir()) {
						continue;
					}
					int baseX = cxOff << 4;
					int baseY = syOff << 4;
					int baseZ = czOff << 4;
					for (int lz = 0; lz < 16; lz++) {
						for (int ly = 0; ly < 16; ly++) {
							for (int lx = 0; lx < 16; lx++) {
								BlockState st = sec.getBlockState(lx, ly, lz);
								Block blk = st.getBlock();
								if ((blk instanceof StainedGlassBlock || blk instanceof StainedGlassPaneBlock)
									&& blk instanceof BeaconBeamBlock beam) {
									int argb = beam.getColor().getTextureDiffuseColor();
									int gx = baseX + lx;
									int gy = baseY + ly;
									int gz = baseZ + lz;
									int texX = gx + gy * SIZE_XZ;
									int off = (gz * TEX_WIDTH + texX) * 4;
									rgba[off] = (byte) ((argb >>> 16) & 0xFF);
									rgba[off + 1] = (byte) ((argb >>> 8) & 0xFF);
									rgba[off + 2] = (byte) (argb & 0xFF);
									rgba[off + 3] = (byte) 255;
									foundAny = true;
								}
							}
						}
					}
				}
			}
		}

		hasColoredGlass = foundAny;
		dirty = true;
	}

	public boolean hasAnyColoredGlass() {
		return hasColoredGlass;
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
			uploadBuf = ByteBuffer.allocateDirect(rgba.length).order(ByteOrder.nativeOrder());
			dirty = true;
		}
		if (!dirty) {
			return textureId;
		}
		uploadBuf.clear();
		uploadBuf.put(rgba);
		uploadBuf.flip();
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
		GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
		GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, TEX_WIDTH, TEX_HEIGHT,
			GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, uploadBuf);
		dirty = false;
		return textureId;
	}

	public int getMinX() { return minX; }
	public int getMinY() { return minY; }
	public int getMinZ() { return minZ; }

	public void cleanup() {
		if (textureId != 0) {
			GL11.glDeleteTextures(textureId);
			textureId = 0;
		}
		reset();
	}
}
