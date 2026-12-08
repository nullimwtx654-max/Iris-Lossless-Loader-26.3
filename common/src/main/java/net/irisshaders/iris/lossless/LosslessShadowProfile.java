package net.irisshaders.iris.lossless;

import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.shaderpack.properties.PackShadowDirectives;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Auto-detects a shaderpack's shadow-map distortion and color-scaling conventions
 * directly from its preprocessed shadow vertex/fragment source (cross-referenced
 * with Complementary Reimagined, BSL, Photon, and standard linear packs).
 */
public record LosslessShadowProfile(
	String packStyle,
	float shadowMapBias,
	float shadowZScale,
	float color0Scale,
	float color1Scale,
	boolean requestsColoredShadows,
	boolean requestsDynamicLights
) {
	private static final Pattern BIAS_CONST_PATTERN =
		Pattern.compile("shadowMapBias\\s*=\\s*([0-9]+\\.[0-9]+)");
	private static final Pattern Z_SCALE_PATTERN =
		Pattern.compile("(?:shadowPos|gl_Position|position)\\.z\\s*\\*=\\s*([0-9]+\\.[0-9]+)");

	public static LosslessShadowProfile detect(ProgramSource shadowSource, PackShadowDirectives directives, float halfPlaneLength) {
		String vsh = (shadowSource != null && shadowSource.getVertexSource().isPresent())
			? shadowSource.getVertexSource().get() : "";
		String fsh = (shadowSource != null && shadowSource.getFragmentSource().isPresent())
			? shadowSource.getFragmentSource().get() : "";

		float safeHalfPlane = Math.max(halfPlaneLength, 32.0f);

		// Complementary Reimagined / Unbound signature:
		//   const float shadowMapBias = 1.0 - 25.6 / shadowDistance;
		//   shadowPos.z *= 0.2;
		//   color1.rgb *= 0.1; (shadowcolor0) & color2.rgb *= 0.25; (shadowcolor1)
		boolean isComplementary = vsh.contains("25.6 / shadowDistance")
			|| fsh.contains("DoNaturalShadowCalculation")
			|| fsh.contains("423HDSS");
		boolean reqColored = directives == null || directives.shouldRenderTranslucent();
		boolean reqDynLights = directives != null && directives.shouldRenderLightBlockEntities();

		if (isComplementary) {
			float bias = Math.max(0.0f, Math.min(0.95f, 1.0f - 25.6f / safeHalfPlane));
			return new LosslessShadowProfile("Complementary", bias, 0.2f, 0.1f, 0.25f, reqColored, reqDynLights);
		}

		// Generic distortion detection (BSL, Photon, Sildur's, MakeUp, Chocapic, etc.)
		float bias = 0.0f;
		Matcher bm = BIAS_CONST_PATTERN.matcher(vsh);
		if (bm.find()) {
			try {
				bias = Math.max(0.0f, Math.min(0.95f, Float.parseFloat(bm.group(1))));
			} catch (NumberFormatException ignored) {
				bias = 0.85f;
			}
		} else if (vsh.contains("distortFactor") || vsh.contains("DistortShadow")) {
			bias = 0.85f;
		}

		float zScale = 1.0f;
		Matcher zm = Z_SCALE_PATTERN.matcher(vsh);
		if (zm.find()) {
			try {
				float parsed = Float.parseFloat(zm.group(1));
				if (parsed > 0.05f && parsed <= 1.0f) {
					zScale = parsed;
				}
			} catch (NumberFormatException ignored) {
				zScale = 0.2f;
			}
		} else if (bias > 0.01f) {
			zScale = 0.2f;
		}

		String style = (bias > 0.01f) ? "Distorted" : "Linear";
		return new LosslessShadowProfile(style, bias, zScale, 1.0f, 1.0f, reqColored, reqDynLights);
	}
}
