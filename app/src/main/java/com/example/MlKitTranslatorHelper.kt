package com.example

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class TranslationLangOption(
    val code: String,
    val label: String
)

/**
 * On-device ML Kit Translation engine.
 * Downloads the selected language pack once (works on Wi-Fi or mobile data),
 * then translates hundreds of app strings 100% offline.
 */
object MlKitTranslatorHelper {

    val SUPPORTED_LANGUAGES: List<TranslationLangOption> = listOf(
        TranslationLangOption(TranslateLanguage.BENGALI, "Bengali (বাংলা)"),
        TranslationLangOption(TranslateLanguage.HINDI, "Hindi (हिन्दी)"),
        TranslationLangOption(TranslateLanguage.SPANISH, "Spanish (Español)"),
        TranslationLangOption(TranslateLanguage.ARABIC, "Arabic (العربية)"),
        TranslationLangOption(TranslateLanguage.URDU, "Urdu (اردو)"),
        TranslationLangOption(TranslateLanguage.FRENCH, "French (Français)"),
        TranslationLangOption(TranslateLanguage.GERMAN, "German (Deutsch)"),
        TranslationLangOption(TranslateLanguage.PORTUGUESE, "Portuguese (Português)"),
        TranslationLangOption(TranslateLanguage.RUSSIAN, "Russian (Русский)"),
        TranslationLangOption(TranslateLanguage.INDONESIAN, "Indonesian (Bahasa)"),
        TranslationLangOption(TranslateLanguage.TURKISH, "Turkish (Türkçe)"),
        TranslationLangOption(TranslateLanguage.CHINESE, "Chinese (中文)"),
        TranslationLangOption(TranslateLanguage.JAPANESE, "Japanese (日本語)"),
        TranslationLangOption(TranslateLanguage.KOREAN, "Korean (한국어)"),
        TranslationLangOption(TranslateLanguage.VIETNAMESE, "Vietnamese (Tiếng Việt)"),
        TranslationLangOption(TranslateLanguage.THAI, "Thai (ไทย)"),
        TranslationLangOption(TranslateLanguage.ITALIAN, "Italian (Italiano)"),
        TranslationLangOption(TranslateLanguage.POLISH, "Polish (Polski)"),
        TranslationLangOption(TranslateLanguage.DUTCH, "Dutch (Nederlands)"),
        TranslationLangOption(TranslateLanguage.PERSIAN, "Persian (فارسی)"),
        TranslationLangOption(TranslateLanguage.MALAY, "Malay (Bahasa Melayu)")
    )

    private val PLACEHOLDER_REGEX = Regex("""%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z%]""")

    fun isLikelyTranslatableXmlString(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 2) return false
        if (trimmed.startsWith("res/") || trimmed.startsWith("http://") || trimmed.startsWith("https://")) return false
        if (trimmed.startsWith("@") || trimmed.startsWith("?")) return false
        if (trimmed.matches(Regex("""^#[0-9a-fA-F]{3,8}$"""))) return false
        return trimmed.any { it.isLetter() }
    }

    fun isLikelyTranslatableDexString(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 2 || trimmed.length > 240) return false
        if (trimmed.startsWith("L") && trimmed.endsWith(";") && trimmed.contains('/')) return false
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("content://")) return false
        if (trimmed.startsWith("android.") || trimmed.startsWith("androidx.") || trimmed.startsWith("java.") || trimmed.startsWith("com.")) return false
        if (trimmed.contains('/') && !trimmed.contains(' ')) return false
        if (trimmed.contains('_') && !trimmed.contains(' ')) return false
        if (!trimmed.any { it.isLetter() }) return false
        // Skip bare camelCase/lowercase identifiers without spaces if long
        if (!trimmed.contains(' ') && trimmed.length > 18) return false
        return true
    }

    suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { exc ->
            if (cont.isActive) cont.resumeWithException(exc)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }

    fun createClient(targetLangCode: String): Translator {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(targetLangCode)
            .build()
        return Translation.getClient(options)
    }

    suspend fun ensureModelDownloaded(translator: Translator) {
        val conditions = DownloadConditions.Builder().build()
        translator.downloadModelIfNeeded(conditions).awaitTask()
    }

    /**
     * Translates a single string while protecting Android printf format specifiers (%1$s, %d, etc.)
     * so rebuilt APK resources remain crash-free.
     */
    suspend fun translatePreservingPlaceholders(
        translator: Translator,
        input: String
    ): String {
        val placeholders = mutableListOf<String>()
        val masked = PLACEHOLDER_REGEX.replace(input) { match ->
            val token = "ZXPH${placeholders.size}XZ"
            placeholders.add(match.value)
            token
        }
        val translated = try {
            translator.translate(masked).awaitTask()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return input
        }
        var restored = translated
        placeholders.forEachIndexed { idx, originalToken ->
            restored = restored.replace("ZXPH${idx}XZ", originalToken, ignoreCase = true)
            restored = restored.replace("ZXPH $idx XZ", originalToken, ignoreCase = true)
        }
        return restored
    }
}
