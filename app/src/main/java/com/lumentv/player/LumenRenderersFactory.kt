package com.lumentv.player

import android.content.Context
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/**
 * The default renderers plus FFmpeg's audio decoders, as TiviMate does: the device's own decoder first (it keeps
 * the passthrough of Dolby sound to an amplifier, and costs nothing), FFmpeg when it refuses a sound. A decoder that
 * says yes and then fails (the AAC of some 4K copies on the TV, "Decoder failed: c2.android.aac.decoder") cannot be
 * skipped by ExoPlayer itself: [softwareAudio], set by PlayerController after such a failure, makes the device's
 * decoder decline every sound, so the same stream is prepared again with FFmpeg. FFmpeg's code is loaded only then.
 */
@OptIn(UnstableApi::class)
class LumenRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    /** True: the sound of the current stream goes to FFmpeg. */
    @Volatile var softwareAudio = false

    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
        setEnableDecoderFallback(true)
    }

    override fun buildAudioRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        audioSink: AudioSink, eventHandler: Handler, eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
    ) {
        out.add(object : MediaCodecAudioRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink) {
            override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int =
                if (softwareAudio) RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE) else super.supportsFormat(mediaCodecSelector, format)
        })
        // The default list after its own MediaCodec renderer: FFmpeg's (extension mode ON), then the others.
        val defaults = ArrayList<Renderer>()
        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, defaults)
        out.addAll(defaults.filter { it !is MediaCodecAudioRenderer })
    }
}
