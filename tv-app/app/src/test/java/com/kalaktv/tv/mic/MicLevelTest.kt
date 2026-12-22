package com.kalaktv.tv.mic

import org.junit.Assert.*
import org.junit.Test

class MicLevelTest {
    private val mixer = MicMixer()
    private fun feed(id: String, amplitude: Int) {
        assertTrue(mixer.newSession(id, 0, keepWhenIdle = true, manualMs = 120))
        val pcm = ShortArray(480) { amplitude.toShort() }
        repeat(16) { assertTrue(mixer.onPacket(id, it.toLong(), 48000, pcm, pcm.size, it * 10_000_000L)) }
    }

    private fun read() = ShortArray(480).also { mixer.mix(it, it.size, 170_000_000L) }

    @Test fun levelAndMuteArePerInputBeforeSumming() {
        feed("android", 2000)
        feed("web", -1000)
        assertEquals(1000, read().last().toInt())
        assertTrue(mixer.setLevel("android", 50))
        val fade = read()
        assertTrue(fade.first().toInt() in 1..999)
        assertEquals(0, fade.last().toInt())
        assertTrue(mixer.setLevel("web", 0))
        assertEquals(1000, read().last().toInt())
        assertTrue(mixer.setLevel("android", 150))
        assertEquals(3000, read().last().toInt())
        assertTrue(mixer.setLevel("web", 100))
        assertEquals(2000, read().last().toInt())
        assertFalse(mixer.setLevel("android", -1))
        assertFalse(mixer.setLevel("android", 151))
        assertFalse(mixer.setLevel("absent", 0))
        assertEquals(2000, read().last().toInt())
    }

    @Test fun reconnectUsesSavedGainBeforeFirstFrameAndLimitsTheSum() {
        mixer.levelLookup = { if (it == "quiet") 0 else 150 }
        feed("quiet", 20000)
        assertTrue(read().all { it == 0.toShort() })
        mixer.remove("quiet")
        feed("quiet", 20000)
        assertTrue(read().all { it == 0.toShort() })
        feed("boost", 28000)
        assertEquals(32767, read().last().toInt())
        assertTrue(mixer.limiterActiveChunks > 0)
    }
}
