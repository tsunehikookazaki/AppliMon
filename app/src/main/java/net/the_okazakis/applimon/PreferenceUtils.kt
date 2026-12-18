@file:Suppress("DEPRECATION")

package net.the_okazakis.applimon

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

object PreferenceUtils {
    private const val TAG = "PreferenceUtils"
    private const val PREFS_NAME = "SecurePrefs"

    fun getEncryptedPrefs(context: Context): SharedPreferences {
        return try {
            createEncryptedPrefs(context)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create EncryptedSharedPreferences, clearing corrupted file", e)
            try {
                context.deleteSharedPreferences(PREFS_NAME)
            } catch (ex: Exception) {
                Log.e(TAG, "Failed to delete SharedPreferences file", ex)
            }
            createEncryptedPrefs(context)
        }
    }

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }
}
