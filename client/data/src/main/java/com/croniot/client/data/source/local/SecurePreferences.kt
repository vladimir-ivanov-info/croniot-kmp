package com.croniot.client.data.source.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore

/**
 * Opens an [EncryptedSharedPreferences] file and recovers when it cannot be read.
 *
 * The file can outlive the Keystore master key that encrypted it (restored backup,
 * reinstall, changed signature, wiped Keystore). Opening it then throws
 * AEADBadTagException and, left unhandled, the app crashes on every launch. The
 * contents are unrecoverable, so the file is dropped and recreated empty.
 *
 * The master key is shared by every store, so it is only deleted as a last resort
 * (the file alone was not the problem): deleting it also invalidates the stores that
 * were still readable.
 */
internal object SecurePreferences {

    private const val TAG = "SecurePreferences"

    fun open(context: Context, fileName: String): SharedPreferences {
        val appContext = context.applicationContext
        try {
            return create(appContext, fileName)
        } catch (e: Exception) {
            if (!e.isStoreCorruption()) throw e
            Log.w(TAG, "$fileName unreadable, resetting the file", e)
        }
        appContext.deleteSharedPreferences(fileName)
        try {
            return create(appContext, fileName)
        } catch (e: Exception) {
            if (!e.isStoreCorruption()) throw e
            Log.w(TAG, "$fileName still unreadable, resetting the master key too", e)
        }
        deleteMasterKey()
        appContext.deleteSharedPreferences(fileName)
        return create(appContext, fileName)
    }

    private fun create(context: Context, fileName: String): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            fileName,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private fun deleteMasterKey() {
        try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
        } catch (e: Exception) {
            if (!e.isStoreCorruption()) throw e
            Log.w(TAG, "Could not delete the master key", e)
        }
    }

    private fun Exception.isStoreCorruption() =
        this is GeneralSecurityException || this is IOException
}
