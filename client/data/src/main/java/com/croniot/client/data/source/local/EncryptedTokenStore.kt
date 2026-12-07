package com.croniot.client.data.source.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.croniot.client.domain.models.auth.AuthTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore

class EncryptedTokenStore(context: Context) : TokenStore {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences by lazy {
        try {
            openEncryptedPrefs()
        } catch (e: GeneralSecurityException) {
            // The file is there but the Keystore master key no longer matches it
            // (restored backup, reinstall, changed signature, wiped Keystore):
            // AEADBadTagException. The tokens are unrecoverable, so drop them and
            // start empty: the user logs in again instead of the app crashing on
            // every launch.
            Log.w(TAG, "Token store unreadable, resetting it", e)
            resetStore()
            openEncryptedPrefs()
        } catch (e: IOException) {
            Log.w(TAG, "Token store unreadable, resetting it", e)
            resetStore()
            openEncryptedPrefs()
        }
    }

    private fun openEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    // Deletes the encrypted file (it also holds the Tink keysets) and the master
    // key, so the next openEncryptedPrefs() creates both from scratch.
    private fun resetStore() {
        appContext.deleteSharedPreferences(PREFS_FILE)
        try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "Could not delete the master key", e)
        } catch (e: IOException) {
            Log.w(TAG, "Could not delete the master key", e)
        }
    }

    override suspend fun saveTokens(tokens: AuthTokens) = withContext(Dispatchers.IO) {
        prefs.edit()
            .putString(KEY_ACCESS, tokens.accessToken)
            .putString(KEY_REFRESH, tokens.refreshToken)
            .putLong(KEY_EXPIRES_AT, tokens.expiresAtEpochSeconds)
            .apply()
    }

    override suspend fun getTokens(): AuthTokens? = withContext(Dispatchers.IO) {
        val access = prefs.getString(KEY_ACCESS, null) ?: return@withContext null
        val refresh = prefs.getString(KEY_REFRESH, null) ?: return@withContext null
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, -1L).takeIf { it >= 0 } ?: return@withContext null
        AuthTokens(
            accessToken = access,
            refreshToken = refresh,
            expiresAtEpochSeconds = expiresAt,
        )
    }

    override suspend fun clearTokens() = withContext(Dispatchers.IO) {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val TAG = "EncryptedTokenStore"
        const val PREFS_FILE = "croniot_auth_tokens"
        const val KEY_ACCESS = "access_token"
        const val KEY_REFRESH = "refresh_token"
        const val KEY_EXPIRES_AT = "expires_at_epoch_seconds"
    }
}