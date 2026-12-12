package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.bridge.BridgeRuntimeState
import com.example.bridge.LogSeverity
import java.io.File
import java.security.KeyStore

/**
 * Stores the optional device unlock PIN using Android Keystore-backed EncryptedSharedPreferences.
 * Never logs or exposes plaintext PIN strings; callers receive a CharArray that must be zeroed
 * immediately after use.
 *
 * Includes automatic self-healing recovery if the Android Keystore master key or encrypted
 * preference file becomes corrupted or mismatched after an app update/backup restore.
 */
class SecurePinStorage(context: Context) {

    private val appContext = context.applicationContext

    private fun getOrCreateEncryptedPrefs(): SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(storeLock) {
            cachedPrefs?.let { return it }
            return try {
                createEncryptedPrefs().also { cachedPrefs = it }
            } catch (_: Exception) {
                resetCorruptedStore()
                createEncryptedPrefs().also { cachedPrefs = it }
            }
        }
    }

    private fun createEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun resetCorruptedStore() {
        cachedPrefs = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                appContext.deleteSharedPreferences(PREFS_FILE_NAME)
            } else {
                appContext.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .commit()
            }
        }
        runCatching {
            val prefsFile = File(appContext.applicationInfo.dataDir, "shared_prefs/$PREFS_FILE_NAME.xml")
            if (prefsFile.exists()) {
                prefsFile.delete()
            }
        }
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            if (keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
        }
        BridgeRuntimeState.addLog(
            title = "PIN Keystore Reset",
            detail = "Rebuilt encrypted storage after Keystore mismatch; save your PIN to re-arm unlock",
            severity = LogSeverity.WARNING
        )
    }

    fun hasSavedPin(): Boolean {
        return savedPinLength() >= MIN_PIN_LENGTH
    }

    fun savedPinLength(): Int {
        return runCatching {
            val prefs = getOrCreateEncryptedPrefs()
            val storedLen = prefs.getInt(KEY_PIN_LENGTH, 0)
            if (storedLen >= MIN_PIN_LENGTH && !prefs.getString(KEY_UNLOCK_PIN, null).isNullOrEmpty()) {
                storedLen
            } else {
                0
            }
        }.getOrDefault(0)
    }

    fun savePin(pinChars: CharArray): Boolean {
        val digitsArray = pinChars.filter { it.isDigit() }.toCharArray()
        return try {
            if (digitsArray.size !in MIN_PIN_LENGTH..MAX_PIN_LENGTH) {
                false
            } else {
                writeDigitsWithRecovery(digitsArray)
            }
        } finally {
            pinChars.fill('\u0000')
            digitsArray.fill('\u0000')
        }
    }

    private fun writeDigitsWithRecovery(digits: CharArray): Boolean {
        val value = String(digits)
        val firstAttempt = runCatching {
            getOrCreateEncryptedPrefs().edit()
                .putString(KEY_UNLOCK_PIN, value)
                .putInt(KEY_PIN_LENGTH, digits.size)
                .commit()
        }.getOrDefault(false)

        if (firstAttempt) return true

        // Retry once after rebuilding Keystore + encrypted prefs file
        return synchronized(storeLock) {
            resetCorruptedStore()
            runCatching {
                createEncryptedPrefs().also { cachedPrefs = it }
                    .edit()
                    .putString(KEY_UNLOCK_PIN, value)
                    .putInt(KEY_PIN_LENGTH, digits.size)
                    .commit()
            }.getOrDefault(false)
        }
    }

    /**
     * Returns the stored PIN as a mutable CharArray so callers can zero every character
     * immediately once the unlock sequence finishes.
     */
    fun readPinChars(): CharArray? {
        return runCatching {
            val stored = getOrCreateEncryptedPrefs().getString(KEY_UNLOCK_PIN, null)
            if (stored.isNullOrEmpty()) null else stored.toCharArray()
        }.getOrNull()
    }

    fun clearPin() {
        runCatching {
            getOrCreateEncryptedPrefs().edit()
                .remove(KEY_UNLOCK_PIN)
                .remove(KEY_PIN_LENGTH)
                .commit()
        }.onFailure {
            synchronized(storeLock) {
                resetCorruptedStore()
            }
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val PREFS_FILE_NAME = "muse_bridge_encrypted_pin_prefs"
        private const val KEY_UNLOCK_PIN = "device_unlock_pin"
        private const val KEY_PIN_LENGTH = "device_unlock_pin_len"
        const val MIN_PIN_LENGTH = 4
        const val MAX_PIN_LENGTH = 16

        private val storeLock = Any()

        @Volatile
        private var cachedPrefs: SharedPreferences? = null
    }
}
