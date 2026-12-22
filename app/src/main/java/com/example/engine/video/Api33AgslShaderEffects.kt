package com.example.engine.video

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.MaskSettings
import com.example.domain.model.VideoMaskPreset

/**
 * Isolated API 33+ AGSL shader helpers so ART on Android 8–12 never resolves
 * [RuntimeShader] or [RenderEffect] when loading [VideoEffectProcessor].
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object Api33AgslShaderEffects {

    fun buildChromaKeyRenderEffect(chromaKey: ChromaKeySettings): RenderEffect? {
        val tol = chromaKey.tolerance.coerceIn(0f, 1f)
        if (!chromaKey.enabled || tol <= 0.005f) return null
        return runCatching {
            val argb = chromaKey.keyColorArgb.toInt()
            val kr = ((argb shr 16) and 0xFF) / 255f
            val kg = ((argb shr 8) and 0xFF) / 255f
            val kb = (argb and 0xFF) / 255f
            val shader = RuntimeShader(VideoEffectProcessor.CHROMA_KEY_AGSL).apply {
                setFloatUniform("uKeyColor", kr, kg, kb)
                setFloatUniform("uIntensity", tol)
                setFloatUniform("uShadow", chromaKey.softness.coerceIn(0f, 1f))
            }
            RenderEffect.createRuntimeShaderEffect(shader, "inputShader")
        }.getOrNull()
    }

    fun buildMaskRenderEffect(
        mask: MaskSettings,
        timeSec: Float,
        widthPx: Float,
        heightPx: Float
    ): RenderEffect? {
        if (mask.preset == VideoMaskPreset.NONE) return null
        return runCatching {
            val spec = VideoMaskMath.resolveSpec(mask.preset)
            val effectiveInv = mask.inverted xor (mask.preset == VideoMaskPreset.INVERTED)
            val shader = RuntimeShader(VideoEffectProcessor.VIDEO_MASK_AGSL).apply {
                setFloatUniform("uCenter", mask.centerX.coerceIn(0f, 1f), mask.centerY.coerceIn(0f, 1f))
                setFloatUniform("uScale", mask.scaleX.coerceIn(0.1f, 2f), mask.scaleY.coerceIn(0.1f, 2f))
                setFloatUniform("uRotationRad", Math.toRadians(mask.rotationDeg.toDouble()).toFloat())
                setFloatUniform(
                    "uFeather",
                    (mask.feather.coerceIn(0f, 0.8f) + spec.baseFeather * 0.35f).coerceAtLeast(0.004f)
                )
                setFloatUniform("uCornerRadius", mask.cornerRadius.coerceIn(0f, 0.48f))
                setFloatUniform("uInverted", if (effectiveInv) 1f else 0f)
                setFloatUniform("uIntensity", mask.intensity.coerceIn(0f, 1f))
                setFloatUniform("uFamily", spec.family.toFloat())
                setFloatUniform("uVariant", spec.variant.toFloat())
                setFloatUniform("uAnimate", if (mask.animateMotion) 1f else 0f)
                setFloatUniform("uTime", timeSec.coerceAtLeast(0f))
                setFloatUniform("uResolution", widthPx.coerceAtLeast(1f), heightPx.coerceAtLeast(1f))
            }
            RenderEffect.createRuntimeShaderEffect(shader, "inputShader")
        }.getOrNull()
    }
}
