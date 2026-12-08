package net.irisshaders.iris.lossless;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Captures exact 16x16 alpha-cutout masks (256 bits = 8 uint32s) directly from every loaded
 * resource-pack block sprite during mipmap generation. Enables pixel-accurate transparent shadows
 * for all leaves, stained/clear glass, trapdoors, doors, iron bars, grass, ferns, flowers, and
 * modded cutout blocks at near-zero GPU cost.
 */
public final class LosslessAlphaMaskAtlas {
	public static final int MAX_MASKS = 1024;
	public static final int TEX_WIDTH = 2048; // 256 masks * 8 texels per row
	public static final int TEX_HEIGHT = 4;   // 4 rows = 1024 masks

	private static final ConcurrentHashMap<Identifier, Integer> SPRITE_TO_ID = new ConcurrentHashMap<>();
	private static final Map<BlockState, Integer> STATE_TO_ID = new HashMap<>(512);
	private static final int[] PACKED_MASKS = new int[MAX_MASKS * 8];
	private static int maskCount = 1; // 0 = solid (no cutout)
	private static volatile boolean dirty = true;

	private static int textureId = 0;
	private static ByteBuffer uploadBuf;

	private LosslessAlphaMaskAtlas() {}

	/**
	 * Called from MixinSpriteContents when resource packs load/reload.
	 */
	public static void registerSprite(Identifier name, NativeImage img) {
		if (name == null || img == null) {
			return;
		}
		int w = img.getWidth();
		int h = img.getHeight();
		if (w <= 0 || h <= 0) {
			return;
		}

		int[] words = new int[8];
		int opaqueCount = 0;
		int transparentCount = 0;

		for (int y = 0; y < 16; y++) {
			int sy = Math.min(h - 1, (y * h) / 16);
			for (int x = 0; x < 16; x++) {
				int sx = Math.min(w - 1, (x * w) / 16);
				int argb = img.getPixel(sx, sy);
				int alpha = (argb >>> 24) & 0xFF;
				if (alpha >= 128) {
					opaqueCount++;
					int bitIdx = (y << 4) | x;
					words[bitIdx >>> 5] |= (1 << (bitIdx & 31));
				} else {
					transparentCount++;
				}
			}
		}

		// Only store sprites that actually have transparent cutout pixels
		if (transparentCount == 0 || opaqueCount == 0) {
			return;
		}

		synchronized (PACKED_MASKS) {
			Integer existing = SPRITE_TO_ID.get(name);
			int id;
			if (existing != null) {
				id = existing;
			} else {
				if (maskCount >= MAX_MASKS) {
					return;
				}
				id = maskCount++;
				SPRITE_TO_ID.put(name, id);
			}
			System.arraycopy(words, 0, PACKED_MASKS, id * 8, 8);
			STATE_TO_ID.clear();
			dirty = true;
		}
	}

	public static int getCutoutMaskId(BlockState state) {
		if (state == null || state.isAir()) {
			return 0;
		}
		Integer cached = STATE_TO_ID.get(state);
		if (cached != null) {
			return cached;
		}
		int id = 0;
		try {
			TextureAtlasSprite sprite = Minecraft.getInstance().getModelManager()
				.getBlockModelShaper().getParticleIcon(state);
			if (sprite != null && sprite.contents() != null) {
				Identifier spriteName = sprite.contents().name();
				Integer found = SPRITE_TO_ID.get(spriteName);
				if (found != null) {
					id = found;
				}
			}
		} catch (Exception ignored) {
			id = 0;
		}
		if (STATE_TO_ID.size() < 4096) {
			STATE_TO_ID.put(state, id);
		}
		return id;
	}

	public static int uploadIfDirty() {
		if (textureId == 0) {
			textureId = GL11.glGenTextures();
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, TEX_WIDTH, TEX_HEIGHT, 0,
				GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
			uploadBuf = ByteBuffer.allocateDirect(TEX_WIDTH * TEX_HEIGHT * 4).order(ByteOrder.nativeOrder());
			dirty = true;
		}
		if (!dirty) {
			return textureId;
		}

		synchronized (PACKED_MASKS) {
			uploadBuf.clear();
			for (int i = 0; i < MAX_MASKS * 8; i++) {
				int v = PACKED_MASKS[i];
				uploadBuf.put((byte) (v & 0xFF));
				uploadBuf.put((byte) ((v >>> 8) & 0xFF));
				uploadBuf.put((byte) ((v >>> 16) & 0xFF));
				uploadBuf.put((byte) ((v >>> 24) & 0xFF));
			}
			uploadBuf.flip();
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
			GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, TEX_WIDTH, TEX_HEIGHT,
				GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, uploadBuf);
			dirty = false;
		}
		return textureId;
	}

	public static int getMaskCount() {
		return maskCount - 1;
	}

	public static void cleanup() {
		if (textureId != 0) {
			GL11.glDeleteTextures(textureId);
			textureId = 0;
		}
		dirty = true;
	}
}
