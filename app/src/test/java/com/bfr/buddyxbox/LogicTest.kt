package com.bfr.buddyxbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LogicTest {

    @Test fun shapeAxisZeroInsideDeadZone() {
        assertEquals(0f, shapeAxis(0.1f, 0.15f), 0f)
        assertEquals(0f, shapeAxis(-0.14f, 0.15f), 0f)
    }

    @Test fun shapeAxisFullAtEdgeAndKeepsSign() {
        assertEquals(1f, shapeAxis(1f, 0.15f), 1e-6f)
        assertEquals(-1f, shapeAxis(-1f, 0.15f), 1e-6f)
    }

    @Test fun trackingProportionalDeadBandAndEdge() {
        assertEquals(0f, HeadTracker.proportional(0.05f, 0.08f), 0f)
        assertEquals(1f, HeadTracker.proportional(0.5f, 0.08f), 1e-6f)
        assertEquals(-1f, HeadTracker.proportional(-0.5f, 0.08f), 1e-6f)
        assertEquals(0.5f, HeadTracker.proportional(0.29f, 0.08f), 1e-6f)
    }

    @Test fun joinUrlHandlesSlashesAndV1() {
        assertEquals("https://api.openai.com/v1/chat/completions",
            LlmConfig.joinUrl("https://api.openai.com/", "/v1/chat/completions"))
        assertEquals("http://10.0.0.5:4000/v1/chat/completions",
            LlmConfig.joinUrl("http://10.0.0.5:4000/v1", "/v1/chat/completions"))
        assertEquals("http://host:4000/chat/completions", LlmConfig.joinUrl("http://host:4000", "chat/completions"))
    }

    @Test fun forSpeechStripsMarkdown() {
        assertEquals("Hello world. Item one Item two see docs",
            LlmClient.forSpeech("**Hello** _world_.\n- Item one\n- Item two\n[see docs](http://x)"))
    }

    @Test fun validMmRejectsZero() {
        assertNull(SensorWatcher.validMm(0))
        assertNull(SensorWatcher.validMm(-3))
        assertEquals(120, SensorWatcher.validMm(120))
    }

    @Test fun reactionOfUnknownIsNone() {
        assertEquals(Reaction.NONE, Reaction.of("nope"))
        assertEquals(Reaction.LOVE, Reaction.of("LOVE"))
    }

    @Test fun settingKeysAreUnique() {
        val keys = Settings.ALL.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
    }
}
