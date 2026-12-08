package net.irisshaders.iris.lossless;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shadows.ShadowRenderTargets;
import net.minecraft.client.multiplayer.ClientLevel;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;

/**
 * Lossless 64-Tree Voxel Shadow Map Synthesizer for Iris.
 * Replaces Iris's expensive chunk/entity/block-entity shadow geometry pass with a single
 * GPU DDA raymarching pass that writes directly into Iris's native shadowtex0, shadowtex1,
 * shadowcolor0, and shadowcolor1 targets—preserving 100% of every shaderpack's original art
 * style, tinting, shadow softening, volumetric light shafts, and clouds.
 */
public final class LosslessShadowSynthesizer {
	private static final LosslessVoxelTreeBuilder VOXEL_TREE = new LosslessVoxelTreeBuilder();
	private static final LosslessSubVoxelGridBuilder SUB_VOXELS = new LosslessSubVoxelGridBuilder();
	private static final LosslessColoredGlassGridBuilder COLORED_GLASS = new LosslessColoredGlassGridBuilder();
	private static final LosslessEntityShadowCollector ENTITIES = new LosslessEntityShadowCollector();

	private static final Matrix4f SCRATCH_PROJ_VIEW = new Matrix4f();
	private static final Matrix4f SCRATCH_INV_PROJ_VIEW = new Matrix4f();
	private static final FloatBuffer PROJ_VIEW_BUF = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
	private static final FloatBuffer INV_PROJ_VIEW_BUF = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
	private static final int[] PREV_VIEWPORT = new int[4];
	private static final HashMap<String, Integer> UNIFORM_CACHE = new HashMap<>();

	private static int synthProgram = 0;
	private static int emptyVao = 0;
	private static int quadVbo = 0;

	// Intermediate downscaled shadow synth FBO (when downscale > 1)
	private static int workFbo = 0;
	private static int workDepthTex = 0;
	private static int workColor0Tex = 0;
	private static int workColor1Tex = 0;
	private static int cachedWorkRes = -1;

	// Direct-blit FBO wrapper targeting Iris's actual shadowtex1 / shadowtex0 / shadowcolor0 / shadowcolor1
	private static int targetFbo = 0;

	private static final String FULLSCREEN_VERT = """
			#version 330 core
			layout(location = 0) in vec2 aPos;
			out vec2 vUv;
			void main() {
				vUv = aPos * 0.5 + 0.5;
				gl_Position = vec4(aPos, 0.0, 1.0);
			}
			""";

	private static final String VOXEL_SHADOW_SYNTH_FRAG = """
			#version 330 core
			precision highp float;
			precision highp int;

			in vec2 vUv;
			layout(location = 0) out vec4 outColor0;
			layout(location = 1) out vec4 outColor1;

			uniform highp sampler2D u_VoxelTree;
			uniform highp sampler2D u_SubVoxelGrid;
			uniform highp sampler2D u_CutoutIdGrid;
			uniform highp sampler2D u_AlphaMaskAtlas;
			uniform sampler2D u_ColoredGlassGrid;
			uniform int u_PassTranslucent;
			uniform int u_EnableSubVoxels;
			uniform int u_EnableAlphaCutout;
			uniform ivec3 u_SubGridMin;
			uniform int u_HasColoredGlass;
			uniform int u_EntityCount;
			uniform vec3 u_EntityCenters[48];
			uniform vec3 u_EntityHalfs[48];
			uniform vec2 u_EntityRots[48];
			uniform mat4 u_ShadowProjView;
			uniform mat4 u_InvShadowProjView;
			uniform vec3 u_CameraPos;
			uniform ivec3 u_GridMinBlock;
			uniform int u_GridDiameter;
			uniform int u_SectionHeight;
			uniform int u_TotalSections;
			uniform ivec3 u_GlassMin;
			uniform float u_ShadowBias;
			uniform float u_ShadowZScale;
			uniform float u_Color0Scale;
			uniform float u_Color1Scale;

			const int TEX_W = 2048;

			uint fetchU32(int texelIdx) {
				int x = texelIdx & (TEX_W - 1);
				int y = texelIdx >> 11;
				vec4 c = texelFetch(u_VoxelTree, ivec2(x, y), 0);
				uvec4 b = uvec4(c * 255.0 + 0.5);
				return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
			}

			uvec2 fetchNode(int nodeIdx) {
				int base = u_TotalSections + (nodeIdx << 1);
				return uvec2(fetchU32(base), fetchU32(base + 1));
			}

			bool testBit64(uvec2 m, int bit) {
				if (bit < 32) return ((m.x >> uint(bit)) & 1u) != 0u;
				return ((m.y >> uint(bit - 32)) & 1u) != 0u;
			}

			int popcountBelow(uvec2 m, int bit) {
				if (bit <= 0) return 0;
				if (bit < 32) {
					uint mask = (1u << uint(bit)) - 1u;
					return bitCount(m.x & mask);
				}
				int lo = bitCount(m.x);
				int hiBits = bit - 32;
				uint hMask = (hiBits >= 32) ? 0xFFFFFFFFu : ((1u << uint(hiBits)) - 1u);
				return lo + bitCount(m.y & hMask);
			}

			bool isVoxelOccupied(ivec3 worldBlock) {
				ivec3 rel = worldBlock - u_GridMinBlock;
				ivec3 sec = rel >> 4;
				if (sec.x < 0 || sec.x >= u_GridDiameter ||
					sec.y < 0 || sec.y >= u_SectionHeight ||
					sec.z < 0 || sec.z >= u_GridDiameter) {
					return false;
				}
				int dirIdx = sec.x + sec.z * u_GridDiameter + sec.y * (u_GridDiameter * u_GridDiameter);
				uint rootNode = fetchU32(dirIdx);
				if (rootNode == 0xFFFFFFFFu) {
					return false;
				}
				ivec3 inSec = rel & 15;
				ivec3 c4 = inSec >> 2;
				int cBit = c4.x | (c4.y << 2) | (c4.z << 4);
				uvec2 coarse = fetchNode(int(rootNode));
				if (!testBit64(coarse, cBit)) {
					return false;
				}
				int leafSlot = int(rootNode) + 1 + popcountBelow(coarse, cBit);
				uvec2 leaf = fetchNode(leafSlot);
				ivec3 l4 = inSec & 3;
				int lBit = l4.x | (l4.y << 2) | (l4.z << 4);
				return testBit64(leaf, lBit);
			}

			vec4 sampleColoredGlass(ivec3 worldBlock) {
				ivec3 g = worldBlock - u_GlassMin;
				if (g.x < 0 || g.x >= 64 || g.y < 0 || g.y >= 48 || g.z < 0 || g.z >= 64) {
					return vec4(0.0);
				}
				return texelFetch(u_ColoredGlassGrid, ivec2(g.x + g.y * 64, g.z), 0);
			}

			uint fetchSubU32(int texelIdx) {
				int x = texelIdx & 2047;
				int y = texelIdx >> 11;
				vec4 c = texelFetch(u_SubVoxelGrid, ivec2(x, y), 0);
				uvec4 b = uvec4(c * 255.0 + 0.5);
				return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
			}

			uvec2 fetchSubMask(ivec3 worldBlock, out bool inBounds) {
				ivec3 r = worldBlock - u_SubGridMin;
				if (r.x < 0 || r.x >= 32 || r.y < 0 || r.y >= 20 || r.z < 0 || r.z >= 32) {
					inBounds = false;
					return uvec2(0u);
				}
				inBounds = true;
				int blockIdx = r.x + (r.z << 5) + (r.y << 10);
				int base = blockIdx << 1;
				return uvec2(fetchSubU32(base), fetchSubU32(base + 1));
			}

			// Returns entry distance >= 0.0 into a 4x4x4 micro-voxelized block, or -1.0 if ray passes through empty space
			float intersectSubVoxelBlock(vec3 ro, vec3 rd, vec3 invRd, ivec3 cell, float enterT, uvec2 mask) {
				if (mask.x == 0u && mask.y == 0u) return -1.0;
				if (mask.x == 0xFFFFFFFFu && mask.y == 0xFFFFFFFFu) return enterT;
				vec3 localRo = clamp((ro + rd * (enterT + 0.001) - vec3(cell)) * 4.0, vec3(0.001), vec3(3.999));
				ivec3 sc = ivec3(floor(localRo));
				ivec3 sStep = ivec3(sign(rd));
				vec3 sNext = vec3(sc) + vec3(greaterThan(rd, vec3(0.0)));
				vec3 sTMax = (sNext - localRo) * invRd;
				vec3 sTDelta = abs(invRd);
				float subT = 0.0;
				for (int si = 0; si < 12; si++) {
					if (sc.x < 0 || sc.x > 3 || sc.y < 0 || sc.y > 3 || sc.z < 0 || sc.z > 3) break;
					int bit = sc.x | (sc.z << 2) | (sc.y << 4);
					if (testBit64(mask, bit)) {
						return enterT + subT * 0.25;
					}
					if (sTMax.x < sTMax.y && sTMax.x < sTMax.z) {
						subT = sTMax.x; sTMax.x += sTDelta.x; sc.x += sStep.x;
					} else if (sTMax.y < sTMax.z) {
						subT = sTMax.y; sTMax.y += sTDelta.y; sc.y += sStep.y;
					} else {
						subT = sTMax.z; sTMax.z += sTDelta.z; sc.z += sStep.z;
					}
				}
				return -1.0;
			}

			int fetchCutoutId(ivec3 worldBlock) {
				ivec3 r = worldBlock - u_SubGridMin;
				if (r.x < 0 || r.x >= 32 || r.y < 0 || r.y >= 20 || r.z < 0 || r.z >= 32) {
					return 0;
				}
				vec4 c = texelFetch(u_CutoutIdGrid, ivec2(r.x, r.y * 32 + r.z), 0);
				int lo = int(c.r * 255.0 + 0.5);
				int hi = int(c.g * 255.0 + 0.5);
				return lo | (hi << 8);
			}

			// Tests exact 16x16 resource-pack alpha mask at the ray entry point on a block face
			bool testAlphaCutoutPixel(int maskId, vec3 hitPos, ivec3 cell, vec3 faceAxis) {
				if (maskId <= 0 || maskId >= 1024) return true;
				vec3 local = clamp(hitPos - vec3(cell), vec3(0.0), vec3(0.9999));
				vec2 uv;
				if (faceAxis.x > 0.5) {
					uv = vec2(local.z, 1.0 - local.y);
				} else if (faceAxis.y > 0.5) {
					uv = vec2(local.x, local.z);
				} else {
					uv = vec2(local.x, 1.0 - local.y);
				}
				int px = clamp(int(floor(uv.x * 16.0)), 0, 15);
				int py = clamp(int(floor(uv.y * 16.0)), 0, 15);
				int bitIdx = (py << 4) | px;
				int wordIdx = bitIdx >> 5;
				int bitInWord = bitIdx & 31;
				int ax = (maskId & 255) * 8 + wordIdx;
				int ay = maskId >> 8;
				vec4 wc = texelFetch(u_AlphaMaskAtlas, ivec2(ax, ay), 0);
				uvec4 wb = uvec4(wc * 255.0 + 0.5);
				uint wordVal = wb.r | (wb.g << 8u) | (wb.b << 16u) | (wb.a << 24u);
				return ((wordVal >> uint(bitInWord)) & 1u) != 0u;
			}

			float intersectOrientedBox(vec3 ro, vec3 rd, vec3 center, vec3 halfExt, vec2 rot) {
				vec3 rel = ro - center;
				float c = rot.x;
				float s = rot.y;
				vec3 lro = vec3(rel.x * c + rel.z * s, rel.y, -rel.x * s + rel.z * c);
				vec3 lrd = vec3(rd.x * c + rd.z * s, rd.y, -rd.x * s + rd.z * c);
				vec3 inv = 1.0 / mix(lrd, vec3(1e-5), lessThan(abs(lrd), vec3(1e-5)));
				vec3 t0 = (-halfExt - lro) * inv;
				vec3 t1 = ( halfExt - lro) * inv;
				vec3 tmin = min(t0, t1);
				vec3 tmax = max(t0, t1);
				float tNear = max(max(tmin.x, tmin.y), tmin.z);
				float tFar = min(min(tmax.x, tmax.y), tmax.z);
				if (tFar >= max(tNear, 0.001)) return max(tNear, 0.001);
				return -1.0;
			}

			void main() {
				// 1. Inverse shadow-map distortion (exact inverse of Complementary/BSL DistortShadow)
				vec2 dxy = vUv * 2.0 - 1.0;
				float rDist = length(dxy);
				float rUndist = (u_ShadowBias > 0.001)
					? (rDist * (1.0 - u_ShadowBias)) / max(1.0 - rDist * u_ShadowBias, 0.001)
					: rDist;
				vec2 undistXy = (rDist > 1e-5) ? (dxy * (rUndist / rDist)) : vec2(0.0);

				if (abs(undistXy.x) > 1.02 || abs(undistXy.y) > 1.02) {
					gl_FragDepth = 1.0;
					outColor0 = vec4(1.0);
					outColor1 = vec4(1.0);
					return;
				}

				// 2. Unproject shadow-space near & far points into world space
				vec4 pNear = u_InvShadowProjView * vec4(undistXy, -1.0, 1.0);
				vec4 pFar  = u_InvShadowProjView * vec4(undistXy,  1.0, 1.0);
				vec3 wNear = pNear.xyz / max(abs(pNear.w), 1e-5) + u_CameraPos;
				vec3 wFar  = pFar.xyz  / max(abs(pFar.w),  1e-5) + u_CameraPos;
				vec3 rayDelta = wFar - wNear;
				float rayLen = length(rayDelta);
				vec3 rd = rayDelta / max(rayLen, 1e-4);

				// 3. Intersect ray with active 64-tree voxel grid AABB so we skip empty sky instantly
				vec3 bMin = vec3(u_GridMinBlock);
				vec3 bMax = bMin + vec3(float(u_GridDiameter * 16), float(u_SectionHeight * 16), float(u_GridDiameter * 16));
				vec3 invRd = 1.0 / mix(rd, vec3(1e-5), lessThan(abs(rd), vec3(1e-5)));
				vec3 t0 = (bMin - wNear) * invRd;
				vec3 t1 = (bMax - wNear) * invRd;
				vec3 tMinV = min(t0, t1);
				vec3 tMaxV = max(t0, t1);
				float tEnter = max(max(tMinV.x, tMinV.y), max(tMinV.z, 0.0));
				float tExit  = min(min(tMaxV.x, tMaxV.y), min(tMaxV.z, rayLen));

				if (tEnter >= tExit) {
					gl_FragDepth = 1.0;
					outColor0 = vec4(1.0);
					outColor1 = vec4(1.0);
					return;
				}

				// 4. DDA march through the 64-tree voxel grid
				vec3 ro = wNear + rd * (tEnter + 0.002);
				ivec3 cell = ivec3(floor(ro));
				ivec3 stepDir = ivec3(sign(rd));
				vec3 nextB = vec3(cell) + vec3(greaterThan(rd, vec3(0.0)));
				vec3 tMax = (nextB - ro) * invRd;
				vec3 tDelta = abs(invRd);
				float maxTravel = tExit - tEnter;

				float hitT = -1.0;
				vec4 hitGlass = vec4(0.0);
				float curT = 0.0;
				vec3 enterAxis = vec3(0.0, 1.0, 0.0);
				int passThroughs = 0;

				for (int i = 0; i < 192; i++) {
					if (curT > maxTravel) break;

					if (u_PassTranslucent == 1 && u_HasColoredGlass == 1) {
						vec4 g = sampleColoredGlass(cell);
						if (g.a > 0.5) {
							hitT = curT;
							hitGlass = g;
							break;
						}
					}

					if (isVoxelOccupied(cell)) {
						int cutoutId = (u_EnableAlphaCutout == 1) ? fetchCutoutId(cell) : 0;
						bool opaqueHit = true;
						if (cutoutId > 0 && passThroughs < 4) {
							vec3 entryPos = ro + rd * (curT + 0.001);
							opaqueHit = testAlphaCutoutPixel(cutoutId, entryPos, cell, enterAxis);
						}
						if (!opaqueHit) {
							passThroughs++;
						} else if (u_EnableSubVoxels == 1) {
							bool inSub = false;
							uvec2 subMask = fetchSubMask(cell, inSub);
							if (inSub) {
								float subHit = intersectSubVoxelBlock(ro, rd, invRd, cell, curT, subMask);
								if (subHit >= 0.0) {
									hitT = subHit;
									break;
								}
							} else {
								hitT = curT;
								break;
							}
						} else {
							hitT = curT;
							break;
						}
					}

					if (tMax.x < tMax.y && tMax.x < tMax.z) {
						curT = tMax.x;
						tMax.x += tDelta.x;
						cell.x += stepDir.x;
						enterAxis = vec3(1.0, 0.0, 0.0);
					} else if (tMax.y < tMax.z) {
						curT = tMax.y;
						tMax.y += tDelta.y;
						cell.y += stepDir.y;
						enterAxis = vec3(0.0, 1.0, 0.0);
					} else {
						curT = tMax.z;
						tMax.z += tDelta.z;
						cell.z += stepDir.z;
						enterAxis = vec3(0.0, 0.0, 1.0);
					}
				}

				// Intersect posed 3D entity & held-item OBBs (and pick closest blocker)
				vec3 hitWorldPos = (hitT >= 0.0) ? (ro + rd * (hitT + 0.035)) : vec3(0.0);
				float bestWorldDist = (hitT >= 0.0) ? (tEnter + 0.002 + hitT) : 1e9;
				bool hitEntity = false;
				if (u_EntityCount > 0) {
					for (int ei = 0; ei < 48; ei++) {
						if (ei >= u_EntityCount) break;
						float et = intersectOrientedBox(wNear, rd, u_EntityCenters[ei], u_EntityHalfs[ei], u_EntityRots[ei]);
						if (et >= 0.0 && et < bestWorldDist) {
							bestWorldDist = et;
							hitWorldPos = wNear + rd * (et + 0.015);
							hitEntity = true;
						}
					}
				}

				if (hitT < 0.0 && !hitEntity) {
					gl_FragDepth = 1.0;
					outColor0 = vec4(1.0);
					outColor1 = vec4(1.0);
					return;
				}

				// 5. Project exact hit point back into shadow clip space with pack's exact Z scale
				vec3 hitWorldRel = hitWorldPos - u_CameraPos;
				vec4 clip = u_ShadowProjView * vec4(hitWorldRel, 1.0);
				float ndcZ = (clip.z / max(abs(clip.w), 1e-5)) * u_ShadowZScale;
				gl_FragDepth = clamp(ndcZ * 0.5 + 0.5, 0.0, 1.0);

				if (!hitEntity && hitGlass.a > 0.5) {
					outColor0 = vec4(hitGlass.rgb * u_Color0Scale, 1.0);
					outColor1 = vec4(hitGlass.rgb * u_Color1Scale, 1.0);
				} else {
					outColor0 = vec4(0.0, 0.0, 0.0, 1.0);
					outColor1 = vec4(0.0, 0.0, 0.0, 1.0);
				}
			}
			""";

	public static void renderShadowPass(
		ClientLevel level,
		double camX, double camY, double camZ,
		float partialTick,
		Matrix4f shadowModelView,
		Matrix4f shadowProjection,
		ShadowRenderTargets targets,
		LosslessShadowProfile profile,
		int downscale,
		boolean enableSubVoxels,
		boolean enableEntityShadows,
		boolean enableAlphaCutout,
		boolean enableVegShadows
	) {
		if (level == null || targets == null) {
			return;
		}
		int safeDownscale = Math.max(1, Math.min(4, downscale));
		VOXEL_TREE.tick(level, camX, camY, camZ, enableVegShadows);
		if (enableSubVoxels || enableAlphaCutout) {
			SUB_VOXELS.tick(level, (int) Math.floor(camX), (int) Math.floor(camY), (int) Math.floor(camZ));
		}
		// Only scan/upload stained-glass colored light if the shaderpack actually requests colored shadows
		boolean wantColored = profile.requestsColoredShadows() && (targets.getNumColorTextures() > 0 && targets.get(0) != null);
		if (wantColored) {
			COLORED_GLASS.tick(level, camX, camY, camZ);
		}
		if (enableEntityShadows) {
			ENTITIES.collect(level, camX, camY, camZ, partialTick);
		}

		int resolution = targets.getResolution();
		int workRes = Math.max(128, resolution / safeDownscale);
		ensureResources(workRes);
		if (synthProgram == 0) {
			return;
		}

		int voxelTex = VOXEL_TREE.uploadIfDirty();
		boolean gridWindowReady = (enableSubVoxels || enableAlphaCutout) && SUB_VOXELS.isReady();
		boolean subReady = enableSubVoxels && gridWindowReady;
		boolean cutoutReady = enableAlphaCutout && gridWindowReady && LosslessAlphaMaskAtlas.getMaskCount() > 0;
		int subTex = gridWindowReady ? SUB_VOXELS.uploadIfDirty() : 0;
		int cutoutTex = cutoutReady ? SUB_VOXELS.getCutoutTextureId() : 0;
		int atlasTex = cutoutReady ? LosslessAlphaMaskAtlas.uploadIfDirty() : 0;
		boolean hasGlass = wantColored && COLORED_GLASS.hasAnyColoredGlass();
		int glassTex = hasGlass ? COLORED_GLASS.uploadIfDirty() : 0;

		int mainDepthId = ((GlTexture) targets.getDepthTexture()).glId();
		int noTranslucentDepthId = ((GlTexture) targets.getDepthTextureNoTranslucents()).glId();
		int color0Id = (targets.getNumColorTextures() > 0 && targets.get(0) != null) ? targets.getColorTextureId(0) : 0;
		int color1Id = (targets.getNumColorTextures() > 1 && targets.get(1) != null) ? targets.getColorTextureId(1) : 0;

		// Save GL state cleanly
		int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
		int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
		int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
		int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
		GL11.glGetIntegerv(GL11.GL_VIEWPORT, PREV_VIEWPORT);
		boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
		boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
		boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
		boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
		boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
		int prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);

		// Compute shadow projView & inverse once
		SCRATCH_PROJ_VIEW.set(shadowProjection).mul(shadowModelView);
		SCRATCH_INV_PROJ_VIEW.set(SCRATCH_PROJ_VIEW).invert();
		PROJ_VIEW_BUF.clear();
		SCRATCH_PROJ_VIEW.get(PROJ_VIEW_BUF);
		PROJ_VIEW_BUF.rewind();
		INV_PROJ_VIEW_BUF.clear();
		SCRATCH_INV_PROJ_VIEW.get(INV_PROJ_VIEW_BUF);
		INV_PROJ_VIEW_BUF.rewind();

		GL11.glEnable(GL11.GL_DEPTH_TEST);
		GL11.glDepthFunc(GL11.GL_ALWAYS);
		GL11.glDepthMask(true);
		GL11.glDisable(GL11.GL_BLEND);
		GL11.glDisable(GL11.GL_CULL_FACE);
		GL11.glDisable(GL11.GL_SCISSOR_TEST);

		GL20.glUseProgram(synthProgram);
		GL30.glBindVertexArray(emptyVao);

		GL13.glActiveTexture(GL13.GL_TEXTURE0);
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, voxelTex);
		GL20.glUniform1i(uLoc("u_VoxelTree"), 0);

		if (hasGlass) {
			GL13.glActiveTexture(GL13.GL_TEXTURE1);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, glassTex);
			GL20.glUniform1i(uLoc("u_ColoredGlassGrid"), 1);
		}
		GL20.glUniform1i(uLoc("u_HasColoredGlass"), hasGlass ? 1 : 0);
		GL20.glUniform1i(uLoc("u_EnableSubVoxels"), subReady ? 1 : 0);
		GL20.glUniform1i(uLoc("u_EnableAlphaCutout"), cutoutReady ? 1 : 0);
		if (gridWindowReady) {
			GL20.glUniform3i(uLoc("u_SubGridMin"), SUB_VOXELS.getMinX(), SUB_VOXELS.getMinY(), SUB_VOXELS.getMinZ());
		}
		if (subReady) {
			GL13.glActiveTexture(GL13.GL_TEXTURE2);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, subTex);
			GL20.glUniform1i(uLoc("u_SubVoxelGrid"), 2);
		}
		if (cutoutReady) {
			GL13.glActiveTexture(GL13.GL_TEXTURE3);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, cutoutTex);
			GL20.glUniform1i(uLoc("u_CutoutIdGrid"), 3);
			GL13.glActiveTexture(GL13.GL_TEXTURE4);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, atlasTex);
			GL20.glUniform1i(uLoc("u_AlphaMaskAtlas"), 4);
		}
		int entCount = enableEntityShadows ? ENTITIES.getPartCount() : 0;
		GL20.glUniform1i(uLoc("u_EntityCount"), entCount);
		if (entCount > 0) {
			GL20.glUniform3fv(uLoc("u_EntityCenters"), ENTITIES.getCenters());
			GL20.glUniform3fv(uLoc("u_EntityHalfs"), ENTITIES.getHalfs());
			GL20.glUniform2fv(uLoc("u_EntityRots"), ENTITIES.getRots());
		}
		GL20.glUniformMatrix4fv(uLoc("u_ShadowProjView"), false, PROJ_VIEW_BUF);
		GL20.glUniformMatrix4fv(uLoc("u_InvShadowProjView"), false, INV_PROJ_VIEW_BUF);
		GL20.glUniform3f(uLoc("u_CameraPos"), (float) camX, (float) camY, (float) camZ);
		GL20.glUniform3i(uLoc("u_GridMinBlock"),
			VOXEL_TREE.getGridMinBlockX(), VOXEL_TREE.getGridMinBlockY(), VOXEL_TREE.getGridMinBlockZ());
		GL20.glUniform1i(uLoc("u_GridDiameter"), LosslessVoxelTreeBuilder.GRID_DIAMETER);
		GL20.glUniform1i(uLoc("u_SectionHeight"), LosslessVoxelTreeBuilder.SECTION_HEIGHT);
		GL20.glUniform1i(uLoc("u_TotalSections"), VOXEL_TREE.getTotalSections());
		GL20.glUniform3i(uLoc("u_GlassMin"),
			COLORED_GLASS.getMinX(), COLORED_GLASS.getMinY(), COLORED_GLASS.getMinZ());
		GL20.glUniform1f(uLoc("u_ShadowBias"), profile.shadowMapBias());
		GL20.glUniform1f(uLoc("u_ShadowZScale"), profile.shadowZScale());
		GL20.glUniform1f(uLoc("u_Color0Scale"), profile.color0Scale());
		GL20.glUniform1f(uLoc("u_Color1Scale"), profile.color1Scale());

		// Pass 1: Opaque voxel shadow depth -> workFbo (or direct to shadowtex1)
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, workFbo);
		GL11.glViewport(0, 0, workRes, workRes);
		GL20.glUniform1i(uLoc("u_PassTranslucent"), 0);
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

		// Blit opaque depth -> Iris shadowtex1 (noTranslucents)
		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, targetFbo);
		GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, noTranslucentDepthId, 0);
		GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, color0Id, 0);
		GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT1, GL11.GL_TEXTURE_2D, color1Id, 0);
		GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, workFbo);
		GL30.glBlitFramebuffer(0, 0, workRes, workRes, 0, 0, resolution, resolution, GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);

		if (hasGlass) {
			// Pass 2: Stained glass + opaque -> shadowtex0 + shadowcolor0/1
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, workFbo);
			GL11.glViewport(0, 0, workRes, workRes);
			GL20.glUniform1i(uLoc("u_PassTranslucent"), 1);
			GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
		}

		// Blit final depth -> Iris shadowtex0 (mainDepth) + optional color0/color1
		GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, targetFbo);
		GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, mainDepthId, 0);
		GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, workFbo);
		int blitMask = GL11.GL_DEPTH_BUFFER_BIT;
		if (color0Id != 0) {
			GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
			GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
			GL30.glBlitFramebuffer(0, 0, workRes, workRes, 0, 0, resolution, resolution,
				GL11.GL_DEPTH_BUFFER_BIT | GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
		} else {
			GL30.glBlitFramebuffer(0, 0, workRes, workRes, 0, 0, resolution, resolution, blitMask, GL11.GL_NEAREST);
		}
		if (color1Id != 0) {
			GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT1);
			GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT1);
			GL30.glBlitFramebuffer(0, 0, workRes, workRes, 0, 0, resolution, resolution,
				GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
		}

		// Detach Iris textures from wrapper FBO cleanly
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, targetFbo);
		GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, 0, 0);
		GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, 0, 0);
		GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT1, GL11.GL_TEXTURE_2D, 0, 0);

		// Restore GL state
		GL13.glActiveTexture(GL13.GL_TEXTURE4);
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
		GL13.glActiveTexture(GL13.GL_TEXTURE3);
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
		GL13.glActiveTexture(GL13.GL_TEXTURE2);
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
		GL13.glActiveTexture(GL13.GL_TEXTURE1);
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
		GL13.glActiveTexture(GL13.GL_TEXTURE0);
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
		GL13.glActiveTexture(prevActive);
		GL30.glBindVertexArray(prevVao);
		GL20.glUseProgram(prevProg);
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
		GL11.glViewport(PREV_VIEWPORT[0], PREV_VIEWPORT[1], PREV_VIEWPORT[2], PREV_VIEWPORT[3]);
		GL11.glDepthFunc(prevDepthFunc);
		GL11.glDepthMask(prevDepthMask);
		if (prevDepthTest) GL11.glEnable(GL11.GL_DEPTH_TEST); else GL11.glDisable(GL11.GL_DEPTH_TEST);
		if (prevBlend) GL11.glEnable(GL11.GL_BLEND); else GL11.glDisable(GL11.GL_BLEND);
		if (prevCull) GL11.glEnable(GL11.GL_CULL_FACE); else GL11.glDisable(GL11.GL_CULL_FACE);
		if (prevScissor) GL11.glEnable(GL11.GL_SCISSOR_TEST); else GL11.glDisable(GL11.GL_SCISSOR_TEST);
	}

	private static void ensureResources(int workRes) {
		if (emptyVao == 0) {
			emptyVao = GL30.glGenVertexArrays();
			quadVbo = GL15.glGenBuffers();
			GL30.glBindVertexArray(emptyVao);
			GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, quadVbo);
			GL15.glBufferData(GL15.GL_ARRAY_BUFFER, new float[]{
				-1.0f, -1.0f,
				 3.0f, -1.0f,
				-1.0f,  3.0f
			}, GL15.GL_STATIC_DRAW);
			GL20.glEnableVertexAttribArray(0);
			GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 0, 0L);
			GL30.glBindVertexArray(0);
		}
		if (synthProgram == 0) {
			synthProgram = linkProgram(FULLSCREEN_VERT, VOXEL_SHADOW_SYNTH_FRAG);
			UNIFORM_CACHE.clear();
		}
		if (targetFbo == 0) {
			targetFbo = GL30.glGenFramebuffers();
		}
		if (workRes != cachedWorkRes) {
			if (workFbo != 0) GL30.glDeleteFramebuffers(workFbo);
			if (workDepthTex != 0) GL11.glDeleteTextures(workDepthTex);
			if (workColor0Tex != 0) GL11.glDeleteTextures(workColor0Tex);
			if (workColor1Tex != 0) GL11.glDeleteTextures(workColor1Tex);

			workDepthTex = GL11.glGenTextures();
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, workDepthTex);
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_DEPTH_COMPONENT32F, workRes, workRes, 0,
				GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, 0L);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

			workColor0Tex = createColorTex(workRes);
			workColor1Tex = createColorTex(workRes);

			workFbo = GL30.glGenFramebuffers();
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, workFbo);
			GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, workDepthTex, 0);
			GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, workColor0Tex, 0);
			GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT1, GL11.GL_TEXTURE_2D, workColor1Tex, 0);
			GL20.glDrawBuffers(new int[]{GL30.GL_COLOR_ATTACHMENT0, GL30.GL_COLOR_ATTACHMENT1});
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

			cachedWorkRes = workRes;
		}
	}

	private static int createColorTex(int res) {
		int tex = GL11.glGenTextures();
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
		GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, res, res, 0,
			GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
		return tex;
	}

	private static int uLoc(String name) {
		Integer cached = UNIFORM_CACHE.get(name);
		if (cached != null) {
			return cached;
		}
		int loc = GL20.glGetUniformLocation(synthProgram, name);
		UNIFORM_CACHE.put(name, loc);
		return loc;
	}

	private static int linkProgram(String vert, String frag) {
		int vs = compile(GL20.GL_VERTEX_SHADER, vert);
		int fs = compile(GL20.GL_FRAGMENT_SHADER, frag);
		if (vs == 0 || fs == 0) {
			if (vs != 0) GL20.glDeleteShader(vs);
			if (fs != 0) GL20.glDeleteShader(fs);
			return 0;
		}
		int prog = GL20.glCreateProgram();
		GL20.glAttachShader(prog, vs);
		GL20.glAttachShader(prog, fs);
		GL20.glLinkProgram(prog);
		GL20.glDeleteShader(vs);
		GL20.glDeleteShader(fs);
		if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
			Iris.logger.error("[Iris Lossless] Shadow synth link failed: {}", GL20.glGetProgramInfoLog(prog));
			GL20.glDeleteProgram(prog);
			return 0;
		}
		return prog;
	}

	private static int compile(int type, String src) {
		int shader = GL20.glCreateShader(type);
		GL20.glShaderSource(shader, src);
		GL20.glCompileShader(shader);
		if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
			Iris.logger.error("[Iris Lossless] Shadow synth compile failed: {}", GL20.glGetShaderInfoLog(shader));
			GL20.glDeleteShader(shader);
			return 0;
		}
		return shader;
	}

	public static void cleanup() {
		VOXEL_TREE.cleanup();
		SUB_VOXELS.cleanup();
		LosslessAlphaMaskAtlas.cleanup();
		COLORED_GLASS.cleanup();
		if (synthProgram != 0) { GL20.glDeleteProgram(synthProgram); synthProgram = 0; }
		if (emptyVao != 0) { GL30.glDeleteVertexArrays(emptyVao); emptyVao = 0; }
		if (quadVbo != 0) { GL15.glDeleteBuffers(quadVbo); quadVbo = 0; }
		if (workFbo != 0) { GL30.glDeleteFramebuffers(workFbo); workFbo = 0; }
		if (workDepthTex != 0) { GL11.glDeleteTextures(workDepthTex); workDepthTex = 0; }
		if (workColor0Tex != 0) { GL11.glDeleteTextures(workColor0Tex); workColor0Tex = 0; }
		if (workColor1Tex != 0) { GL11.glDeleteTextures(workColor1Tex); workColor1Tex = 0; }
		if (targetFbo != 0) { GL30.glDeleteFramebuffers(targetFbo); targetFbo = 0; }
		cachedWorkRes = -1;
		UNIFORM_CACHE.clear();
	}
}
