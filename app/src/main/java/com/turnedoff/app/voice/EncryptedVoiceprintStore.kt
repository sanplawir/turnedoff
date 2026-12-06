package com.turnedoff.app.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class OwnerVoiceprint(
    val embedding: FloatArray,
    val phraseCount: Int,
    val modelId: String,
    val enrolledAt: Long
)

/**
 * Encrypts and persists the owner's averaged neural speaker embedding locally using
 * Android Keystore AES-256-GCM (no raw float vector is ever written in plaintext to disk).
 */
class EncryptedVoiceprintStore(
    private val storageFile: File,
    private val encryptor: (ByteArray) -> ByteArray = ::encryptWithKeystore,
    private val decryptor: (ByteArray) -> ByteArray = ::decryptWithKeystore
) {
    constructor(context: Context) : this(
        storageFile = File(context.applicationContext.filesDir, FILE_NAME)
    )

    private val lock = Any()

    fun hasProfile(): Boolean = synchronized(lock) {
        storageFile.exists() && storageFile.length() > IV_LENGTH_BYTES
    }

    fun saveProfile(
        embedding: FloatArray,
        phraseCount: Int,
        modelId: String,
        enrolledAt: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        try {
            val arr = JSONArray()
            for (v in embedding) arr.put(v.toDouble())
            val json = JSONObject().apply {
                put("version", 1)
                put("dim", embedding.size)
                put("phraseCount", phraseCount)
                put("modelId", modelId)
                put("enrolledAt", enrolledAt)
                put("embedding", arr)
            }.toString().toByteArray(Charsets.UTF_8)

            val encrypted = encryptor(json)
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "$FILE_NAME.tmp")
            tmp.writeBytes(encrypted)
            if (storageFile.exists()) storageFile.delete()
            val ok = tmp.renameTo(storageFile)
            JarvisLog.d("SPEAKER_VERIFY", "Saved encrypted owner voiceprint (dim=${embedding.size}, phrases=$phraseCount, ok=$ok)")
            ok
        } catch (t: Throwable) {
            JarvisLog.e("SPEAKER_VERIFY", "Failed to save encrypted owner voiceprint", t)
            false
        }
    }

    fun loadProfile(): OwnerVoiceprint? = synchronized(lock) {
        if (!storageFile.exists()) return null
        try {
            val raw = storageFile.readBytes()
            if (raw.size <= IV_LENGTH_BYTES) return null
            val plain = decryptor(raw).toString(Charsets.UTF_8)
            val obj = JSONObject(plain)
            val arr = obj.getJSONArray("embedding")
            val vec = FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
            if (vec.isEmpty()) return null
            OwnerVoiceprint(
                embedding = vec,
                phraseCount = obj.optInt("phraseCount", 8),
                modelId = obj.optString("modelId", ""),
                enrolledAt = obj.optLong("enrolledAt", 0L)
            )
        } catch (t: Throwable) {
            JarvisLog.e("SPEAKER_VERIFY", "Failed to decrypt/load owner voiceprint", t)
            null
        }
    }

    fun deleteProfile(): Boolean = synchronized(lock) {
        try {
            val deleted = !storageFile.exists() || storageFile.delete()
            JarvisLog.d("SPEAKER_VERIFY", "Deleted owner voiceprint (deleted=$deleted)")
            deleted
        } catch (t: Throwable) {
            JarvisLog.e("SPEAKER_VERIFY", "Failed to delete owner voiceprint", t)
            false
        }
    }

    companion object {
        private const val FILE_NAME = "jarvis_owner_voiceprint.enc"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "turnedoff_jarvis_voiceprint_aes256"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES = 12
        private const val TAG_LENGTH_BITS = 128

        private fun getOrCreateKey(): SecretKey {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return existing.secretKey

            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            return gen.generateKey()
        }

        private fun encryptWithKeystore(plainBytes: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plainBytes)
            return ByteArray(iv.size + ciphertext.size).apply {
                System.arraycopy(iv, 0, this, 0, iv.size)
                System.arraycopy(ciphertext, 0, this, iv.size, ciphertext.size)
            }
        }

        private fun decryptWithKeystore(encryptedBytes: ByteArray): ByteArray {
            val iv = encryptedBytes.copyOfRange(0, IV_LENGTH_BYTES)
            val ciphertext = encryptedBytes.copyOfRange(IV_LENGTH_BYTES, encryptedBytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            return cipher.doFinal(ciphertext)
        }
    }
}
