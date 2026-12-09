# Iris Lossless Loader (`26.3`)

**Iris Lossless Loader** (`1.12.3-lossless`) is a performance-focused fork of [Iris Shaders](https://github.com/IrisShaders/Iris) for **Minecraft 26.3** (Fabric & NeoForge) that replaces Iris's expensive sun-POV shadow geometry pass with a single GPU **64-tree voxel raytracing** shadow synthesizer—while preserving each shaderpack's original art style, tinting, sky, clouds, volumetric light shafts, and post-processing.

---

## How It Works

Normally, Iris renders the entire world twice per frame: once from the player's camera and a second time from the sun's perspective (`ShadowRenderer`) to populate `shadowtex0`, `shadowtex1`, `shadowcolor0`, and `shadowcolor1`.

When **Lossless** mode is enabled, Iris skips all Sodium terrain, entity, and block-entity shadow draw calls and runs `LosslessShadowSynthesizer` instead:

1. **Stutter-Budgeted 64-Tree Voxelization (`LosslessVoxelTreeBuilder`)** packs nearby chunks (`13 × 13` chunks × `256` blocks tall) into a compact hierarchical GPU bitmask with strict per-tick CPU time budgets (`0.55 ms` normal / `2.2 ms` warmup) and coalesced `glTexSubImage2D` uploads.
2. **4×4×4 Micro-Voxelization (`LosslessSubVoxelGridBuilder`)** subdivides a `32 × 20 × 32` window around the player from every non-full block's `VoxelShape` (`stairs`, `slabs`, `fences`, `walls`, `doors`, `trapdoors`, `chests`, `lanterns`, `iron bars`, modded blocks) so sub-block silhouettes cast accurate shadows.
3. **Exact Resource-Pack Alpha Cutout (`LosslessAlphaMaskAtlas`)** captures `16 × 16` 1-bit transparency masks directly from loaded resource-pack sprites during mipmap generation—letting sunlight pass through transparent pixels in leaves, glass, stained glass, grates, trapdoors, grass, ferns, and flowers.
4. **Posed 3D Entity Shadows (`LosslessEntityShadowCollector`)** collects up to `48` oriented 3D boxes (6-part posed humanoids with head yaw & walk swing, held shields/tools/blocks, and mob bodies) and intersects sun rays against them with zero entity draw calls.
5. **Pack-Aware Shadow Synthesis (`LosslessShadowProfile`)** auto-detects each shaderpack's shadow distortion bias, Z-scale, and `shadowcolor` scaling (tested against **Complementary Reimagined**, **BSL**, **Photon**, and linear packs), and writes directly into Iris's native `shadowtex0`, `shadowtex1`, `shadowcolor0`, and `shadowcolor1` targets—so every pack's own shadow filtering, TAA, volumetric shafts, and grading work out of the box.

---

## Key Features

- **Zero-Geometry Shadow Replacement:** Eliminates the CPU/GPU cost of re-rendering chunks and entities from the sun's POV.
- **Shaderpack-Requested Colored & Dynamic Lights:** `LosslessColoredGlassGridBuilder` and translucent stained-glass passes only run when the active shaderpack requests `shadowcolor0`/translucent shadows, and dynamic light block-entity tracking follows the pack's `shadowDirectives`.
- **Fuzzy Grass Fix:** Ground vegetation shadows use exact `16 × 16` sprite cutout masks with a surface depth bias so blades don't self-shadow or turn blocky on `2x`/`3x`/`4x` downscales.
- **In-Game Controls & F3 Telemetry:** Toggle resolution (`Lossless: 1x / 2x / 3x / 4x / OFF`) and transparent cutout/vegetation shadows (`Cutout: ON / OFF`) directly from the top-right of the Iris Shader Packs screen, and view live status in F3.

---

## Configuration (`config/iris.properties`)

| Key | Default | Description |
| :--- | :--- | :--- |
| `enableLosslessShadows` | `true` | Master toggle to intercept Iris shadow passes with 64-tree voxel shadows. |
| `losslessShadowDownscale` | `2` | Shadow synthesis divisor (`1` = full pack res, `2` = 1/4, `3` = 1/9, `4` = 1/16). |
| `enableLosslessSubVoxels` | `true` | Enables 4×4×4 micro-voxel sub-block shadows around the player. |
| `enableLosslessEntityShadows` | `true` | Enables posed 3D humanoid, held-item, and mob shadow ray intersection. |
| `enableLosslessAlphaCutout` | `true` | Enables exact resource-pack 16×16 transparent pixel shadows. |
| `enableLosslessVegShadows` | `true` | Allows grass, ferns, flowers, crops, and vines to cast cutout shadows. |

---

## Building from Source

Requires **Java 25 (JDK 25)**.

```bash
chmod +x gradlew
./gradlew build --no-daemon
```

Built JARs are output to:
- `fabric/build/libs/`
- `neoforge/build/libs/`

GitHub Actions workflows are pre-configured in `.github/workflows/build.yml` and automatically upload built Fabric and NeoForge JARs as the `iris-lossless-jars` artifact on push, pull request, or manual `workflow_dispatch`.

---

## License & Credits

- Built on top of **[Iris Shaders](https://github.com/IrisShaders/Iris)** (LGPL-3.0, see `LICENSE`).
- Voxel 64-tree, 4×4×4 micro-voxel, alpha-cutout atlas, and posed 3D entity shadow core adapted from **Lossless Shaders (`voxelray`)**.
