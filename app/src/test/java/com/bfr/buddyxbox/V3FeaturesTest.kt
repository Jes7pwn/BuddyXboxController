package com.bfr.buddyxbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

class V3FeaturesTest {

    // ── Wake phrase ─────────────────────────────────────────────────────────

    private val phrases = listOf("hey knowi", "hello knowi", "hello").map { WakeWordListener.normalize(it) }

    @Test fun wakeMatchesAndReturnsRemainder() {
        assertEquals("what time is it", WakeWordListener.matchWake("Hey Knowi, what time is it?", phrases))
        assertEquals("", WakeWordListener.matchWake("hey knowi", phrases))
    }

    @Test fun wakePrefersLongestPhrase() {
        assertEquals("how are you", WakeWordListener.matchWake("Hello Knowi how are you", phrases))
    }

    @Test fun wakeNeedsWholeWords() {
        assertNull(WakeWordListener.matchWake("othello is a play", phrases))
        assertNull(WakeWordListener.matchWake("hey there", phrases))
    }

    // ── Wander ──────────────────────────────────────────────────────────────

    private val params = Wanderer.Params(speed = 0.12f, turnRate = 40f, avoidMm = 500, backStopMm = 200,
        maxMs = 60_000, engageMs = 5_000, reengageMs = 30_000)

    private fun wanderer() = Wanderer(Random(1)).also { it.start(0) }

    @Test fun wanderDrivesForwardWhenClear() {
        val w = wanderer()
        var step = w.step(10, params, null, null, false, false)
        if (w.state == Wanderer.State.PAUSE) step = w.step(2100, params, null, null, false, false)
        assertTrue(step.linear >= 0f)
        assertTrue(step.linear <= params.speed)
    }

    @Test fun wanderTurnsAwayFromObstacle() {
        val w = wanderer()
        val step = w.step(10, params, 400, null, false, false)
        assertEquals(Wanderer.State.TURN, w.state)
        assertEquals(0f, step.linear, 0f)
        assertTrue(step.angular != 0f)
    }

    @Test fun wanderBacksUpWhenVeryClose() {
        val w = wanderer()
        w.step(10, params, 100, null, false, false)
        assertEquals(Wanderer.State.BACKUP, w.state)
        assertTrue(w.step(20, params, 100, null, false, false).linear < 0f)
    }

    @Test fun wanderDoesNotBackUpIntoSomething() {
        val w = wanderer()
        w.step(10, params, 100, 150, false, false)
        assertEquals(Wanderer.State.TURN, w.state)
    }

    @Test fun wanderEngagesPersonThenCoolsDown() {
        val w = wanderer()
        val first = w.step(10, params, null, null, true, false)
        assertTrue(first.engageStarted)
        assertEquals(0f, first.linear, 0f)
        // Still engaged while busy talking, even past engageMs.
        w.step(6_000, params, null, null, true, true)
        assertEquals(Wanderer.State.ENGAGE, w.state)
        w.step(8_000, params, null, null, true, false)
        assertEquals(Wanderer.State.TURN, w.state)
        // Within the re-engage cooldown a person doesn't trigger a new greeting.
        assertFalse(w.step(9_000, params, null, null, true, false).engageStarted)
    }

    @Test fun wanderStopsAtTimeLimit() {
        val w = wanderer()
        val step = w.step(60_001, params, null, null, false, false)
        assertTrue(step.timedOut)
        assertFalse(w.active)
    }

    // ── Knowledge ───────────────────────────────────────────────────────────

    private fun tempKb(): Pair<KnowledgeBase, File> {
        val dir = Files.createTempDirectory("kb").toFile()
        File(dir, "hours.txt").writeText("The school library is open Monday to Friday from 8am to 6pm.")
        File(dir, "staff.md").writeText("# Staff\n\nThe director of interpreting is Dr. Rivera.")
        File(dir, "photo.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(dir, "sub").mkdir()
        File(dir, "sub/menu.csv").writeText("day,lunch\nMonday,tacos\nTuesday,pasta")
        return KnowledgeBase({ dir }) to dir
    }

    @Test fun knowledgeSearchFindsRelevantFile() {
        val (kb, _) = tempKb()
        val hits = kb.search("When is the library open?", 2)
        assertEquals("hours.txt", hits.first().file)
        assertEquals("sub/menu.csv", kb.search("lunch on tuesday", 1).first().file)
    }

    @Test fun knowledgeIgnoresNonText() {
        val (kb, _) = tempKb()
        assertEquals("Only text files can be read.", kb.readFile("photo.jpg", 0))
    }

    @Test fun knowledgeSandboxBlocksEscapes() {
        val (kb, _) = tempKb()
        assertNull(kb.resolve("../secret.txt"))
        assertNull(kb.resolve("sub/../../x"))
        assertNotNull(kb.resolve("sub/menu.csv"))
        assertTrue(kb.readFile("../../etc/hosts", 0).startsWith("Not allowed"))
    }

    @Test fun knowledgeReadPagesLongFiles() {
        val (_, dir) = tempKb()
        File(dir, "long.txt").writeText("x".repeat(100))
        val kb = KnowledgeBase({ dir }, { 40 })
        assertTrue(kb.readFile("long.txt", 0).contains("offset=40"))
        assertEquals("x".repeat(20), kb.readFile("long.txt", 80))
    }

    @Test fun chunkingSplitsLongText() {
        val chunks = KnowledgeBase.chunk(("word ".repeat(100) + "\n\n").repeat(5))
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 800 })
    }
}

class V4ListeningTest {
    @Test fun mergeReplacesGrowingHypothesis() {
        val segs = mutableListOf<String>()
        ChatAssistant.mergeSegment(segs, "what is")
        ChatAssistant.mergeSegment(segs, "what is the time")
        ChatAssistant.mergeSegment(segs, "in Paris")
        assertEquals(listOf("what is the time", "in Paris"), segs)
    }

    @Test fun mergeIgnoresShorterRepeat() {
        val segs = mutableListOf("tell me a story about frogs")
        ChatAssistant.mergeSegment(segs, "tell me a story")
        assertEquals(listOf("tell me a story about frogs"), segs)
    }

    @Test fun endPhraseOnlyForShortUtterances() {
        val phrases = listOf("goodbye", "thank you knowi", "stop").map { WakeWordListener.normalize(it) }
        assertTrue(ChatAssistant.isEndPhrase("Okay, goodbye!", phrases))
        assertTrue(ChatAssistant.isEndPhrase("Thank you Knowi", phrases))
        assertFalse(ChatAssistant.isEndPhrase("how do I stop the bus at the next station please", phrases))
        assertFalse(ChatAssistant.isEndPhrase("what is the capital of France", phrases))
    }
}

class MicClassifyTest {
    @Test fun classifiesShureAsExternalAndStm32AsBody() {
        val usb = android.media.AudioDeviceInfo.TYPE_USB_HEADSET
        assertEquals(AudioInputs.Kind.EXTERNAL, AudioInputs.classify(usb, "Shure MVX2U"))
        assertEquals(AudioInputs.Kind.BODY_ARRAY, AudioInputs.classify(android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
            "STM32 AUDIO Streaming in FS Mode"))
        assertEquals(AudioInputs.Kind.BUILT_IN, AudioInputs.classify(android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC, ""))
    }
}

class AudioBoardTest {
    @Test fun parsesGainFromDomainJson() {
        val reply = """{"rsp":"010F","Algorithm currently activated":"000E","Volume":64,"SamplingFreq":16000}"""
        assertEquals(64, AudioBoard.parseGain(reply))
        assertNull(AudioBoard.parseGain("""{"rsp":"01"}"""))
        assertNull(AudioBoard.parseGain(null))
    }
}
