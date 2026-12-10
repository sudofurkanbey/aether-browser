package com.aether.browser.core.downloader

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Size
import com.aether.browser.core.network.AetherTunnelState
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * Private AES-256-GCM Encrypted Downloads Vault hidden from OS MediaStore/Gallery,
 * with PIN-wrapped DEK (PBKDF2WithHmacSHA256), sealed per-file FEKs (RSA-2048-OAEP),
 * and hardware-backed BIOMETRIC_STRONG CryptoObject key wrapping.
 */
class AetherVaultManager(private val appContext: Context) {

    companion object {
        private const val PREFS_NAME = "aether_vault_prefs"
        private const val KEY_FILES_JSON = "vault_files_json"
        private const val KEY_PASSWORD_ENABLED = "password_enabled"
        private const val KEY_PASSWORD_SALT = "password_salt_b64"
        private const val KEY_PASSWORD_HASH = "password_hash_b64"
        private const val KEY_FAILED_ATTEMPTS = "failed_attempts"
        private const val KEY_LOCKOUT_UNTIL = "lockout_until_ms"
        private const val KEY_BIOMETRIC_ENABLED = "biometric_enabled"
        private const val KEY_AUTO_LOCK_SEC = "auto_lock_sec"

        // Cryptographic key-wrapping (Format v2)
        private const val KEY_WRAPPED_DEK_PIN_B64 = "wrapped_dek_pin_b64"
        private const val KEY_WRAPPED_DEK_PIN_SALT_B64 = "wrapped_dek_pin_salt_b64"
        private const val KEY_WRAPPED_DEK_PIN_IV_B64 = "wrapped_dek_pin_iv_b64"
        private const val KEY_WRAPPED_DEK_DEVICE_B64 = "wrapped_dek_device_b64"
        private const val KEY_WRAPPED_DEK_DEVICE_IV_B64 = "wrapped_dek_device_iv_b64"
        private const val KEY_WRAPPED_DEK_BIO_B64 = "wrapped_dek_bio_b64"
        private const val KEY_WRAPPED_DEK_BIO_IV_B64 = "wrapped_dek_bio_iv_b64"
        private const val KEY_SEAL_PUBKEY_B64 = "vault_seal_pubkey_b64"
        private const val KEY_SEAL_PRIVKEY_ENC_B64 = "vault_seal_privkey_enc_b64"
        private const val KEY_SEAL_PRIVKEY_IV_B64 = "vault_seal_privkey_iv_b64"
        private const val KEY_V2_MIGRATION_DONE = "vault_v2_migration_done"

        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "aether_vault_aes256_v1"
        private const val BIO_KEY_ALIAS = "aether_vault_bio_wrap_v2"
        private const val MAGIC = 0x41564C54 // "AVLT"
        private const val FORMAT_VERSION_V1: Byte = 1
        private const val FORMAT_VERSION_V2: Byte = 2
        private const val CHUNK_SIZE = 65_536
        private const val GCM_TAG_BITS = 128
        private const val DEK_BYTES = 32
        private const val PBKDF2_ITERATIONS = 120_000
        private const val MAX_SHARED_IMPORT_BYTES = 2L * 1024L * 1024L * 1024L
        private const val RSA_TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding"

        private val OAEP_PARAMS = OAEPParameterSpec(
            "SHA-256",
            "MGF1",
            MGF1ParameterSpec.SHA1,
            PSource.PSpecified.DEFAULT
        )
    }

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val metaLock = Any()
    private val cryptoLock = Any()
    private val migrationExecutor = Executors.newSingleThreadExecutor()
    private val migrationRunning = AtomicBoolean(false)
    private val rng = SecureRandom()

    @Volatile
    private var unlockedDek: ByteArray? = null

    @Volatile
    private var unlockedPrivateKey: PrivateKey? = null

    @Volatile
    private var cachedFileCount: Int = -1

    @Volatile
    private var cachedTotalSizeBytes: Long = 0L

    private val vaultDir: File
        get() = File(appContext.filesDir, "aether_vault").apply {
            if (!exists()) mkdirs()
            ensureNoMedia(this)
        }

    val previewCacheDir: File
        get() = File(appContext.cacheDir, "vault_preview").apply {
            if (!exists()) mkdirs()
            ensureNoMedia(this)
        }

    val stagingCacheDir: File
        get() = File(appContext.cacheDir, "vault_staging").apply {
            if (!exists()) mkdirs()
            ensureNoMedia(this)
        }

    private fun ensureNoMedia(dir: File) {
        try {
            val nomedia = File(dir, ".nomedia")
            if (!nomedia.exists()) nomedia.createNewFile()
        } catch (_: Exception) {
        }
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun hashPin(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun derivePinKek(pin: String, salt: ByteArray): SecretKeySpec {
        val raw = hashPin(pin, salt)
        return try {
            SecretKeySpec(raw.copyOf(), "AES")
        } finally {
            raw.fill(0)
        }
    }

    private fun wrapBytesAesGcm(plain: ByteArray, key: SecretKey): Pair<String, String> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(plain)
        return Pair(
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        )
    }

    private fun unwrapBytesAesGcm(encB64: String?, ivB64: String?, key: SecretKey): ByteArray? {
        if (encB64.isNullOrBlank() || ivB64.isNullOrBlank()) return null
        return try {
            val iv = Base64.decode(ivB64, Base64.DEFAULT)
            val enc = Base64.decode(encB64, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(enc)
        } catch (_: Exception) {
            null
        }
    }

    private fun initSealKeyPairLocked(existingDek: ByteArray? = null): Pair<ByteArray, PrivateKey> {
        val dek = existingDek ?: ByteArray(DEK_BYTES).also { rng.nextBytes(it) }
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, rng)
        val kp = kpg.generateKeyPair()
        val privBytes = kp.private.encoded
        val dekKey = SecretKeySpec(dek, "AES")
        val (privIvB64, privEncB64) = try {
            wrapBytesAesGcm(privBytes, dekKey)
        } finally {
            privBytes.fill(0)
        }
        prefs.edit()
            .putString(KEY_SEAL_PUBKEY_B64, Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP))
            .putString(KEY_SEAL_PRIVKEY_IV_B64, privIvB64)
            .putString(KEY_SEAL_PRIVKEY_ENC_B64, privEncB64)
            .apply()
        return Pair(dek, kp.private)
    }

    private fun decodePrivateKey(pkcs8Bytes: ByteArray): PrivateKey {
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
    }

    private fun getSealPublicKeyLocked(): PublicKey? {
        val pubB64 = prefs.getString(KEY_SEAL_PUBKEY_B64, null)
        if (!pubB64.isNullOrBlank()) {
            return runCatching {
                val encoded = Base64.decode(pubB64, Base64.DEFAULT)
                KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(encoded))
            }.getOrNull()
        }
        if (!isPasswordEnabled() && ensureDeviceDekUnlockedLocked()) {
            val freshB64 = prefs.getString(KEY_SEAL_PUBKEY_B64, null) ?: return null
            return runCatching {
                val encoded = Base64.decode(freshB64, Base64.DEFAULT)
                KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(encoded))
            }.getOrNull()
        }
        return null
    }

    private fun unlockWithDekLocked(dek: ByteArray): Boolean {
        val encPrivB64 = prefs.getString(KEY_SEAL_PRIVKEY_ENC_B64, null)
        val ivPrivB64 = prefs.getString(KEY_SEAL_PRIVKEY_IV_B64, null)
        if (encPrivB64.isNullOrBlank() || ivPrivB64.isNullOrBlank()) {
            val (createdDek, createdPriv) = initSealKeyPairLocked(dek.copyOf())
            replaceInMemoryKeysLocked(createdDek, createdPriv)
            scheduleLegacyV1MigrationAsync()
            return true
        }
        val privBytes = unwrapBytesAesGcm(encPrivB64, ivPrivB64, SecretKeySpec(dek, "AES"))
            ?: return false
        return try {
            val privKey = decodePrivateKey(privBytes)
            replaceInMemoryKeysLocked(dek.copyOf(), privKey)
            scheduleLegacyV1MigrationAsync()
            true
        } catch (_: Exception) {
            false
        } finally {
            privBytes.fill(0)
        }
    }

    private fun replaceInMemoryKeysLocked(dek: ByteArray?, privKey: PrivateKey?) {
        unlockedDek?.fill(0)
        unlockedDek = dek
        unlockedPrivateKey = privKey
    }

    private fun ensureDeviceDekUnlockedLocked(): Boolean {
        if (isPasswordEnabled()) return false
        if (unlockedDek != null && unlockedPrivateKey != null) {
            if (!prefs.getBoolean(KEY_V2_MIGRATION_DONE, false)) {
                scheduleLegacyV1MigrationAsync()
            }
            return true
        }
        val deviceWrapped = prefs.getString(KEY_WRAPPED_DEK_DEVICE_B64, null)
        val deviceIv = prefs.getString(KEY_WRAPPED_DEK_DEVICE_IV_B64, null)
        if (!deviceWrapped.isNullOrBlank() && !deviceIv.isNullOrBlank()) {
            val dek = unwrapBytesAesGcm(deviceWrapped, deviceIv, getOrCreateMasterKey())
            if (dek != null) {
                try {
                    if (unlockWithDekLocked(dek)) return true
                } finally {
                    dek.fill(0)
                }
            }
        }
        val (newDek, newPriv) = initSealKeyPairLocked()
        val (ivB64, encB64) = wrapBytesAesGcm(newDek, getOrCreateMasterKey())
        prefs.edit()
            .putString(KEY_WRAPPED_DEK_DEVICE_IV_B64, ivB64)
            .putString(KEY_WRAPPED_DEK_DEVICE_B64, encB64)
            .apply()
        replaceInMemoryKeysLocked(newDek, newPriv)
        scheduleLegacyV1MigrationAsync()
        return true
    }

    fun lockVault() {
        synchronized(cryptoLock) {
            replaceInMemoryKeysLocked(null, null)
        }
    }

    /**
     * Lock-free and side-effect-free readiness check safe to invoke from UI/snapshot paths.
     */
    fun isVaultUnlockedInMemory(): Boolean =
        !isPasswordEnabled() || (unlockedDek != null && unlockedPrivateKey != null)

    fun isPasswordEnabled(): Boolean = prefs.getBoolean(KEY_PASSWORD_ENABLED, false)

    fun hasBiometricWrappedDek(): Boolean =
        !prefs.getString(KEY_WRAPPED_DEK_BIO_B64, null).isNullOrBlank() &&
            !prefs.getString(KEY_WRAPPED_DEK_BIO_IV_B64, null).isNullOrBlank()

    fun isBiometricEnabled(): Boolean =
        isPasswordEnabled() && prefs.getBoolean(KEY_BIOMETRIC_ENABLED, false) && hasBiometricWrappedDek()

    fun setBiometricEnabled(enabled: Boolean) {
        if (!enabled || !isPasswordEnabled()) {
            clearBiometricWrapper()
        } else {
            prefs.edit().putBoolean(KEY_BIOMETRIC_ENABLED, true).apply()
        }
    }

    private fun clearBiometricWrapperLocked() {
        prefs.edit()
            .putBoolean(KEY_BIOMETRIC_ENABLED, false)
            .remove(KEY_WRAPPED_DEK_BIO_B64)
            .remove(KEY_WRAPPED_DEK_BIO_IV_B64)
            .apply()
        runCatching {
            KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }.deleteEntry(BIO_KEY_ALIAS)
        }
    }

    fun clearBiometricWrapper() {
        synchronized(cryptoLock) {
            clearBiometricWrapperLocked()
        }
    }

    fun prepareBiometricEncryptCipher(): Cipher? {
        synchronized(cryptoLock) {
            if (!isPasswordEnabled() || unlockedDek == null) return null
            return try {
                val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                runCatching { ks.deleteEntry(BIO_KEY_ALIAS) }
                val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                val builder = KeyGenParameterSpec.Builder(
                    BIO_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setUserAuthenticationRequired(true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    builder.setInvalidatedByBiometricEnrollment(true)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                } else {
                    @Suppress("DEPRECATION")
                    builder.setUserAuthenticationValidityDurationSeconds(-1)
                }
                keyGen.init(builder.build())
                val bioKey = keyGen.generateKey()
                Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.ENCRYPT_MODE, bioKey)
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    fun completeBiometricEnrollment(authenticatedCipher: Cipher): Boolean {
        synchronized(cryptoLock) {
            val dek = unlockedDek ?: return false
            if (!isPasswordEnabled()) return false
            return try {
                val iv = authenticatedCipher.iv
                val encrypted = authenticatedCipher.doFinal(dek)
                prefs.edit()
                    .putBoolean(KEY_BIOMETRIC_ENABLED, true)
                    .putString(KEY_WRAPPED_DEK_BIO_IV_B64, Base64.encodeToString(iv, Base64.NO_WRAP))
                    .putString(KEY_WRAPPED_DEK_BIO_B64, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                    .apply()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Returns Pair(Cipher?, keyPermanentlyInvalidated).
     * When keyPermanentlyInvalidated == true, biometric wrapper was cleared because enrollment changed.
     */
    fun prepareBiometricDecryptCipher(): Pair<Cipher?, Boolean> {
        synchronized(cryptoLock) {
            if (!isBiometricEnabled()) return Pair(null, false)
            val ivB64 = prefs.getString(KEY_WRAPPED_DEK_BIO_IV_B64, null) ?: return Pair(null, true)
            return try {
                val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                val bioKey = ks.getKey(BIO_KEY_ALIAS, null) as? SecretKey
                if (bioKey == null) {
                    clearBiometricWrapperLocked()
                    return Pair(null, true)
                }
                val iv = Base64.decode(ivB64, Base64.DEFAULT)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, bioKey, GCMParameterSpec(GCM_TAG_BITS, iv))
                Pair(cipher, false)
            } catch (_: KeyPermanentlyInvalidatedException) {
                clearBiometricWrapperLocked()
                Pair(null, true)
            } catch (_: Exception) {
                Pair(null, false)
            }
        }
    }

    fun unlockWithBiometricCipher(authenticatedCipher: Cipher): Boolean {
        synchronized(cryptoLock) {
            if (!isPasswordEnabled()) return ensureDeviceDekUnlockedLocked()
            val encB64 = prefs.getString(KEY_WRAPPED_DEK_BIO_B64, null) ?: return false
            return try {
                val enc = Base64.decode(encB64, Base64.DEFAULT)
                val dek = authenticatedCipher.doFinal(enc)
                try {
                    val ok = unlockWithDekLocked(dek)
                    if (ok) {
                        prefs.edit().putInt(KEY_FAILED_ATTEMPTS, 0).putLong(KEY_LOCKOUT_UNTIL, 0L).apply()
                    }
                    ok
                } finally {
                    dek.fill(0)
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    fun getAutoLockSeconds(): Int = prefs.getInt(KEY_AUTO_LOCK_SEC, 60)

    fun setAutoLockSeconds(seconds: Int) {
        val normalized = if (seconds in listOf(-1, 0, 60, 300)) seconds else 60
        prefs.edit().putInt(KEY_AUTO_LOCK_SEC, normalized).apply()
    }

    fun getLockoutRemainingSec(): Int {
        val until = prefs.getLong(KEY_LOCKOUT_UNTIL, 0L)
        val diff = until - System.currentTimeMillis()
        return if (diff > 0L) ((diff + 999L) / 1000L).toInt() else 0
    }

    private fun isTr(): Boolean = AetherTunnelState.isTurkish(appContext)

    fun setPassword(newPin: String, currentPin: String?): Pair<Boolean, String> {
        val tr = isTr()
        val trimmed = newPin.trim()
        if (trimmed.length < 4) {
            return Pair(false, if (tr) "Parola en az 4 karakter olmalıdır." else "Password must be at least 4 characters.")
        }
        synchronized(cryptoLock) {
            if (isPasswordEnabled()) {
                val (ok, msg) = verifyPasswordInternal(currentPin ?: "")
                if (!ok) return Pair(false, msg)
            } else {
                ensureDeviceDekUnlockedLocked()
            }

            val existingDek = unlockedDek?.copyOf() ?: run {
                val (freshDek, freshPriv) = initSealKeyPairLocked()
                replaceInMemoryKeysLocked(freshDek, freshPriv)
                freshDek.copyOf()
            }
            try {
                val authSalt = ByteArray(16).also { rng.nextBytes(it) }
                val authHash = hashPin(trimmed, authSalt)
                val kekSalt = ByteArray(16).also { rng.nextBytes(it) }
                val kek = derivePinKek(trimmed, kekSalt)
                val (pinIvB64, wrappedDekPinB64) = wrapBytesAesGcm(existingDek, kek)

                prefs.edit()
                    .putBoolean(KEY_PASSWORD_ENABLED, true)
                    .putString(KEY_PASSWORD_SALT, Base64.encodeToString(authSalt, Base64.NO_WRAP))
                    .putString(KEY_PASSWORD_HASH, Base64.encodeToString(authHash, Base64.NO_WRAP))
                    .putString(KEY_WRAPPED_DEK_PIN_SALT_B64, Base64.encodeToString(kekSalt, Base64.NO_WRAP))
                    .putString(KEY_WRAPPED_DEK_PIN_IV_B64, pinIvB64)
                    .putString(KEY_WRAPPED_DEK_PIN_B64, wrappedDekPinB64)
                    .remove(KEY_WRAPPED_DEK_DEVICE_B64)
                    .remove(KEY_WRAPPED_DEK_DEVICE_IV_B64)
                    .putInt(KEY_FAILED_ATTEMPTS, 0)
                    .putLong(KEY_LOCKOUT_UNTIL, 0L)
                    .apply()

                unlockWithDekLocked(existingDek)
                return Pair(true, if (tr) "Gizli Kasa parolası kaydedildi." else "Private Vault password saved.")
            } finally {
                existingDek.fill(0)
            }
        }
    }

    fun disablePassword(currentPin: String): Pair<Boolean, String> {
        val tr = isTr()
        synchronized(cryptoLock) {
            if (!isPasswordEnabled()) {
                return Pair(true, if (tr) "Parola koruması zaten kapalı." else "Password protection is already off.")
            }
            val (ok, msg) = verifyPasswordInternal(currentPin)
            if (!ok) return Pair(false, msg)

            val activeDek = unlockedDek?.copyOf() ?: run {
                val (freshDek, freshPriv) = initSealKeyPairLocked()
                replaceInMemoryKeysLocked(freshDek, freshPriv)
                freshDek.copyOf()
            }
            try {
                val (devIvB64, devEncB64) = wrapBytesAesGcm(activeDek, getOrCreateMasterKey())
                prefs.edit()
                    .putBoolean(KEY_PASSWORD_ENABLED, false)
                    .putBoolean(KEY_BIOMETRIC_ENABLED, false)
                    .putString(KEY_WRAPPED_DEK_DEVICE_IV_B64, devIvB64)
                    .putString(KEY_WRAPPED_DEK_DEVICE_B64, devEncB64)
                    .remove(KEY_PASSWORD_SALT)
                    .remove(KEY_PASSWORD_HASH)
                    .remove(KEY_WRAPPED_DEK_PIN_SALT_B64)
                    .remove(KEY_WRAPPED_DEK_PIN_IV_B64)
                    .remove(KEY_WRAPPED_DEK_PIN_B64)
                    .putInt(KEY_FAILED_ATTEMPTS, 0)
                    .putLong(KEY_LOCKOUT_UNTIL, 0L)
                    .apply()
                clearBiometricWrapperLocked()
                return Pair(true, if (tr) "Parola koruması kaldırıldı." else "Password protection removed.")
            } finally {
                activeDek.fill(0)
            }
        }
    }

    fun verifyPassword(pin: String): Pair<Boolean, String> {
        synchronized(cryptoLock) {
            return verifyPasswordInternal(pin)
        }
    }

    private fun verifyPasswordInternal(pin: String): Pair<Boolean, String> {
        val tr = isTr()
        if (!isPasswordEnabled()) {
            ensureDeviceDekUnlockedLocked()
            return Pair(true, if (tr) "Kasa açık." else "Vault unlocked.")
        }
        val remaining = getLockoutRemainingSec()
        if (remaining > 0) {
            return Pair(
                false,
                if (tr) "Çok fazla hatalı deneme. $remaining sn bekleyin."
                else "Too many failed attempts. Wait ${remaining}s."
            )
        }
        val saltB64 = prefs.getString(KEY_PASSWORD_SALT, null)
        val hashB64 = prefs.getString(KEY_PASSWORD_HASH, null)
        if (saltB64.isNullOrBlank() || hashB64.isNullOrBlank()) {
            return Pair(false, if (tr) "Kasa parola kaydı bulunamadı." else "Vault password record not found.")
        }
        val trimmed = pin.trim()
        val salt = Base64.decode(saltB64, Base64.DEFAULT)
        val expected = Base64.decode(hashB64, Base64.DEFAULT)
        val candidate = hashPin(trimmed, salt)
        if (MessageDigest.isEqual(expected, candidate)) {
            val wrappedPinB64 = prefs.getString(KEY_WRAPPED_DEK_PIN_B64, null)
            val wrappedPinIvB64 = prefs.getString(KEY_WRAPPED_DEK_PIN_IV_B64, null)
            val wrappedPinSaltB64 = prefs.getString(KEY_WRAPPED_DEK_PIN_SALT_B64, null)
            if (!wrappedPinB64.isNullOrBlank() && !wrappedPinIvB64.isNullOrBlank() && !wrappedPinSaltB64.isNullOrBlank()) {
                val kekSalt = Base64.decode(wrappedPinSaltB64, Base64.DEFAULT)
                val kek = derivePinKek(trimmed, kekSalt)
                val dek = unwrapBytesAesGcm(wrappedPinB64, wrappedPinIvB64, kek)
                    ?: return Pair(
                        false,
                        if (tr) "Kasa anahtarı çözülemedi." else "Unable to unwrap vault key."
                    )
                try {
                    if (!unlockWithDekLocked(dek)) {
                        return Pair(
                            false,
                            if (tr) "Kasa özel anahtarı çözülemedi." else "Unable to unlock vault keypair."
                        )
                    }
                } finally {
                    dek.fill(0)
                }
            } else {
                // Upgrade path from legacy v1 PIN-only setup to Format v2 PIN-wrapped DEK
                val (freshDek, freshPriv) = initSealKeyPairLocked()
                try {
                    val kekSalt = ByteArray(16).also { rng.nextBytes(it) }
                    val kek = derivePinKek(trimmed, kekSalt)
                    val (pinIvB64, pinEncB64) = wrapBytesAesGcm(freshDek, kek)
                    prefs.edit()
                        .putString(KEY_WRAPPED_DEK_PIN_SALT_B64, Base64.encodeToString(kekSalt, Base64.NO_WRAP))
                        .putString(KEY_WRAPPED_DEK_PIN_IV_B64, pinIvB64)
                        .putString(KEY_WRAPPED_DEK_PIN_B64, pinEncB64)
                        .remove(KEY_WRAPPED_DEK_DEVICE_B64)
                        .remove(KEY_WRAPPED_DEK_DEVICE_IV_B64)
                        .apply()
                    replaceInMemoryKeysLocked(freshDek.copyOf(), freshPriv)
                    scheduleLegacyV1MigrationAsync()
                } finally {
                    freshDek.fill(0)
                }
            }
            prefs.edit().putInt(KEY_FAILED_ATTEMPTS, 0).putLong(KEY_LOCKOUT_UNTIL, 0L).apply()
            return Pair(true, if (tr) "Kasa açıldı." else "Vault unlocked.")
        } else {
            val attempts = prefs.getInt(KEY_FAILED_ATTEMPTS, 0) + 1
            val editor = prefs.edit().putInt(KEY_FAILED_ATTEMPTS, attempts)
            if (attempts >= 5) {
                editor.putLong(KEY_LOCKOUT_UNTIL, System.currentTimeMillis() + 30_000L)
                editor.putInt(KEY_FAILED_ATTEMPTS, 0)
                editor.apply()
                return Pair(false, if (tr) "5 hatalı deneme! 30 sn kilitlendi." else "5 failed attempts! Locked for 30s.")
            }
            editor.apply()
            return Pair(false, if (tr) "Hatalı parola (${attempts}/5)." else "Incorrect password (${attempts}/5).")
        }
    }

    private fun refreshCachedCountsLocked() {
        val raw = prefs.getString(KEY_FILES_JSON, null)
        if (raw.isNullOrBlank()) {
            cachedFileCount = 0
            cachedTotalSizeBytes = 0L
            return
        }
        var count = 0
        var total = 0L
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val encName = obj.optString("encryptedFileName", "")
                if (id.isBlank() || encName.isBlank()) continue
                if (!File(vaultDir, encName).exists()) continue
                count++
                total += obj.optLong("sizeBytes", 0L)
            }
        }
        cachedFileCount = count
        cachedTotalSizeBytes = total
    }

    fun getStatus(): Map<String, Any> {
        if (cachedFileCount < 0) {
            synchronized(metaLock) {
                if (cachedFileCount < 0) {
                    refreshCachedCountsLocked()
                }
            }
        }
        return mapOf(
            "isPasswordEnabled" to isPasswordEnabled(),
            "isBiometricEnabled" to isBiometricEnabled(),
            "autoLockSeconds" to getAutoLockSeconds(),
            "fileCount" to cachedFileCount.coerceAtLeast(0),
            "totalSizeBytes" to cachedTotalSizeBytes.coerceAtLeast(0L),
            "lockoutRemainingSec" to getLockoutRemainingSec()
        )
    }

    fun listVaultFiles(): List<Map<String, Any>> {
        synchronized(metaLock) {
            val raw = prefs.getString(KEY_FILES_JSON, null) ?: run {
                cachedFileCount = 0
                cachedTotalSizeBytes = 0L
                return emptyList()
            }
            val out = mutableListOf<Map<String, Any>>()
            var total = 0L
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "")
                    val encName = obj.optString("encryptedFileName", "")
                    if (id.isBlank() || encName.isBlank()) continue
                    if (!File(vaultDir, encName).exists()) continue
                    val sz = obj.optLong("sizeBytes", 0L)
                    total += sz
                    out.add(
                        mapOf(
                            "id" to id,
                            "fileName" to obj.optString("fileName", "dosya"),
                            "mimeType" to obj.optString("mimeType", "video/mp4"),
                            "sizeBytes" to sz,
                            "createdAtMs" to obj.optLong("createdAtMs", 0L),
                            "durationMs" to obj.optLong("durationMs", 0L)
                        )
                    )
                }
            } catch (_: Exception) {
                return emptyList()
            }
            cachedFileCount = out.size
            cachedTotalSizeBytes = total
            return out.sortedByDescending { (it["createdAtMs"] as? Number)?.toLong() ?: 0L }
        }
    }

    private fun normalizeMediaMimeType(rawMime: String?, fileName: String): String {
        val ext = fileName.substringAfterLast(".", "").lowercase()
        val inferred = when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "ts", "m2ts" -> "video/mp2t"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> ""
        }
        val clean = rawMime?.trim()?.lowercase() ?: ""
        if (clean.contains("/") && !clean.contains("*") && clean != "application/octet-stream") {
            return clean
        }
        if (inferred.isNotEmpty()) return inferred
        return "application/octet-stream"
    }

    private fun sealFekWithPublicKey(fek: ByteArray, pubKey: PublicKey): ByteArray {
        val cipher = Cipher.getInstance(RSA_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, pubKey, OAEP_PARAMS)
        return cipher.doFinal(fek)
    }

    private fun unsealFekWithPrivateKey(wrappedFek: ByteArray, privKey: PrivateKey): ByteArray {
        val cipher = Cipher.getInstance(RSA_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, privKey, OAEP_PARAMS)
        return cipher.doFinal(wrappedFek)
    }

    private fun encryptSmallBytesToFile(destFile: File, plainBytes: ByteArray) {
        val sealPub = synchronized(cryptoLock) { getSealPublicKeyLocked() }
        if (sealPub == null) {
            val key = getOrCreateMasterKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainBytes)
            DataOutputStream(BufferedOutputStream(FileOutputStream(destFile))).use { out ->
                out.writeInt(MAGIC)
                out.writeByte(FORMAT_VERSION_V1.toInt())
                out.writeByte(iv.size)
                out.write(iv)
                out.writeInt(encrypted.size)
                out.write(encrypted)
                out.flush()
            }
            return
        }

        val fek = ByteArray(DEK_BYTES).also { rng.nextBytes(it) }
        try {
            val wrappedFek = sealFekWithPublicKey(fek, sealPub)
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fek, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            val encrypted = cipher.doFinal(plainBytes)
            DataOutputStream(BufferedOutputStream(FileOutputStream(destFile))).use { out ->
                out.writeInt(MAGIC)
                out.writeByte(FORMAT_VERSION_V2.toInt())
                out.writeShort(wrappedFek.size)
                out.write(wrappedFek)
                out.writeByte(iv.size)
                out.write(iv)
                out.writeInt(encrypted.size)
                out.write(encrypted)
                out.flush()
            }
        } finally {
            fek.fill(0)
        }
    }

    private fun decryptSmallBytesFromFile(srcFile: File): ByteArray? {
        if (!srcFile.exists() || srcFile.length() <= 16L) return null
        val privKey = synchronized(cryptoLock) {
            if (isPasswordEnabled()) {
                unlockedPrivateKey
            } else {
                if (ensureDeviceDekUnlockedLocked()) unlockedPrivateKey else null
            }
        } ?: return null

        return try {
            DataInputStream(BufferedInputStream(FileInputStream(srcFile))).use { input ->
                if (input.readInt() != MAGIC) return null
                val version = input.readByte()
                when (version) {
                    FORMAT_VERSION_V1 -> {
                        val ivLen = input.readUnsignedByte()
                        if (ivLen != 12) return null
                        val iv = ByteArray(ivLen)
                        input.readFully(iv)
                        val encLen = input.readInt()
                        if (encLen <= 0 || encLen > 2 * 1024 * 1024) return null
                        val encBytes = ByteArray(encLen)
                        input.readFully(encBytes)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                        cipher.doFinal(encBytes)
                    }
                    FORMAT_VERSION_V2 -> {
                        val wrappedLen = input.readUnsignedShort()
                        if (wrappedLen <= 0 || wrappedLen > 1024) return null
                        val wrappedFek = ByteArray(wrappedLen)
                        input.readFully(wrappedFek)
                        val fek = unsealFekWithPrivateKey(wrappedFek, privKey)
                        try {
                            val ivLen = input.readUnsignedByte()
                            if (ivLen != 12) return null
                            val iv = ByteArray(ivLen)
                            input.readFully(iv)
                            val encLen = input.readInt()
                            if (encLen <= 0 || encLen > 2 * 1024 * 1024) return null
                            val encBytes = ByteArray(encLen)
                            input.readFully(encBytes)
                            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                            cipher.init(
                                Cipher.DECRYPT_MODE,
                                SecretKeySpec(fek, "AES"),
                                GCMParameterSpec(GCM_TAG_BITS, iv)
                            )
                            cipher.doFinal(encBytes)
                        } finally {
                            fek.fill(0)
                        }
                    }
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractVideoThumbAndDuration(sourceFile: File, mimeType: String): Pair<ByteArray?, Long> {
        var durationMs = 0L
        var rawBitmap: Bitmap? = null
        try {
            if (mimeType.startsWith("image/")) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(sourceFile.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 720 || bounds.outHeight / sample > 720) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                rawBitmap = BitmapFactory.decodeFile(sourceFile.absolutePath, opts)
            } else {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(sourceFile.absolutePath)
                    durationMs = retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                    rawBitmap = (if (durationMs > 2500L) {
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    } else null)
                        ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: retriever.getFrameAtTime(-1L)
                        ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            runCatching { retriever.getFrameAtIndex(15) }.getOrNull()
                                ?: runCatching { retriever.getFrameAtIndex(0) }.getOrNull()
                        } else null
                } finally {
                    try {
                        retriever.release()
                    } catch (_: Exception) {
                    }
                }
                if (rawBitmap == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    rawBitmap = runCatching {
                        ThumbnailUtils.createVideoThumbnail(sourceFile, Size(360, 202), null)
                    }.getOrNull()
                }
            }

            val bmp = rawBitmap ?: return Pair(null, durationMs)
            val targetW = bmp.width.coerceAtMost(360).coerceAtLeast(1)
            val targetH = ((bmp.height.toFloat() * targetW) / bmp.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            val scaled = if (bmp.width > 360) Bitmap.createScaledBitmap(bmp, targetW, targetH, true) else bmp
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 78, baos)
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            return Pair(baos.toByteArray(), durationMs)
        } catch (_: Exception) {
            try {
                rawBitmap?.recycle()
            } catch (_: Exception) {
            }
            return Pair(null, durationMs)
        }
    }

    private fun isValidVaultId(id: String): Boolean =
        id.matches(Regex("^[a-fA-F0-9]{8,32}$"))

    private fun isAllowedScopedPublicPath(rawPath: String): Boolean {
        return try {
            val baseDir = File(
                appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "Aether"
            ).canonicalPath + File.separator
            File(rawPath).canonicalPath.startsWith(baseDir)
        } catch (_: Exception) {
            false
        }
    }

    fun getVaultThumbnailData(id: String): Pair<String?, Long> {
        if (!isValidVaultId(id)) return Pair(null, 0L)
        val meta = synchronized(metaLock) { findRawRecordById(id) } ?: return Pair(null, 0L)
        val cachedDur = meta.optLong("durationMs", 0L)
        val thumbFile = File(vaultDir, "av_${id}.thumb")
        if (thumbFile.exists()) {
            val decrypted = decryptSmallBytesFromFile(thumbFile)
            if (decrypted != null && decrypted.isNotEmpty()) {
                return Pair(Base64.encodeToString(decrypted, Base64.NO_WRAP), cachedDur)
            }
        }

        // Lazy migration for vault items saved before thumbnail generation existed
        val rawName = meta.optString("fileName", "video.mp4")
        val mime = normalizeMediaMimeType(meta.optString("mimeType", "video/mp4"), rawName)
        val ext = rawName.substringAfterLast('.', "mp4").lowercase().replace(Regex("[^a-z0-9]"), "").ifBlank { "mp4" }
        val tempFile = File(stagingCacheDir, "thumb_tmp_${id}_${System.currentTimeMillis()}.$ext")
        return try {
            FileOutputStream(tempFile).use { out ->
                decryptVaultFileToStream(id, out)
            }
            val (thumbBytes, dur) = extractVideoThumbAndDuration(tempFile, mime)
            if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                try {
                    encryptSmallBytesToFile(thumbFile, thumbBytes)
                } catch (_: Exception) {
                }
            }
            if (dur > 0L && dur != cachedDur) {
                synchronized(metaLock) {
                    val raw = prefs.getString(KEY_FILES_JSON, "[]") ?: "[]"
                    runCatching {
                        val arr = JSONArray(raw)
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            if (obj.optString("id") == id) {
                                obj.put("durationMs", dur)
                                break
                            }
                        }
                        prefs.edit().putString(KEY_FILES_JSON, arr.toString()).apply()
                    }
                }
            }
            val b64 = thumbBytes?.takeIf { it.isNotEmpty() }?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
            Pair(b64, if (dur > 0L) dur else cachedDur)
        } catch (_: Exception) {
            Pair(null, cachedDur)
        } finally {
            tempFile.delete()
        }
    }

    fun encryptFileIntoVault(
        sourceFile: File,
        displayFileName: String,
        mimeType: String
    ): Map<String, Any> {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            throw IllegalStateException("Şifrelenecek geçerli dosya bulunamadı.")
        }
        val safeMime = normalizeMediaMimeType(mimeType, displayFileName)
        val sealPub = synchronized(cryptoLock) { getSealPublicKeyLocked() }
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        val encName = "av_${id}.enc"
        val destFile = File(vaultDir, encName)

        try {
            BufferedInputStream(FileInputStream(sourceFile), CHUNK_SIZE).use { input ->
                if (sealPub != null) {
                    writeEncryptedV2Stream(input, destFile, sealPub)
                } else {
                    writeEncryptedV1FallbackStream(input, destFile)
                }
            }

            val (thumbBytes, durationMs) = extractVideoThumbAndDuration(sourceFile, safeMime)
            if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                runCatching {
                    encryptSmallBytesToFile(File(vaultDir, "av_${id}.thumb"), thumbBytes)
                }
            }

            val record = JSONObject().apply {
                put("id", id)
                put("fileName", displayFileName)
                put("mimeType", safeMime)
                put("sizeBytes", sourceFile.length())
                put("createdAtMs", System.currentTimeMillis())
                put("durationMs", durationMs)
                put("encryptedFileName", encName)
            }

            synchronized(metaLock) {
                val arr = JSONArray(prefs.getString(KEY_FILES_JSON, "[]") ?: "[]")
                arr.put(record)
                prefs.edit().putString(KEY_FILES_JSON, arr.toString()).apply()
                refreshCachedCountsLocked()
            }

            return mapOf(
                "id" to id,
                "fileName" to displayFileName,
                "mimeType" to safeMime,
                "sizeBytes" to sourceFile.length(),
                "createdAtMs" to record.optLong("createdAtMs"),
                "durationMs" to durationMs
            )
        } catch (e: Exception) {
            destFile.delete()
            File(vaultDir, "av_${id}.thumb").delete()
            throw e
        }
    }

    private fun writeEncryptedV2Stream(input: BufferedInputStream, destFile: File, sealPub: PublicKey) {
        val fek = ByteArray(DEK_BYTES).also { rng.nextBytes(it) }
        try {
            val wrappedFek = sealFekWithPublicKey(fek, sealPub)
            val fekSpec = SecretKeySpec(fek, "AES")
            DataOutputStream(BufferedOutputStream(FileOutputStream(destFile), CHUNK_SIZE)).use { out ->
                out.writeInt(MAGIC)
                out.writeByte(FORMAT_VERSION_V2.toInt())
                out.writeInt(CHUNK_SIZE)
                out.writeShort(wrappedFek.size)
                out.write(wrappedFek)

                val buffer = ByteArray(CHUNK_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val iv = ByteArray(12).also { rng.nextBytes(it) }
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, fekSpec, GCMParameterSpec(GCM_TAG_BITS, iv))
                    val encrypted = cipher.doFinal(buffer, 0, read)
                    out.write(iv)
                    out.writeInt(encrypted.size)
                    out.write(encrypted)
                }
                out.flush()
            }
        } finally {
            fek.fill(0)
        }
    }

    private fun writeEncryptedV1FallbackStream(input: BufferedInputStream, destFile: File) {
        val key = getOrCreateMasterKey()
        DataOutputStream(BufferedOutputStream(FileOutputStream(destFile), CHUNK_SIZE)).use { out ->
            out.writeInt(MAGIC)
            out.writeByte(FORMAT_VERSION_V1.toInt())
            out.writeInt(CHUNK_SIZE)

            val buffer = ByteArray(CHUNK_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key)
                val iv = cipher.iv
                val encrypted = cipher.doFinal(buffer, 0, read)
                if (iv.size != 12) {
                    throw IllegalStateException("Beklenmeyen GCM IV uzunluğu.")
                }
                out.write(iv)
                out.writeInt(encrypted.size)
                out.write(encrypted)
            }
            out.flush()
        }
    }

    private fun decryptVaultFileToStream(id: String, output: OutputStream) {
        if (!isValidVaultId(id)) throw IllegalStateException("Geçersiz kasa kimliği.")
        val privKey = synchronized(cryptoLock) {
            if (isPasswordEnabled()) {
                unlockedPrivateKey ?: throw SecurityException("Kasa kilitli.")
            } else {
                if (!ensureDeviceDekUnlockedLocked()) throw SecurityException("Kasa anahtarı hazır değil.")
                unlockedPrivateKey ?: throw SecurityException("Kasa anahtarı kilitli.")
            }
        }
        val encName = synchronized(metaLock) {
            findRawRecordById(id)?.optString("encryptedFileName", "") ?: ""
        }
        if (encName.isBlank()) throw IllegalStateException("Kasa kaydı bulunamadı.")
        val encFile = File(vaultDir, encName)
        if (!encFile.exists()) throw IllegalStateException("Şifreli kasa dosyası mevcut değil.")

        decryptRawFileToStream(encFile, privKey, output)
    }

    private fun decryptRawFileToStream(encFile: File, privKey: PrivateKey, output: OutputStream) {
        DataInputStream(BufferedInputStream(FileInputStream(encFile), CHUNK_SIZE)).use { input ->
            val magic = input.readInt()
            if (magic != MAGIC) throw IllegalStateException("Geçersiz kasa dosya başlığı.")
            val version = input.readByte()
            val chunkSize = input.readInt()
            if (chunkSize <= 0 || chunkSize > 4 * 1024 * 1024) {
                throw IllegalStateException("Geçersiz parça boyutu.")
            }

            var fekToWipe: ByteArray? = null
            val decryptKey: SecretKey = when (version) {
                FORMAT_VERSION_V1 -> getOrCreateMasterKey()
                FORMAT_VERSION_V2 -> {
                    val wrappedLen = input.readUnsignedShort()
                    if (wrappedLen <= 0 || wrappedLen > 1024) {
                        throw IllegalStateException("Geçersiz sarmalanmış anahtar.")
                    }
                    val wrappedFek = ByteArray(wrappedLen)
                    input.readFully(wrappedFek)
                    val fek = unsealFekWithPrivateKey(wrappedFek, privKey)
                    fekToWipe = fek
                    SecretKeySpec(fek, "AES")
                }
                else -> throw IllegalStateException("Desteklenmeyen kasa sürümü.")
            }

            try {
                while (true) {
                    val iv = ByteArray(12)
                    val first = input.read()
                    if (first == -1) break
                    iv[0] = first.toByte()
                    input.readFully(iv, 1, 11)
                    val encLen = input.readInt()
                    if (encLen <= 0 || encLen > chunkSize + 256) {
                        throw EOFException("Bozuk şifreli blok.")
                    }
                    val encBytes = ByteArray(encLen)
                    input.readFully(encBytes)

                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, decryptKey, GCMParameterSpec(GCM_TAG_BITS, iv))
                    val plain = cipher.doFinal(encBytes)
                    output.write(plain)
                }
                output.flush()
            } finally {
                fekToWipe?.fill(0)
            }
        }
    }

    private fun readVaultFormatVersion(file: File): Byte? {
        if (!file.exists() || file.length() < 5L) return null
        return try {
            DataInputStream(FileInputStream(file)).use { input ->
                if (input.readInt() != MAGIC) null else input.readByte()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun scheduleLegacyV1MigrationAsync() {
        if (prefs.getBoolean(KEY_V2_MIGRATION_DONE, false)) return
        if (!migrationRunning.compareAndSet(false, true)) return
        migrationExecutor.execute {
            try {
                runLegacyV1MigrationBackground()
            } catch (_: Exception) {
            } finally {
                migrationRunning.set(false)
            }
        }
    }

    private fun runLegacyV1MigrationBackground() {
        if (prefs.getBoolean(KEY_V2_MIGRATION_DONE, false)) return
        val sealPub = synchronized(cryptoLock) {
            if (isPasswordEnabled() && unlockedPrivateKey == null) return
            getSealPublicKeyLocked()
        } ?: return

        val recordsSnapshot = synchronized(metaLock) {
            val raw = prefs.getString(KEY_FILES_JSON, "[]") ?: "[]"
            val items = mutableListOf<Pair<String, String>>()
            val valid = runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    items.add(Pair(obj.optString("id", ""), obj.optString("encryptedFileName", "")))
                }
            }.isSuccess
            if (!valid) null else items
        } ?: run {
            prefs.edit().putBoolean(KEY_V2_MIGRATION_DONE, true).apply()
            return
        }

        var allSucceeded = true
        for ((id, encName) in recordsSnapshot) {
            if (isPasswordEnabled() && unlockedPrivateKey == null) {
                allSucceeded = false
                break
            }
            if (encName.isNotBlank()) {
                val encFile = File(vaultDir, encName)
                if (encFile.exists() && readVaultFormatVersion(encFile) == FORMAT_VERSION_V1) {
                    val tempOut = File(vaultDir, "${encName}.v2tmp")
                    val migrated = runCatching {
                        migrateSingleV1MediaToV2(encFile, tempOut, sealPub)
                    }.getOrElse { false }
                    if (!migrated) {
                        tempOut.delete()
                        allSucceeded = false
                    }
                }
            }
            if (id.isNotBlank()) {
                val thumbFile = File(vaultDir, "av_${id}.thumb")
                if (thumbFile.exists() && readVaultFormatVersion(thumbFile) == FORMAT_VERSION_V1) {
                    val thumbTmp = File(vaultDir, "av_${id}.thumb.v2tmp")
                    val migratedThumb = runCatching {
                        val plain = decryptSmallBytesFromFile(thumbFile) ?: return@runCatching false
                        encryptSmallBytesToFile(thumbTmp, plain)
                        thumbFile.delete() && thumbTmp.renameTo(thumbFile)
                    }.getOrElse { false }
                    if (!migratedThumb) {
                        thumbTmp.delete()
                        allSucceeded = false
                    }
                }
            }
        }
        if (allSucceeded) {
            prefs.edit().putBoolean(KEY_V2_MIGRATION_DONE, true).apply()
        }
    }

    private fun migrateSingleV1MediaToV2(
        encFile: File,
        tempOut: File,
        sealPub: PublicKey
    ): Boolean {
        val fek = ByteArray(DEK_BYTES).also { rng.nextBytes(it) }
        try {
            val wrappedFek = sealFekWithPublicKey(fek, sealPub)
            val fekSpec = SecretKeySpec(fek, "AES")
            val masterKey = getOrCreateMasterKey()
            DataInputStream(BufferedInputStream(FileInputStream(encFile), CHUNK_SIZE)).use { input ->
                if (input.readInt() != MAGIC) return false
                if (input.readByte() != FORMAT_VERSION_V1) return false
                val chunkSize = input.readInt()
                if (chunkSize <= 0 || chunkSize > 4 * 1024 * 1024) return false

                DataOutputStream(BufferedOutputStream(FileOutputStream(tempOut), CHUNK_SIZE)).use { out ->
                    out.writeInt(MAGIC)
                    out.writeByte(FORMAT_VERSION_V2.toInt())
                    out.writeInt(chunkSize)
                    out.writeShort(wrappedFek.size)
                    out.write(wrappedFek)

                    while (true) {
                        val ivIn = ByteArray(12)
                        val first = input.read()
                        if (first == -1) break
                        ivIn[0] = first.toByte()
                        input.readFully(ivIn, 1, 11)
                        val encLen = input.readInt()
                        if (encLen <= 0 || encLen > chunkSize + 256) {
                            throw EOFException("Bozuk v1 blok.")
                        }
                        val encIn = ByteArray(encLen)
                        input.readFully(encIn)

                        val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
                        decCipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_BITS, ivIn))
                        val plain = decCipher.doFinal(encIn)

                        val ivOut = ByteArray(12).also { rng.nextBytes(it) }
                        val encCipher = Cipher.getInstance("AES/GCM/NoPadding")
                        encCipher.init(Cipher.ENCRYPT_MODE, fekSpec, GCMParameterSpec(GCM_TAG_BITS, ivOut))
                        val encOut = encCipher.doFinal(plain)
                        plain.fill(0)

                        out.write(ivOut)
                        out.writeInt(encOut.size)
                        out.write(encOut)
                    }
                    out.flush()
                }
            }
            if (!encFile.delete()) return false
            return tempOut.renameTo(encFile)
        } finally {
            fek.fill(0)
        }
    }

    fun decryptToPreviewFile(id: String): Pair<File, String>? {
        if (!isValidVaultId(id)) return null
        val meta = synchronized(metaLock) { findRawRecordById(id) } ?: return null
        val fileName = meta.optString("fileName", "aether_media.mp4")
        val mime = meta.optString("mimeType", "video/mp4")
        val ext = fileName.substringAfterLast(".", "mp4").lowercase().ifBlank { "mp4" }
        clearPreviewCache()
        val previewFile = File(previewCacheDir, "preview_${id}.$ext")
        try {
            FileOutputStream(previewFile).use { out ->
                decryptVaultFileToStream(id, out)
            }
            return Pair(previewFile, mime)
        } catch (_: Exception) {
            previewFile.delete()
            return null
        }
    }

    fun importSharedUriToVault(uri: Uri): Pair<Boolean, String> {
        val tr = isTr()
        if (uri.scheme?.lowercase() != "content") {
            return Pair(
                false,
                if (tr) "Yalnızca sistem paylaşım (content://) medyaları içe aktarılabilir."
                else "Only system share (content://) media can be imported."
            )
        }
        val resolver = appContext.contentResolver
        val rawMime = resolver.getType(uri)?.trim()?.lowercase() ?: ""
        var queriedName: String? = null
        var queriedSize: Long = -1L
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) queriedName = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) queriedSize = cursor.getLong(sizeIdx)
                }
            }
        }

        if (queriedSize > MAX_SHARED_IMPORT_BYTES) {
            return Pair(
                false,
                if (tr) "Paylaşılan dosya boyut sınırını (2 GB) aşıyor."
                else "Shared file exceeds size limit (2 GB)."
            )
        }

        val defaultExt = when {
            rawMime.contains("png") -> "png"
            rawMime.contains("webp") -> "webp"
            rawMime.startsWith("image/") -> "jpg"
            rawMime.contains("webm") -> "webm"
            else -> "mp4"
        }
        val rawDisplay = (queriedName?.trim()?.takeIf { it.isNotBlank() }
            ?: "shared_${System.currentTimeMillis() % 100000}.$defaultExt")
        val sanitizedDisplay = rawDisplay.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64)
            .ifBlank { "shared_${System.currentTimeMillis() % 100000}.$defaultExt" }
        val finalDisplayName = if (sanitizedDisplay.contains('.')) sanitizedDisplay else "$sanitizedDisplay.$defaultExt"
        val safeMime = normalizeMediaMimeType(rawMime, finalDisplayName)

        if (!safeMime.startsWith("image/") && !safeMime.startsWith("video/")) {
            return Pair(
                false,
                if (tr) "Gizli Kasa'ya yalnızca fotoğraf ve video aktarılabilir."
                else "Only photos and videos can be imported into Private Vault."
            )
        }

        val tempFile = File(stagingCacheDir, "share_${System.currentTimeMillis()}_${finalDisplayName.take(24)}")
        return try {
            val inputStream = resolver.openInputStream(uri)
                ?: return Pair(false, if (tr) "Paylaşılan medya okunamadı." else "Unable to read shared media.")
            var copied = 0L
            inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        copied += read
                        if (copied > MAX_SHARED_IMPORT_BYTES) {
                            throw IllegalStateException(
                                if (tr) "Dosya 2 GB sınırını aşıyor." else "File exceeds 2 GB limit."
                            )
                        }
                        output.write(buf, 0, read)
                    }
                    output.flush()
                }
            }
            if (copied <= 0L) {
                return Pair(false, if (tr) "Paylaşılan medya boş." else "Shared media is empty.")
            }
            encryptFileIntoVault(tempFile, finalDisplayName, safeMime)
            Pair(
                true,
                if (tr) "$finalDisplayName Gizli Kasa'ya şifrelenerek eklendi."
                else "$finalDisplayName encrypted and added to Private Vault."
            )
        } catch (e: Exception) {
            Pair(
                false,
                if (tr) "Kasaya aktarılamadı: ${e.localizedMessage ?: "Hata"}"
                else "Could not import to Vault: ${e.localizedMessage ?: "Error"}"
            )
        } finally {
            tempFile.delete()
        }
    }

    fun importUriToVault(uriStr: String, fileName: String, mimeType: String): Pair<Boolean, String> {
        val tr = isTr()
        val safeBase = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(24)
        val tempFile = File(stagingCacheDir, "import_${System.currentTimeMillis()}_$safeBase")
        return try {
            if (uriStr.startsWith("content://")) {
                val uri = Uri.parse(uriStr)
                val inputStream = appContext.contentResolver.openInputStream(uri)
                    ?: return Pair(false, if (tr) "Kaynak dosya okunamadı." else "Unable to read source file.")
                inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output, 32 * 1024)
                    }
                }
                encryptFileIntoVault(tempFile, fileName, mimeType)
                try {
                    appContext.contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                Pair(
                    true,
                    if (tr) "$fileName Gizli Kasa'ya taşındı ve galeriden gizlendi."
                    else "$fileName moved to Private Vault and hidden from gallery."
                )
            } else {
                if (!isAllowedScopedPublicPath(uriStr)) {
                    return Pair(
                        false,
                        if (tr) "Güvenlik politikası: Yalnızca indirilen medya içe aktarılabilir."
                        else "Security policy: Only downloaded media can be imported."
                    )
                }
                val srcFile = File(uriStr)
                if (!srcFile.exists()) return Pair(false, if (tr) "Dosya bulunamadı." else "File not found.")
                encryptFileIntoVault(srcFile, fileName, mimeType)
                srcFile.delete()
                Pair(
                    true,
                    if (tr) "$fileName Gizli Kasa'ya taşındı."
                    else "$fileName moved to Private Vault."
                )
            }
        } catch (e: Exception) {
            Pair(
                false,
                if (tr) "Kasaya aktarılamadı: ${e.localizedMessage ?: "Bilinmeyen hata"}"
                else "Could not move to Vault: ${e.localizedMessage ?: "Unknown error"}"
            )
        } finally {
            tempFile.delete()
        }
    }

    fun exportVaultFileToPublicDownloads(id: String): Pair<Boolean, String> {
        val tr = isTr()
        if (!isValidVaultId(id)) return Pair(false, if (tr) "Geçersiz kasa kimliği." else "Invalid vault ID.")
        val meta = synchronized(metaLock) { findRawRecordById(id) }
            ?: return Pair(false, if (tr) "Kasa dosyası bulunamadı." else "Vault file not found.")
        val rawName = meta.optString("fileName", "aether_export.mp4").ifBlank { "aether_export.mp4" }
        val safeMime = normalizeMediaMimeType(meta.optString("mimeType", "video/mp4"), rawName)
        var finalDisplayName = rawName

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = appContext.contentResolver
                val makeValues = { targetName: String ->
                    ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, targetName)
                        put(MediaStore.Downloads.MIME_TYPE, safeMime)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Aether")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                }
                var itemUri = runCatching {
                    resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, makeValues(finalDisplayName))
                }.getOrNull()
                if (itemUri == null) {
                    val base = rawName.substringBeforeLast(".", rawName)
                    val ext = rawName.substringAfterLast(".", "")
                    val suffix = System.currentTimeMillis() % 10000
                    finalDisplayName = if (ext.isNotEmpty() && base != rawName) "${base}_${suffix}.$ext" else "${rawName}_$suffix"
                    itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, makeValues(finalDisplayName))
                }
                if (itemUri == null) {
                    return Pair(false, if (tr) "Downloads klasörüne yazılamadı." else "Could not write to Downloads folder.")
                }
                try {
                    val outStream = resolver.openOutputStream(itemUri)
                        ?: throw IllegalStateException(if (tr) "Çıktı akışı açılamadı." else "Could not open output stream.")
                    outStream.use { out ->
                        decryptVaultFileToStream(id, out)
                    }
                    resolver.update(
                        itemUri,
                        ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                        null,
                        null
                    )
                } catch (e: Exception) {
                    runCatching { resolver.delete(itemUri, null, null) }
                    throw e
                }
            } else {
                val scopedDir = File(
                    appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                    "Aether"
                )
                if (!scopedDir.exists()) scopedDir.mkdirs()
                var outFile = File(scopedDir, finalDisplayName)
                if (outFile.exists()) {
                    val base = rawName.substringBeforeLast(".", rawName)
                    val ext = rawName.substringAfterLast(".", "")
                    val suffix = System.currentTimeMillis() % 10000
                    finalDisplayName = if (ext.isNotEmpty() && base != rawName) "${base}_${suffix}.$ext" else "${rawName}_$suffix"
                    outFile = File(scopedDir, finalDisplayName)
                }
                FileOutputStream(outFile).use { out ->
                    decryptVaultFileToStream(id, out)
                }
                if (!outFile.exists() || outFile.length() <= 0L) {
                    throw IllegalStateException(if (tr) "Çıkarılan dosya boş oluştu." else "Exported file was empty.")
                }
            }
            // Only remove from encrypted vault after public file write is committed
            deleteVaultFile(id)
            Pair(
                true,
                if (tr) "$finalDisplayName Normal klasöre taşındı."
                else "$finalDisplayName moved to Normal folder."
            )
        } catch (e: Exception) {
            Pair(
                false,
                if (tr) "Normal'e çıkarılamadı: ${e.localizedMessage ?: "Hata"}"
                else "Could not move to Normal: ${e.localizedMessage ?: "Error"}"
            )
        }
    }

    fun deleteVaultFile(id: String): Boolean {
        if (!isValidVaultId(id)) return false
        synchronized(metaLock) {
            val raw = prefs.getString(KEY_FILES_JSON, "[]") ?: "[]"
            val arr = try {
                JSONArray(raw)
            } catch (_: Exception) {
                return false
            }
            val newArr = JSONArray()
            var removed = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") == id) {
                    val encName = obj.optString("encryptedFileName", "")
                    if (encName.isNotBlank()) {
                        File(vaultDir, encName).delete()
                    }
                    File(vaultDir, "av_${id}.thumb").delete()
                    removed = true
                } else {
                    newArr.put(obj)
                }
            }
            if (removed) {
                prefs.edit().putString(KEY_FILES_JSON, newArr.toString()).apply()
                refreshCachedCountsLocked()
            }
            return removed
        }
    }

    private fun clearCacheSubdir(subdirName: String) {
        try {
            val dir = File(appContext.cacheDir, subdirName)
            if (!dir.exists()) return
            dir.listFiles()?.forEach { file ->
                if (file.name != ".nomedia") {
                    file.deleteRecursively()
                }
            }
        } catch (_: Exception) {
        }
    }

    fun clearPreviewCache() = clearCacheSubdir("vault_preview")

    fun clearStagingCache() = clearCacheSubdir("vault_staging")

    fun clearWebViewDownloadCache() = clearCacheSubdir("wv_downloads")

    fun clearAllTempCaches() {
        clearPreviewCache()
        clearStagingCache()
        clearWebViewDownloadCache()
    }

    private fun findRawRecordById(id: String): JSONObject? {
        val raw = prefs.getString(KEY_FILES_JSON, null) ?: return null
        return try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") == id) return obj
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
