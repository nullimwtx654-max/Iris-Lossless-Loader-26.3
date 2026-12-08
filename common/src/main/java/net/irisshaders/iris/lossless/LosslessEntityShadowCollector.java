package net.irisshaders.iris.lossless;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Collects posed 3D oriented bounding boxes (Head, Torso, walking Legs & Arms, Held Items,
 * and mob bodies) for nearby entities so Iris's synthesized shadow map renders crisp entity
 * shadows without running any geometry entity shadow pass.
 */
public final class LosslessEntityShadowCollector {
	public static final int MAX_MODEL_PARTS = 48;

	private final float[] centers = new float[MAX_MODEL_PARTS * 3];
	private final float[] halfs = new float[MAX_MODEL_PARTS * 3];
	private final float[] rots = new float[MAX_MODEL_PARTS * 2];
	private final List<Entity> scratchEntities = new ArrayList<>(32);
	private int partCount = 0;

	public void collect(ClientLevel level, double camX, double camY, double camZ, float partialTick) {
		partCount = 0;
		if (level == null) {
			return;
		}
		scratchEntities.clear();
		double maxDistSq = 44.0 * 44.0;
		for (Entity e : level.entitiesForRendering()) {
			if (e == null || !e.isAlive() || e.isInvisible()) {
				continue;
			}
			double dx = e.getX() - camX;
			double dy = e.getY() - camY;
			double dz = e.getZ() - camZ;
			if (dx * dx + dy * dy + dz * dz <= maxDistSq) {
				scratchEntities.add(e);
			}
		}

		// Prioritize player first, then closest entities
		Player localPlayer = Minecraft.getInstance().player;
		scratchEntities.sort((a, b) -> {
			if (a == localPlayer) return -1;
			if (b == localPlayer) return 1;
			double da = a.distanceToSqr(camX, camY, camZ);
			double db = b.distanceToSqr(camX, camY, camZ);
			return Double.compare(da, db);
		});

		for (int i = 0; i < scratchEntities.size() && partCount < MAX_MODEL_PARTS; i++) {
			appendEntityParts(scratchEntities.get(i), partialTick);
		}
	}

	private void appendEntityParts(Entity entity, float partialTick) {
		Vec3 pos = entity.getPosition(partialTick);
		float h = entity.getBbHeight();
		float w = entity.getBbWidth();

		float bodyYawDeg = (entity instanceof LivingEntity le)
			? Mth.rotLerp(partialTick, le.yBodyRotO, le.yBodyRot)
			: Mth.rotLerp(partialTick, entity.yRotO, entity.getYRot());
		float headYawDeg = (entity instanceof LivingEntity le)
			? Mth.rotLerp(partialTick, le.yHeadRotO, le.yHeadRot)
			: bodyYawDeg;

		float bodyRad = (float) Math.toRadians(bodyYawDeg);
		float headRad = (float) Math.toRadians(headYawDeg);
		float bc = Mth.cos(bodyRad), bs = Mth.sin(bodyRad);
		float hc = Mth.cos(headRad), hs = Mth.sin(headRad);
		float rx = -bc, rz = -bs;
		float fx = -bs, fz = bc;

		boolean humanoid = (entity instanceof Player) || (h >= 1.35f && h <= 2.95f && w <= 0.9f);
		float walkSwing = 0.0f;
		if (entity instanceof LivingEntity le) {
			float wPos = le.walkAnimation.position(partialTick);
			float wSpd = le.walkAnimation.speed(partialTick);
			walkSwing = Mth.sin(wPos * 0.6662f) * 0.22f * wSpd;
		}

		if (humanoid) {
			boolean isPlayer = entity instanceof Player;
			boolean crouching = entity.isCrouching();
			float scale = isPlayer ? (crouching ? 1.0f : (h / 1.80f)) : (h / 1.80f);
			float crouchLean = crouching ? 0.12f : 0.0f;

			float headHalf = 0.25f * scale;
			float torsoHalfX = 0.25f * scale;
			float torsoHalfY = (crouching ? 0.34f : 0.375f) * scale;
			float torsoHalfZ = 0.125f * scale;
			float legHalfX = 0.125f * scale;
			float legHalfY = ((crouching ? 0.31f : 0.375f) + 0.03f) * scale;
			float legHalfZ = 0.125f * scale;
			float armHalfX = 0.125f * scale;
			float armHalfY = (crouching ? 0.34f : 0.375f) * scale;
			float armHalfZ = 0.125f * scale;

			float legTopY = (float) pos.y + (crouching ? 0.62f : 0.75f) * scale;
			float legCy = legTopY - legHalfY;
			float torsoCy = legTopY + torsoHalfY - 0.02f;
			float headCy = torsoCy + torsoHalfY + headHalf - 0.02f;

			// Head + Torso
			putPart((float) pos.x + fx * (crouchLean * 1.15f), headCy, (float) pos.z + fz * (crouchLean * 1.15f),
				headHalf, headHalf, headHalf, hc, hs);
			putPart((float) pos.x + fx * (crouchLean * 0.65f), torsoCy, (float) pos.z + fz * (crouchLean * 0.65f),
				torsoHalfX, torsoHalfY, torsoHalfZ, bc, bs);

			// Left & Right Legs
			float legOffX = 0.125f * scale;
			putPart((float) pos.x + rx * legOffX + fx * walkSwing, legCy, (float) pos.z + rz * legOffX + fz * walkSwing,
				legHalfX, legHalfY, legHalfZ, bc, bs);
			putPart((float) pos.x - rx * legOffX - fx * walkSwing, legCy, (float) pos.z - rz * legOffX - fz * walkSwing,
				legHalfX, legHalfY, legHalfZ, bc, bs);

			// Left & Right Arms
			float armOffX = 0.375f * scale;
			putPart((float) pos.x + rx * armOffX + fx * (crouchLean * 0.65f - walkSwing), torsoCy,
				(float) pos.z + rz * armOffX + fz * (crouchLean * 0.65f - walkSwing),
				armHalfX, armHalfY, armHalfZ, bc, bs);
			putPart((float) pos.x - rx * armOffX + fx * (crouchLean * 0.65f + walkSwing), torsoCy,
				(float) pos.z - rz * armOffX + fz * (crouchLean * 0.65f + walkSwing),
				armHalfX, armHalfY, armHalfZ, bc, bs);

			// Held items (tools/weapons/shields/blocks)
			if (entity instanceof LivingEntity le) {
				float handY = torsoCy - 0.18f * scale;
				float bx = (float) pos.x + fx * (crouchLean * 0.65f);
				float bz = (float) pos.z + fz * (crouchLean * 0.65f);
				appendHeldItem(le.getMainHandItem(), true,
					bx - fx * walkSwing, handY, bz - fz * walkSwing, rx, rz, fx, fz, bc, bs);
				appendHeldItem(le.getOffhandItem(), false,
					bx + fx * walkSwing, handY, bz + fz * walkSwing, rx, rz, fx, fz, bc, bs);
			}
		} else {
			// Quadruped / generic mob: posed torso + head box
			float hx = Math.max(0.14f, w * 0.44f);
			float hy = Math.max(0.14f, h * 0.48f);
			float hz = Math.max(0.14f, w * 0.48f);
			putPart((float) pos.x, (float) pos.y + hy, (float) pos.z, hx, hy, hz, bc, bs);
			if (w >= 0.45f && h >= 0.45f) {
				float headR = Math.max(0.14f, w * 0.28f);
				putPart((float) pos.x + fx * (hz * 0.85f), (float) pos.y + h * 0.72f, (float) pos.z + fz * (hz * 0.85f),
					headR, headR, headR, hc, hs);
			}
		}
	}

	private void appendHeldItem(ItemStack stack, boolean mainHand,
		float bx, float by, float bz,
		float rx, float rz, float fx, float fz, float bc, float bs) {
		if (stack == null || stack.isEmpty() || partCount >= MAX_MODEL_PARTS) {
			return;
		}
		float side = mainHand ? -0.375f : 0.375f;
		float hx = bx + rx * side + fx * 0.28f;
		float hz = bz + rz * side + fz * 0.28f;
		if (stack.getItem() instanceof ShieldItem) {
			putPart(hx, by + 0.04f, hz, 0.26f, 0.48f, 0.06f, bc, bs);
		} else if (stack.getItem() instanceof BlockItem) {
			putPart(hx, by + 0.06f, hz, 0.16f, 0.16f, 0.16f, bc, bs);
		} else {
			putPart(hx + fx * 0.14f, by + 0.12f, hz + fz * 0.14f, 0.05f, 0.24f, 0.05f, bc, bs);
		}
	}

	private void putPart(float cx, float cy, float cz, float hx, float hy, float hz, float c, float s) {
		if (partCount >= MAX_MODEL_PARTS) {
			return;
		}
		int i3 = partCount * 3;
		int i2 = partCount * 2;
		centers[i3] = cx;
		centers[i3 + 1] = cy;
		centers[i3 + 2] = cz;
		halfs[i3] = hx;
		halfs[i3 + 1] = hy;
		halfs[i3 + 2] = hz;
		rots[i2] = c;
		rots[i2 + 1] = s;
		partCount++;
	}

	public int getPartCount() { return partCount; }
	public float[] getCenters() { return centers; }
	public float[] getHalfs() { return halfs; }
	public float[] getRots() { return rots; }
}
