package org.siloserver.silo.common.player.audio

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.junit.Test
import org.siloserver.silo.common.player.audio.iec61937.Iec61937Carrier
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The sink counts written frames in the stream's samples and converts them
 * with the rate the output reports; a wrong rate stalls or races the audio
 * clock. The carrier is what the AudioTrack is opened at.
 */
@UnstableApi
class AppPackedStreamsTest {
    private fun format(mime: String, sampleRate: Int) =
        Format.Builder().setSampleMimeType(mime).setSampleRate(sampleRate).build()

    @Test
    fun onlyTrueHdAndDtsWithACoreArePacked() {
        assertEquals(AppPackedStreams.Kind.TRUEHD, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_TRUEHD, 48_000)))
        assertEquals(AppPackedStreams.Kind.DTS, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS, 44_100)))
        assertEquals(AppPackedStreams.Kind.DTS, AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_HD, 96_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_EXPRESS, 48_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_DTS_UHD_P2, 48_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_E_AC3, 48_000)))
        assertNull(AppPackedStreams.kindOf(format(MimeTypes.AUDIO_TRUEHD, 22_050)))
    }

    @Test
    fun dtsIsTimedAtItsCoreRateAndTrueHdAtItsOwn() {
        assertEquals(48_000, AppPackedStreams.timingSampleRate(AppPackedStreams.Kind.DTS, 96_000))
        assertEquals(44_100, AppPackedStreams.timingSampleRate(AppPackedStreams.Kind.DTS, 88_200))
        assertEquals(44_100, AppPackedStreams.timingSampleRate(AppPackedStreams.Kind.DTS, 44_100))
        assertEquals(96_000, AppPackedStreams.timingSampleRate(AppPackedStreams.Kind.TRUEHD, 96_000))
    }

    @Test
    fun carriersFollowTheSampleRateFamily() {
        val trueHd = AppPackedStreams.Kind.TRUEHD
        assertEquals(Iec61937Carrier(192_000, 8), AppPackedStreams.initialCarrier(trueHd, MimeTypes.AUDIO_TRUEHD, 96_000))
        assertEquals(Iec61937Carrier(176_400, 8), AppPackedStreams.initialCarrier(trueHd, MimeTypes.AUDIO_TRUEHD, 44_100))
        // 44.1 kHz DTS core stays at 44.1 kHz rather than a 48 kHz carrier.
        assertEquals(
            Iec61937Carrier(44_100, 2),
            AppPackedStreams.initialCarrier(AppPackedStreams.Kind.DTS, MimeTypes.AUDIO_DTS, 44_100),
        )
        assertEquals(
            Iec61937Carrier(176_400, 8),
            AppPackedStreams.initialCarrier(AppPackedStreams.Kind.DTS, MimeTypes.AUDIO_DTS_HD, 44_100),
        )
    }
}
