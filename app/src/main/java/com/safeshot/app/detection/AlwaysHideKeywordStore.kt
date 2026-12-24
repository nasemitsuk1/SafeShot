package com.safeshot.app.detection

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AlwaysHideKeyword(
    val id: String,
    val term: String,
    val enabled: Boolean = true,
    val createdAtMillis: Long = System.currentTimeMillis()
)

/**
 * Offline Android Keystore-backed encrypted store for user-defined "Always Hide" keywords.
 * Stores a JSON array encrypted with AES-256-GCM (Keystore alias [KEY_ALIAS]) as
 * `Base64(iv + ciphertext)` inside private SharedPreferences ([PREFS_NAME]).
 */
object AlwaysHideKeywordStore {
    private const val TAG = "AlwaysHideKeywordStore"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "safeshot_always_hide_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_LENGTH_BYTES = 12
    private const val GCM_TAG_LENGTH_BITS = 128
    private const val GCM_MIN_PAYLOAD_BYTES = GCM_IV_LENGTH_BYTES + (GCM_TAG_LENGTH_BITS / 8)

    private const val PREFS_NAME = "safeshot_always_hide_prefs"
    private const val KEY_ENCRYPTED_PAYLOAD = "encrypted_keywords_v1"

    private val lock = Any()

    fun getAll(context: Context): List<AlwaysHideKeyword> = synchronized(lock) {
        readAllLocked(context.applicationContext)
    }

    fun getActiveTerms(context: Context): List<String> = synchronized(lock) {
        readAllLocked(context.applicationContext)
            .asSequence()
            .filter { it.enabled && it.term.isNotBlank() }
            .map { it.term }
            .toList()
    }

    /**
     * Trims [rawTerm], rejects blank input, and deduplicates case-insensitively.
     * - If an enabled keyword with the same term (ignoring case) already exists, returns `null`.
     * - If a disabled keyword with the same term (ignoring case) exists, re-enables it, persists,
     *   and returns the re-enabled [AlwaysHideKeyword].
     * - Otherwise creates, persists, and returns the new [AlwaysHideKeyword].
     */
    fun add(context: Context, rawTerm: String): AlwaysHideKeyword? = synchronized(lock) {
        val trimmed = rawTerm.trim()
        if (trimmed.isEmpty()) return null

        val appContext = context.applicationContext
        val current = readAllLocked(appContext).toMutableList()
        val existingIdx = current.indexOfFirst { it.term.equals(trimmed, ignoreCase = true) }
        if (existingIdx >= 0) {
            val existing = current[existingIdx]
            return if (!existing.enabled) {
                val reEnabled = existing.copy(enabled = true)
                current[existingIdx] = reEnabled
                if (writeAllLocked(appContext, current)) reEnabled else null
            } else {
                null
            }
        }

        val added = AlwaysHideKeyword(
            id = UUID.randomUUID().toString(),
            term = trimmed,
            enabled = true,
            createdAtMillis = System.currentTimeMillis()
        )
        current.add(added)
        return if (writeAllLocked(appContext, current)) added else null
    }

    fun setEnabled(context: Context, id: String, enabled: Boolean): List<AlwaysHideKeyword> =
        synchronized(lock) {
            val appContext = context.applicationContext
            val current = readAllLocked(appContext)
            var changed = false
            val updated = current.map { item ->
                if (item.id == id && item.enabled != enabled) {
                    changed = true
                    item.copy(enabled = enabled)
                } else {
                    item
                }
            }
            if (changed && !writeAllLocked(appContext, updated)) {
                return@synchronized current
            }
            updated
        }

    fun remove(context: Context, id: String): List<AlwaysHideKeyword> = synchronized(lock) {
        val appContext = context.applicationContext
        val current = readAllLocked(appContext)
        val updated = current.filterNot { it.id == id }
        if (updated.size != current.size && !writeAllLocked(appContext, updated)) {
            return@synchronized current
        }
        updated
    }

    fun clearAll(context: Context) = synchronized(lock) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ENCRYPTED_PAYLOAD)
            .apply()
    }

    private fun readAllLocked(appContext: Context): List<AlwaysHideKeyword> {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encoded = prefs.getString(KEY_ENCRYPTED_PAYLOAD, null) ?: return emptyList()
        if (encoded.isBlank()) return emptyList()

        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= GCM_MIN_PAYLOAD_BYTES) {
                throw IllegalArgumentException("Corrupted encrypted keyword payload length")
            }
            val iv = combined.copyOfRange(0, GCM_IV_LENGTH_BYTES)
            val ciphertext = combined.copyOfRange(GCM_IV_LENGTH_BYTES, combined.size)

            val secretKey = getExistingKey()
                ?: throw GeneralSecurityException("Missing Keystore key for always-hide keywords")
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val plaintext = cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
            parseJson(plaintext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt/parse always-hide keywords; resetting store", e)
            prefs.edit().remove(KEY_ENCRYPTED_PAYLOAD).apply()
            emptyList()
        }
    }

    private fun writeAllLocked(appContext: Context, items: List<AlwaysHideKeyword>): Boolean {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (items.isEmpty()) {
            prefs.edit().remove(KEY_ENCRYPTED_PAYLOAD).apply()
            return true
        }

        val plaintextBytes = serializeJson(items).toByteArray(Charsets.UTF_8)
        val combined = try {
            encryptWithKey(getOrCreateKey(), plaintextBytes)
        } catch (e: Exception) {
            Log.w(TAG, "Keystore encryption failed; regenerating key and retrying", e)
            deleteKeySilently()
            try {
                encryptWithKey(generateKey(), plaintextBytes)
            } catch (retryError: Exception) {
                Log.e(TAG, "Keystore encryption retry failed; aborting write", retryError)
                return false
            }
        }

        val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
        prefs.edit().putString(KEY_ENCRYPTED_PAYLOAD, encoded).apply()
        return true
    }

    private fun encryptWithKey(secretKey: SecretKey, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        require(iv.size == GCM_IV_LENGTH_BYTES) {
            "Unexpected GCM IV length: ${iv.size}"
        }
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(iv.size + ciphertext.size).apply {
            System.arraycopy(iv, 0, this, 0, iv.size)
            System.arraycopy(ciphertext, 0, this, iv.size, ciphertext.size)
        }
    }

    private fun getExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val entry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        return entry?.secretKey
    }

    private fun getOrCreateKey(): SecretKey = getExistingKey() ?: generateKey()

    private fun generateKey(): SecretKey {
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun deleteKeySilently() {
        runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        }
    }

    private fun serializeJson(items: List<AlwaysHideKeyword>): String {
        val array = JSONArray()
        for (item in items) {
            val obj = JSONObject()
                .put("id", item.id)
                .put("term", item.term)
                .put("enabled", item.enabled)
                .put("createdAtMillis", item.createdAtMillis)
            array.put(obj)
        }
        return array.toString()
    }

    private fun parseJson(raw: String): List<AlwaysHideKeyword> {
        val array = JSONArray(raw)
        val result = ArrayList<AlwaysHideKeyword>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            val term = obj.optString("term", "").trim()
            if (id.isEmpty() || term.isEmpty()) continue
            val enabled = obj.optBoolean("enabled", true)
            val createdAt = obj.optLong("createdAtMillis", System.currentTimeMillis())
            result.add(
                AlwaysHideKeyword(
                    id = id,
                    term = term,
                    enabled = enabled,
                    createdAtMillis = createdAt
                )
            )
        }
        return result
    }
}
