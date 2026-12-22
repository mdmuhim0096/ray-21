package com.example.feature.editor

import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import com.example.domain.model.AdjustmentSettings
import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.FilterSettings
import com.example.domain.model.MaskSettings
import com.example.engine.video.Api33AgslShaderEffects
import com.example.engine.video.VideoEffectProcessor

/**
 * Compatibility facade for [android.graphics.RenderEffect] (API 31+) and AGSL shaders (API 33+).
 *
 * Neither [EditorPreviewStage] nor this object's public signatures reference `RenderEffect` or
 * `RuntimeShader`, preventing `NoClassDefFoundError` during ART class verification on Android 11
 * (SDK 30) and earlier.
 */
internal object RenderEffectCompat {

    fun blurModifier(radiusPx: Float): Modifier {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || radiusPx <= 0.5f) return Modifier
        return Api31RenderEffectHelper.blurModifier(radiusPx)
    }

    fun imageEffectsModifier(
        chromaKey: ChromaKeySettings,
        mask: MaskSettings,
        blurRadiusPx: Float,
        timeSec: Float,
        widthPx: Float,
        heightPx: Float
    ): Modifier {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return Modifier
        return Api31RenderEffectHelper.imageEffectsModifier(
            chromaKey = chromaKey,
            mask = mask,
            blurRadiusPx = blurRadiusPx,
            timeSec = timeSec,
            widthPx = widthPx,
            heightPx = heightPx
        )
    }

    fun buildVideoPreviewEffect(
        filter: FilterSettings,
        adjustments: AdjustmentSettings,
        chromaKey: ChromaKeySettings,
        mask: MaskSettings,
        blurRadiusPx: Float,
        timeSec: Float,
        widthPx: Float,
        heightPx: Float
    ): Any? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return Api31RenderEffectHelper.buildVideoPreviewEffect(
            filter = filter,
            adjustments = adjustments,
            chromaKey = chromaKey,
            mask = mask,
            blurRadiusPx = blurRadiusPx,
            timeSec = timeSec,
            widthPx = widthPx,
            heightPx = heightPx
        )
    }

    fun applyToView(view: View, effect: Any?): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return Api31RenderEffectHelper.applyToView(view, effect)
    }

    fun clearFromView(view: View?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || view == null) return
        Api31RenderEffectHelper.clearFromView(view)
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private object Api31RenderEffectHelper {

    fun blurModifier(radiusPx: Float): Modifier {
        val r = radiusPx.coerceIn(0.6f, 25f)
        val composeFx = runCatching {
            RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP).asComposeRenderEffect()
        }.getOrNull() ?: return Modifier
        return Modifier.graphicsLayer { renderEffect = composeFx }
    }

    fun imageEffectsModifier(
        chromaKey: ChromaKeySettings,
        mask: MaskSettings,
        blurRadiusPx: Float,
        timeSec: Float,
        widthPx: Float,
        heightPx: Float
    ): Modifier {
        val chromaFx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33AgslShaderEffects.buildChromaKeyRenderEffect(chromaKey)
        } else null
        val maskFx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33AgslShaderEffects.buildMaskRenderEffect(
                mask = mask,
                timeSec = timeSec,
                widthPx = widthPx,
                heightPx = heightPx
            )
        } else null
        val blurFx = if (blurRadiusPx > 0.5f) {
            val r = blurRadiusPx.coerceIn(0.6f, 25f)
            runCatching {
                RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
            }.getOrNull()
        } else null
        val chained = listOfNotNull(chromaFx, maskFx, blurFx).reduceOrNull { acc, fx ->
            runCatching { RenderEffect.createChainEffect(fx, acc) }.getOrNull() ?: acc
        }
        val composeFx = chained?.let { runCatching { it.asComposeRenderEffect() }.getOrNull() }
            ?: return Modifier
        return Modifier.graphicsLayer { renderEffect = composeFx }
    }

    fun buildVideoPreviewEffect(
        filter: FilterSettings,
        adjustments: AdjustmentSettings,
        chromaKey: ChromaKeySettings,
        mask: MaskSettings,
        blurRadiusPx: Float,
        timeSec: Float,
        widthPx: Float,
        heightPx: Float
    ): RenderEffect? = runCatching {
        val matrixValues = VideoEffectProcessor.buildAndroidColorMatrixValues(
            filter = filter,
            adj = adjustments,
            chromaKey = chromaKey,
            includeChromaFallbackMatrix = false
        )
        val colorFx = if (!VideoEffectProcessor.isIdentityColorMatrix(matrixValues)) {
            RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrixValues))
        } else null
        val blurFx = if (blurRadiusPx > 0.5f) {
            val r = blurRadiusPx.coerceIn(0.6f, 25f)
            RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
        } else null
        val chromaFx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33AgslShaderEffects.buildChromaKeyRenderEffect(chromaKey)
        } else null
        val maskFx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33AgslShaderEffects.buildMaskRenderEffect(
                mask = mask,
                timeSec = timeSec,
                widthPx = widthPx,
                heightPx = heightPx
            )
        } else null
        listOfNotNull(colorFx, blurFx, chromaFx, maskFx).reduceOrNull { acc, fx ->
            runCatching { RenderEffect.createChainEffect(fx, acc) }.getOrNull() ?: acc
        }
    }.getOrNull()

    fun applyToView(view: View, effect: Any?): Boolean = runCatching {
        view.setRenderEffect(effect as? RenderEffect)
    }.isSuccess

    fun clearFromView(view: View) {
        runCatching { view.setRenderEffect(null) }
    }
}
