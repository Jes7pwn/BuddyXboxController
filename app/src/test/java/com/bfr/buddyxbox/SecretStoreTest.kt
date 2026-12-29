package com.bfr.buddyxbox

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Real AES-GCM with in-memory keys standing in for Android Keystore. */
class SecretStoreTest {

    private val plainKey = "sk-test-1234567890"
    private val openAi = Settings.OPENAI_KEY.key
    private val liteLlm = Settings.LITELLM_KEY.key

    private val prefs = FakePrefs()
    private val keys = FakeKeys()
    private val logged = ArrayList<String>()
    private val store = SecretStore(prefs, keys) { logged.add(it) }

    private fun enc(name: String) = prefs.data[SecretStore.encKey(name)] as String?
    private fun assertNoPlainKey() = assertFalse(prefs.data.values.any { it.toString().contains(plainKey) })

    // ── Migration ───────────────────────────────────────────────────────────

    @Test fun migrationEncryptsAndRemovesPlainCopies() {
        prefs.data[openAi] = plainKey
        prefs.data[liteLlm] = "$plainKey-lite"
        val settings = AppSettings(prefs, keys)
        assertEquals(plainKey, settings[Settings.OPENAI_KEY])
        assertEquals("$plainKey-lite", settings[Settings.LITELLM_KEY])
        assertFalse(prefs.data.containsKey(openAi))
        assertFalse(prefs.data.containsKey(liteLlm))
        assertNoPlainKey()
    }

    @Test fun migrationSwapsBothCopiesInOneCommit() {
        prefs.data[openAi] = plainKey
        store.migrate(listOf(openAi))
        assertEquals(1, prefs.writes)
    }

    @Test fun migrationFailureKeepsPlainKeyWorkingAndRetries() {
        prefs.data[openAi] = plainKey
        keys.failure = ProviderException("keystore down")
        assertEquals(plainKey, AppSettings(prefs, keys)[Settings.OPENAI_KEY])
        assertEquals(plainKey, prefs.data[openAi])
        assertNull(enc(openAi))

        keys.failure = null
        assertEquals(plainKey, AppSettings(prefs, keys)[Settings.OPENAI_KEY])
        assertNoPlainKey()
    }

    @Test fun migrationKeepsPlainKeyWhenItCannotBeReadBack() {
        prefs.data[openAi] = plainKey
        keys.forgetful = true  // every lookup misses, so what was encrypted can't be decrypted
        store.migrate(listOf(openAi))
        assertEquals(plainKey, prefs.data[openAi])
        assertNull(enc(openAi))
    }

    @Test fun oneFailedMigrationDoesNotBlockTheOther() {
        prefs.data[openAi] = plainKey
        prefs.data[liteLlm] = "other"
        keys.failFor = openAi
        store.migrate(listOf(openAi, liteLlm))
        assertEquals(plainKey, prefs.data[openAi])
        assertFalse(prefs.data.containsKey(liteLlm))
        assertEquals("other", store.read(liteLlm))
    }

    @Test fun blankPlainValueIsJustRemoved() {
        prefs.data[openAi] = ""
        store.migrate(listOf(openAi))
        assertTrue(prefs.data.isEmpty())
        assertFalse(store.isUnreadable(openAi))
    }

    @Test fun secondStartChangesNothing() {
        prefs.data[openAi] = plainKey
        AppSettings(prefs, keys)
        val before = HashMap(prefs.data)
        AppSettings(prefs, keys)
        assertEquals(before, prefs.data)
    }

    @Test fun plainKeyFromADowngradeReplacesTheOlderEncryptedOne() {
        AppSettings(prefs, keys).set(Settings.OPENAI_KEY, "older")
        prefs.data[openAi] = plainKey
        assertEquals(plainKey, AppSettings(prefs, keys)[Settings.OPENAI_KEY])
        assertNoPlainKey()
    }

    // ── Unreadable values ───────────────────────────────────────────────────

    private fun savedThenKeysLost(): AppSettings {
        AppSettings(prefs, keys).set(Settings.OPENAI_KEY, plainKey)
        keys.keys.clear()
        return AppSettings(prefs, keys)
    }

    @Test fun lostKeystoreKeyReadsBlankAndIsReported() {
        val settings = savedThenKeysLost()
        assertEquals("", settings[Settings.OPENAI_KEY])
        assertTrue(settings.isUnreadable(Settings.OPENAI_KEY))
        assertFalse(settings.isUnreadable(Settings.LITELLM_KEY))
    }

    @Test fun damagedValuesAreUnreadableNotACrash() {
        write(openAi, plainKey)
        val good = enc(openAi)!!
        val flipped = good.dropLast(6) + (if (good[good.length - 6] == 'A') 'B' else 'A') + good.takeLast(5)
        for (bad in listOf("", "v1", "v1::", "v1:!!:!!", "v9:" + good.drop(3), good.dropLast(8), flipped)) {
            prefs.data[SecretStore.encKey(openAi)] = bad
            assertEquals("", store.read(openAi))
            assertTrue("\"$bad\"", store.isUnreadable(openAi))
        }
    }

    @Test fun valueCopiedToAnotherSettingIsRejected() {
        write(openAi, plainKey)
        keys.keys[liteLlm] = keys.keys[openAi]!!
        prefs.data[SecretStore.encKey(liteLlm)] = enc(openAi)
        assertTrue(store.isUnreadable(liteLlm))
    }

    @Test fun reenteringAnUnreadableKeyWorks() {
        val settings = savedThenKeysLost()
        assertTrue(settings.save(mapOf(Settings.OPENAI_KEY to "sk-new")).isEmpty())
        assertEquals("sk-new", settings[Settings.OPENAI_KEY])
        assertFalse(settings.isUnreadable(Settings.OPENAI_KEY))
    }

    @Test fun invalidatedKeystoreKeyIsReplacedOnReentry() {
        write(openAi, plainKey)
        keys.damaged.add(openAi)
        assertTrue(store.isUnreadable(openAi))
        assertTrue(write(openAi, "sk-new"))
        assertEquals("sk-new", store.read(openAi))
    }

    @Test fun savingOtherSettingsKeepsATemporarilyUnreadableKey() {
        AppSettings(prefs, keys).set(Settings.OPENAI_KEY, plainKey)
        keys.failure = ProviderException("busy")
        val settings = AppSettings(prefs, keys)
        val form = Settings.ALL.associateWith { settings[it] as Any }  // what Settings → Save sends
        assertTrue(settings.save(form).isEmpty())
        keys.failure = null
        assertEquals(plainKey, settings[Settings.OPENAI_KEY])
    }

    @Test fun aiRequestAsksForAnUnreadableKeyAgain() {
        val settings = savedThenKeysLost()
        val e = assertThrows(IOException::class.java) { LlmConfig.from(settings) }
        assertTrue(e.message!!.contains("enter it again in Settings"))
    }

    // ── Saving ──────────────────────────────────────────────────────────────

    private fun write(name: String, value: String): Boolean {
        val editor = prefs.edit()
        return store.write(editor, name, value).also { editor.apply() }
    }

    @Test fun failedSaveNamesTheKeyKeepsTheOldOneAndSavesTheRest() {
        val settings = AppSettings(prefs, keys)
        settings.set(Settings.OPENAI_KEY, "old")
        keys.failFor = openAi
        val failed = settings.save(mapOf(Settings.OPENAI_KEY to plainKey, Settings.ROBOT_NAME to "Bob"))
        assertEquals(listOf<Setting<*>>(Settings.OPENAI_KEY), failed)
        assertEquals("Bob", settings[Settings.ROBOT_NAME])
        assertNoPlainKey()
        keys.failFor = null
        assertEquals("old", settings[Settings.OPENAI_KEY])
    }

    @Test fun clearingAKeyRemovesEveryCopy() {
        write(openAi, plainKey)
        assertTrue(write(openAi, ""))
        assertTrue(prefs.data.isEmpty())
    }

    @Test fun sameKeyEncryptsDifferentlyEachTime() {
        write(openAi, plainKey)
        val first = enc(openAi)
        write(openAi, "x")
        write(openAi, plainKey)
        assertNotEquals(first, enc(openAi))
    }

    @Test fun resetClearsKeys() {
        val settings = AppSettings(prefs, keys)
        settings.set(Settings.OPENAI_KEY, plainKey)
        settings.resetAll()
        assertEquals("", settings[Settings.OPENAI_KEY])
        assertFalse(settings.isUnreadable(Settings.OPENAI_KEY))
    }

    // ── Future settings and leaks ───────────────────────────────────────────

    @Test fun anySecretSettingIsEncrypted() {
        val claude = TextSetting("claudeKey", "Claude API key", "AI", "", secret = true)
        val settings = AppSettings(prefs, keys)
        settings.set(claude, plainKey)
        assertEquals(plainKey, settings[claude])
        assertNoPlainKey()
    }

    @Test fun secretSettingsCannotBypassEncryption() {
        assertThrows(IllegalStateException::class.java) { Settings.OPENAI_KEY.write(prefs.edit(), plainKey) }
        assertThrows(IllegalStateException::class.java) { Settings.OPENAI_KEY.read(prefs) }
    }

    @Test fun settingsNamedLikeKeysAreSecret() {
        val looksSecret = Regex("(key|token|password|secret)$", RegexOption.IGNORE_CASE)
        val named = Settings.ALL.filter { looksSecret.containsMatchIn(it.key) }
        assertTrue(named.containsAll(listOf(Settings.OPENAI_KEY, Settings.LITELLM_KEY)))
        for (s in named) assertTrue("${s.key} must be secret", s is TextSetting && s.secret)
    }

    @Test fun logsNeverContainTheKey() {
        prefs.data[openAi] = plainKey
        keys.failure = ProviderException("rejected $plainKey")
        store.migrate(listOf(openAi))
        write(openAi, "$plainKey-2")
        assertEquals(2, logged.size)
        assertFalse(logged.any { it.contains(plainKey) })
    }

    @Test fun configHidesTheKeyInTextAndErrors() {
        val config = LlmConfig("http://h", plainKey, "m", 0f, 1, "", 1, "OpenAI")
        assertFalse(config.toString().contains(plainKey))
        assertEquals("bad [key]!", config.redact("bad $plainKey!"))
        assertEquals("text", config.copy(apiKey = "").redact("text"))
    }

    @Test fun keyWithIllegalCharacterIsNotQuotedInTheError() {
        val config = LlmConfig("http://h", "$plainKey\n", "m", 0f, 1, "", 1, "OpenAI")
        val e = assertThrows(IOException::class.java) { config.checkKey() }
        assertTrue(e.message!!.contains("unusual character"))
        assertFalse(e.message!!.contains(plainKey))
    }

    // ── Fakes ───────────────────────────────────────────────────────────────

    private class FakeKeys : SecretKeys {
        val keys = HashMap<String, SecretKey>()
        val damaged = HashSet<String>()
        var failure: RuntimeException? = null
        var failFor: String? = null
        var forgetful = false

        private fun maybeFail(name: String) {
            failure?.let { throw it }
            if (name == failFor) throw ProviderException()
        }

        override fun find(name: String): SecretKey? {
            maybeFail(name)
            if (name in damaged) throw UnrecoverableKeyException()
            return if (forgetful) null else keys[name]
        }

        override fun create(name: String): SecretKey {
            maybeFail(name)
            damaged.remove(name)
            return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { keys[name] = it }
        }
    }

    private class FakePrefs : SharedPreferences {
        val data = HashMap<String, Any?>()
        var writes = 0

        @Suppress("UNCHECKED_CAST")
        private fun <T> value(key: String?, def: T): T = if (data.containsKey(key)) data[key] as T else def

        override fun getAll(): MutableMap<String, *> = data
        override fun getString(key: String?, defValue: String?): String? = value(key, defValue)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = value(key, defValues)
        override fun getInt(key: String?, defValue: Int): Int = value(key, defValue)
        override fun getLong(key: String?, defValue: Long): Long = value(key, defValue)
        override fun getFloat(key: String?, defValue: Float): Float = value(key, defValue)
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = value(key, defValue)
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        /** Like the real one: nothing changes until commit/apply, and clear() runs before the puts. */
        override fun edit() = object : SharedPreferences.Editor {
            private val puts = HashMap<String, Any?>()
            private val removes = HashSet<String>()
            private var clear = false

            private fun put(key: String?, v: Any?) = apply { puts[key!!] = v; removes.remove(key) }
            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values)
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = apply { removes.add(key!!); puts.remove(key) }
            override fun clear() = apply { clear = true }
            override fun commit(): Boolean {
                if (clear) data.clear()
                data.keys.removeAll(removes)
                data.putAll(puts)
                writes++
                return true
            }
            override fun apply() { commit() }
        }
    }
}
