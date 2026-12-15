package app.tether.helper

import app.tether.helper.HelperMain.F
import app.tether.helper.HelperMain.Frames
import app.tether.helper.HelperMain.MicConfig
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The app ↔ helper socket after the login (protocol §6): frame format and limits, the PCM byte order of UP, JSON
 * payloads an older or broken app may send, and the phone-mic part of START / LOCAL.
 */
class HelperFramesTest {
    private fun bytes(f: DataOutputStream.() -> Unit) = ByteArrayOutputStream().also { DataOutputStream(it).f() }.toByteArray()
    private fun input(b: ByteArray) = DataInputStream(ByteArrayInputStream(b))

    @Test fun framesRoundTripInOrder() {
        val wire = bytes {
            Frames.write(this, F.INFO, """{"a":1}""".toByteArray())
            Frames.write(this, F.STOP, ByteArray(0))
            Frames.write(this, F.UP, ByteArray(640) { it.toByte() })
        }
        assertEquals("type byte, 4-byte big-endian length, payload", listOf<Byte>(F.INFO.toByte(), 0, 0, 0, 7), wire.take(5))
        val i = input(wire)
        Frames.read(i)!!.let { assertEquals(F.INFO, it.first); assertEquals("""{"a":1}""", String(it.second)) }
        Frames.read(i)!!.let { assertEquals(F.STOP, it.first); assertEquals(0, it.second.size) }
        Frames.read(i)!!.let { assertEquals(F.UP, it.first); assertArrayEquals(ByteArray(640) { k -> k.toByte() }, it.second) }
        assertNull("the stream ended: the session ends", Frames.read(i))
    }

    @Test fun aLengthOutOfRangeEndsTheSession() {
        assertNull(Frames.read(input(bytes { writeByte(F.UP); writeInt(-1) })))
        assertNull(Frames.read(input(bytes { writeByte(F.UP); writeInt(Frames.MAX + 1) })))
        // The largest allowed length is read in full.
        val big = bytes { writeByte(F.INFO); writeInt(Frames.MAX); write(ByteArray(Frames.MAX)) }
        assertEquals(Frames.MAX, Frames.read(input(big))!!.second.size)
        assertTrue("a type byte above 127 is read unsigned", Frames.read(input(bytes { writeByte(200); writeInt(0) }))!!.first == 200)
    }

    @Test fun upIsLittleEndianPcm() {
        val pcm = shortArrayOf(0, 1, -1, 32767, -32768, 0x1234)
        // What the app's HelperBridge writes: low byte first.
        val payload = ByteArray(pcm.size * 2).also { b -> pcm.forEachIndexed { i, s -> b[2 * i] = s.toInt().toByte(); b[2 * i + 1] = (s.toInt() shr 8).toByte() } }
        assertEquals(0x34.toByte(), payload[10]); assertEquals(0x12.toByte(), payload[11])
        assertArrayEquals(pcm, Frames.pcm(payload))
        assertArrayEquals("an odd last byte is ignored", shortArrayOf(1), Frames.pcm(byteArrayOf(1, 0, 9)))
        assertEquals(0, Frames.pcm(ByteArray(0)).size)
    }

    @Test fun aJsonPayloadThatIsNotJsonReadsAsEmpty() {
        assertEquals(1, Frames.json("""{"active":false}""".toByteArray()).length())
        assertEquals(0, Frames.json(ByteArray(0)).length())
        assertEquals(0, Frames.json("not json".toByteArray()).length())
        assertEquals(0, Frames.json("[1,2]".toByteArray()).length())
        // CALL: a missing or broken flag counts as active (an app that never says keeps the uplink flowing).
        assertTrue(Frames.json("garbage".toByteArray()).optBoolean("active", true))
        assertFalse(Frames.json("""{"active":false}""".toByteArray()).optBoolean("active", true))
    }

    @Test fun frameTypesNeverChange() {
        // The app (HelperBridge) has its own copy of these numbers; an installed app talks to a helper from its own APK,
        // but a renumbered type would silently break the pair if only one side changed.
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 15, 16, 17, 18, 19),
            listOf(F.HELLO, F.START, F.STOP, F.DOWN, F.UP, F.INFO, F.PROBE, F.QUIT, F.SELFTEST, F.AUTH, F.NET, F.CHALLENGE, F.PROOF, F.LOCAL, F.CALL, F.DIAG, F.MODULE, F.PING))
        assertEquals(3, HelperMain.VERSION)
    }

    // ------------------------------------------------------------------ START / LOCAL: the phone's microphone

    @Test fun micSettingFromANewApp() {
        val c = MicConfig.of(JSONObject("""{"mic":"open","redirect":{"call_redirect":"ok","call_screening":"refused"},"muteMemory":"ok"}"""))
        assertEquals(MicPath.Setting.OPEN, c.mic)
        assertEquals(mapOf(MicPath.Redirect.CALL_REDIRECT to MicPath.Verdict.OK, MicPath.Redirect.CALL_SCREENING to MicPath.Verdict.REFUSED), c.redirect)
        assertEquals(LocalMutes.Memory.OK, c.muteMemory)
        assertFalse(c.legacyNoMute)
    }

    @Test fun micSettingFromAnAppBeforeTheSetting() {
        // Only `micMute`: true is "mute", false the default (not "open").
        assertEquals(MicPath.Setting.MUTE, MicConfig.of(JSONObject("""{"micMute":true}""")).mic)
        val off = MicConfig.of(JSONObject("""{"micMute":false}"""))
        assertEquals(MicPath.Setting.AUTO, off.mic)
        assertTrue("an app before muteMemory said not to mute", off.legacyNoMute)
        assertFalse("with muteMemory the app decides through it", MicConfig.of(JSONObject("""{"micMute":false,"muteMemory":"unverified"}""")).legacyNoMute)
        assertFalse("nothing said is not \"don't mute\"", MicConfig.of(JSONObject()).legacyNoMute)
        assertEquals(MicPath.Setting.AUTO, MicConfig.of(JSONObject()).mic)
    }

    @Test fun redirectMemoryOnlyWhenSent() {
        assertNull("LOCAL without it keeps what START said", MicConfig.of(JSONObject("""{"mic":"auto"}""")).redirect)
        assertEquals(emptyMap<MicPath.Redirect, MicPath.Verdict>(), MicConfig.of(JSONObject("""{"redirect":{}}""")).redirect)
        assertEquals("not an object: nothing remembered", emptyMap<MicPath.Redirect, MicPath.Verdict>(), MicConfig.of(JSONObject("""{"redirect":"x"}""")).redirect)
        assertEquals("unknown modes and verdicts are skipped", mapOf(MicPath.Redirect.COMMUNICATION_REDIRECT to MicPath.Verdict.BREAKS_UPLINK),
            MicConfig.of(JSONObject("""{"redirect":{"communication_redirect":"breaks-uplink","new_mode":"ok","call_redirect":"maybe"}}""")).redirect)
        assertNull("an unknown mute memory", MicConfig.of(JSONObject("""{"muteMemory":"something-new"}""")).muteMemory)
    }

    @Test fun wireNamesTheAppStoresNeverChange() {
        // The app keeps these per phone model in its settings and shows them (status helper.uplink / helper.mic, the
        // link log): a renamed value would forget what a phone learned, or show the wrong note after an update.
        assertEquals(listOf("auto", "mute", "open"), MicPath.Setting.entries.map { it.wire })
        assertEquals(listOf("call_redirect", "call_screening", "communication_redirect"), MicPath.Redirect.entries.map { it.wire })
        assertEquals(listOf("ok", "unverified", "breaks-downlink", "breaks-uplink", "refused", "no-effect"), MicPath.Verdict.entries.map { it.wire })
        assertEquals(listOf("muted-locally-fixed", "ok", "unverified"), LocalMutes.Memory.entries.map { it.wire })
        assertEquals(listOf("checking", "ok", "muted-locally-fixed", "unverified"), UplinkCheck.State.entries.map { it.wire })
        assertEquals(listOf("mute", "redirect"), UplinkCheck.Mitigation.entries.map { it.wire })
        assertEquals(listOf("down-nothing", "down-zeros", "up-stuck"), PathWatch.Event.entries.map { it.wire })
        assertEquals(listOf("waiting", "on", "reverted", "stopped"), RedirectGuard.State.entries.map { it.wire })
        assertEquals(listOf("redirect", "vendor-mute", "android-mute", "open"), MicPath.Layer.entries.map { it.wire })
        for (v in MicPath.Verdict.entries) assertEquals(v, MicPath.Verdict.of(v.wire))
        for (r in MicPath.Redirect.entries) assertEquals(r, MicPath.Redirect.of(r.wire))
        assertNull(MicPath.Verdict.of(null)); assertNull(MicPath.Redirect.of("CALL_REDIRECT"))
        assertEquals("only a usable verdict is used", listOf(MicPath.Verdict.OK), MicPath.Verdict.entries.filter { it.usable })
    }
}
