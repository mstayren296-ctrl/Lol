package com.example

import android.content.Context
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

/**
 * Manages persisted user preferences for Theme Mode (System / Light / AMOLED Dark)
 * and Custom Keystore signing settings stored safely in app-private storage.
 */
object AppPrefs {
    private const val PREFS_NAME = "apk_extractor_prefs"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_USE_CUSTOM_KEYSTORE = "use_custom_keystore"
    private const val KEY_CUSTOM_KS_PATH = "custom_ks_path"
    private const val KEY_CUSTOM_KS_ALIAS = "custom_ks_alias"
    private const val KEY_CUSTOM_KS_STORE_PASS = "custom_ks_store_pass"
    private const val KEY_CUSTOM_KS_KEY_PASS = "custom_ks_key_pass"
    private const val KEY_CUSTOM_KS_DISPLAY_NAME = "custom_ks_display_name"

    const val THEME_SYSTEM = 0
    const val THEME_LIGHT = 1
    const val THEME_AMOLED_DARK = 2

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getThemeMode(context: Context): Int =
        prefs(context).getInt(KEY_THEME_MODE, THEME_SYSTEM)

    fun setThemeMode(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_THEME_MODE, mode).apply()
        applyThemeMode(mode)
    }

    fun applySavedTheme(context: Context) {
        applyThemeMode(getThemeMode(context))
    }

    private fun applyThemeMode(mode: Int) {
        val nightMode = when (mode) {
            THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            THEME_AMOLED_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }

    fun isUsingCustomKeystore(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USE_CUSTOM_KEYSTORE, false) &&
            !getCustomKeystorePath(context).isNullOrBlank()

    fun getCustomKeystorePath(context: Context): String? =
        prefs(context).getString(KEY_CUSTOM_KS_PATH, null)

    fun getCustomKeystoreAlias(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_KS_ALIAS, "").orEmpty()

    fun getCustomKeystoreStorePass(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_KS_STORE_PASS, "").orEmpty()

    fun getCustomKeystoreKeyPass(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_KS_KEY_PASS, "").orEmpty()

    fun getCustomKeystoreDisplayName(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_KS_DISPLAY_NAME, "Custom Keystore").orEmpty()

    fun importAndValidateKeystore(
        context: Context,
        sourceUri: Uri,
        displayName: String,
        alias: String,
        storePassword: String,
        keyPassword: String
    ): Result<Unit> = runCatching {
        val signingDir = File(context.filesDir, "signing").apply { mkdirs() }
        val destFile = File(signingDir, "custom_user_keystore.ks")

        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(destFile).use { output ->
                input.copyTo(output)
            }
        } ?: error("Cannot read selected keystore file.")

        // Validate loading keystore (supports JKS and PKCS12)
        val loaded = tryLoadKeystore(destFile, alias, storePassword, keyPassword)
        if (loaded == null) {
            destFile.delete()
            error("Invalid keystore file, alias, or password.")
        }

        prefs(context).edit()
            .putBoolean(KEY_USE_CUSTOM_KEYSTORE, true)
            .putString(KEY_CUSTOM_KS_PATH, destFile.absolutePath)
            .putString(KEY_CUSTOM_KS_DISPLAY_NAME, displayName)
            .putString(KEY_CUSTOM_KS_ALIAS, alias)
            .putString(KEY_CUSTOM_KS_STORE_PASS, storePassword)
            .putString(KEY_CUSTOM_KS_KEY_PASS, keyPassword)
            .apply()
    }

    fun clearCustomKeystore(context: Context) {
        getCustomKeystorePath(context)?.let { File(it).delete() }
        prefs(context).edit()
            .putBoolean(KEY_USE_CUSTOM_KEYSTORE, false)
            .remove(KEY_CUSTOM_KS_PATH)
            .remove(KEY_CUSTOM_KS_DISPLAY_NAME)
            .remove(KEY_CUSTOM_KS_ALIAS)
            .remove(KEY_CUSTOM_KS_STORE_PASS)
            .remove(KEY_CUSTOM_KS_KEY_PASS)
            .apply()
    }

    fun loadCustomSigningIdentity(context: Context): Pair<PrivateKey, X509Certificate>? {
        if (!isUsingCustomKeystore(context)) return null
        val path = getCustomKeystorePath(context) ?: return null
        val file = File(path)
        if (!file.exists()) return null
        return tryLoadKeystore(
            file,
            getCustomKeystoreAlias(context),
            getCustomKeystoreStorePass(context),
            getCustomKeystoreKeyPass(context)
        )
    }

    private fun tryLoadKeystore(
        file: File,
        alias: String,
        storePass: String,
        keyPass: String
    ): Pair<PrivateKey, X509Certificate>? {
        val types = listOf("PKCS12", "JKS", KeyStore.getDefaultType()).distinct()
        val sChars = storePass.toCharArray()
        val kChars = keyPass.ifEmpty { storePass }.toCharArray()

        for (type in types) {
            try {
                val ks = KeyStore.getInstance(type)
                FileInputStream(file).use { ks.load(it, sChars) }
                val targetAlias = alias.ifBlank {
                    val aliases = ks.aliases()
                    if (aliases.hasMoreElements()) aliases.nextElement() else ""
                }
                if (targetAlias.isBlank()) continue
                val key = ks.getKey(targetAlias, kChars) as? PrivateKey ?: continue
                val cert = ks.getCertificate(targetAlias) as? X509Certificate ?: continue
                return key to cert
            } catch (_: Exception) {
                // Try next keystore format
            }
        }
        return null
    }

    fun getNextCloneNumber(context: Context, originalPackage: String, increment: Boolean): Int {
        val key = "clone_counter_${originalPackage.ifBlank { "default" }}"
        val current = prefs(context).getInt(key, 1)
        return if (increment) {
            val next = current + 1
            prefs(context).edit().putInt(key, next).apply()
            next
        } else {
            current
        }
    }
}
