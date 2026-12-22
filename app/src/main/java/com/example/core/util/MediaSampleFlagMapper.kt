package com.example.core.util

import android.media.MediaCodec
import android.media.MediaExtractor

/**
 * Safely translates [MediaExtractor] sample flags into [MediaCodec] buffer flags.
 *
 * Passing raw `extractor.sampleFlags` directly into `MediaCodec.BufferInfo.flags` or
 * `queueInputBuffer` causes flag bit collisions (e.g., `SAMPLE_FLAG_ENCRYPTED` == 2 maps to
 * `BUFFER_FLAG_CODEC_CONFIG` == 2, and `SAMPLE_FLAG_PARTIAL_FRAME` == 4 maps to
 * `BUFFER_FLAG_END_OF_STREAM` == 4).
 */
internal object MediaSampleFlagMapper {

    fun toBufferFlags(sampleFlags: Int): Int = mapFlags(
        sampleFlags = sampleFlags,
        sampleSyncFlag = MediaExtractor.SAMPLE_FLAG_SYNC,
        samplePartialFlag = MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME,
        bufferKeyFrameFlag = MediaCodec.BUFFER_FLAG_KEY_FRAME,
        bufferPartialFlag = MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
    )

    internal fun mapFlags(
        sampleFlags: Int,
        sampleSyncFlag: Int,
        samplePartialFlag: Int,
        bufferKeyFrameFlag: Int,
        bufferPartialFlag: Int
    ): Int {
        var result = 0
        if ((sampleFlags and sampleSyncFlag) != 0) {
            result = result or bufferKeyFrameFlag
        }
        if ((sampleFlags and samplePartialFlag) != 0) {
            result = result or bufferPartialFlag
        }
        return result
    }
}
