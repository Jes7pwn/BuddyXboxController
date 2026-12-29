package com.bfr.buddyxbox

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Where the encryption keys live. Android Keystore on the robot, plain in-memory keys in unit tests. */
interface SecretKeys {
    /** The existing key for [name], or null if there is none. */
    fun find(name: String): SecretKey?
    /** Makes a new key for [name], replacing any existing one. */
    fun create(name: String): SecretKey
}

/** AES-256 keys that Android Keystore generates and never hands out, one per setting. */
object KeystoreSecretKeys : SecretKeys {
    private const val PROVIDER = "AndroidKeyStore"

    private fun alias(name: String) = "buddyxbox.setting.$name"

    override fun find(name: String): SecretKey? =
        KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(alias(name), null) as SecretKey?

    override fun create(name: String): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias(name),
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }
}

/**
 * Encrypted storage for every [TextSetting] marked `secret`. The encrypted value sits in the same
 * SharedPreferences file under "<key>.enc"; versions up to 4.4 kept the plain value under "<key>".
 *
 * Failures never throw and never discard anything: a value that can't be decrypted reads as blank and is
 * reported by [isUnreadable], and a plain value that can't be encrypted yet stays where it is.
 * Log lines carry the setting name and the exception class only, because messages could quote a key.
 */
class SecretStore(
    private val prefs: SharedPreferences,
    private val keys: SecretKeys,
    private val log: (String) -> Unit = { Log.w("BuddyXbox", it) },
) {
    fun read(name: String): String = load(name).orEmpty()

    /** True when something is saved under [name] but can't be decrypted, so it has to be entered again. */
    fun isUnreadable(name: String): Boolean = load(name) == null

    /**
     * Queues [value] on [editor]. A blank over an unreadable value changes nothing, so saving other
     * settings doesn't throw away a key that may become readable again.
     * @return false when the value couldn't be encrypted; the editor and the stored value are untouched
     */
    fun write(editor: SharedPreferences.Editor, name: String, value: String): Boolean {
        val current = load(name)
        if (value.isBlank()) {
            if (current != null) editor.remove(name).remove(encKey(name))
            return true
        }
        // Unchanged and already safe, or unchanged and waiting for a migration that will be retried.
        if (value == current) return true
        val sealed = seal(name, value) ?: return false
        editor.putString(encKey(name), sealed).remove(name)
        return true
    }

    /**
     * Encrypts plain values left by older versions. The encrypted value is added and the plain one removed
     * in a single commit, and only after decrypting it gives the original back. Runs on every start, so a
     * failed migration is retried; until then [read] keeps returning the plain value.
     */
    fun migrate(names: List<String>) {
        val editor = prefs.edit()
        var changed = false
        for (name in names) {
            val plain = prefs.getString(name, null) ?: continue
            if (plain.isBlank()) {
                editor.remove(name)
            } else {
                val sealed = seal(name, plain) ?: continue
                editor.putString(encKey(name), sealed).remove(name)
            }
            changed = true
        }
        if (changed && !editor.commit()) log("Saving encrypted settings failed; will retry")
    }

    /** @return the value, "" when nothing is saved, or null when it can't be decrypted */
    private fun load(name: String): String? {
        // A plain value always wins: it is either not migrated yet or was written later by an older version.
        prefs.getString(name, null)?.let { return it }
        val sealed = prefs.getString(encKey(name), null) ?: return ""
        return try {
            open(name, sealed)
        } catch (e: Exception) {
            log("Can't decrypt setting $name: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Encrypts and checks the result. @return null on failure */
    private fun seal(name: String, value: String): String? = try {
        encrypt(name, value).also {
            if (open(name, it) != value) throw GeneralSecurityException()
        }
    } catch (e: Exception) {
        log("Can't encrypt setting $name: ${e.javaClass.simpleName}")
        null
    }

    private fun encrypt(name: String, value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, keys.find(name) ?: keys.create(name))
        } catch (e: GeneralSecurityException) {
            // A damaged or invalidated key would block re-entering the value forever, so replace it.
            if (e !is InvalidKeyException && e !is UnrecoverableKeyException) throw e
            cipher.init(Cipher.ENCRYPT_MODE, keys.create(name))
        }
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        val data = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val b64 = Base64.getEncoder()
        return "$VERSION:${b64.encodeToString(cipher.iv)}:${b64.encodeToString(data)}"
    }

    private fun open(name: String, sealed: String): String {
        val parts = sealed.split(':')
        if (parts.size != 3 || parts[0] != VERSION) throw GeneralSecurityException("Unknown format")
        val key = keys.find(name) ?: throw UnrecoverableKeyException("No key")
        val b64 = Base64.getDecoder()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, b64.decode(parts[1])))
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(b64.decode(parts[2])), Charsets.UTF_8)
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val VERSION = "v1"

        fun encKey(name: String) = "$name.enc"
    }
}
