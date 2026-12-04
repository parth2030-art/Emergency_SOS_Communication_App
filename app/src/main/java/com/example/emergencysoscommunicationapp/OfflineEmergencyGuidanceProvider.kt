package com.example.emergencysoscommunicationapp

import android.content.Context
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

/**
 * Provides offline multilingual emergency guidance from `assets/emergency_guidance.json`.
 * Works without internet and safely falls back to English or static 112 advice if data is missing.
 */
object OfflineEmergencyGuidanceProvider {

    private const val TAG = "OfflineGuidance"
    private const val ASSET_FILE_NAME = "emergency_guidance.json"
    private const val PREFS_SETTINGS = "SOS_SETTINGS"
    private const val KEY_ASSISTANT_LANGUAGE = "assistant_language_code"
    const val LANGUAGE_AUTO = "auto"

    enum class EmergencyCategory(val id: String, val defaultLabel: String) {
        MEDICAL_EMERGENCY("medical_emergency", "Medical Emergency"),
        SEVERE_BLEEDING("severe_bleeding", "Severe Bleeding"),
        UNCONSCIOUS_PERSON("unconscious_person", "Unconscious Person"),
        FIRE_OR_SMOKE("fire_or_smoke", "Fire or Smoke"),
        ROBBERY_THEFT("robbery_theft", "Robbery / Theft"),
        BEING_CHASED_THREATENED("being_chased_threatened", "Being Chased / Threatened"),
        ROAD_ACCIDENT("road_accident", "Road Accident"),
        EARTHQUAKE_FLOOD("earthquake_flood", "Earthquake / Flood"),
        OTHER_EMERGENCY("other_emergency", "Other Emergency");

        companion object {
            fun fromIdOrNull(id: String?): EmergencyCategory? {
                val normalized = id?.trim()?.lowercase(Locale.ROOT) ?: return null
                return entries.firstOrNull { it.id == normalized }
            }
        }
    }

    data class SupportedLanguage(
        val code: String,
        val englishName: String,
        val nativeName: String,
        val isRtl: Boolean = false
    )

    data class LocalizedCategoryGuidance(
        val title: String,
        val steps: List<String>
    )

    data class GuidanceDataset(
        val categories: Map<String, Map<String, LocalizedCategoryGuidance>>
    )

    data class GuidanceResult(
        val categoryId: String,
        val requestedLanguage: String,
        val resolvedLanguage: String,
        val isFallbackToEnglish: Boolean,
        val isRtl: Boolean,
        val title: String,
        val steps: List<String>
    )

    val SUPPORTED_LANGUAGES: List<SupportedLanguage> = listOf(
        SupportedLanguage("en", "English", "English", isRtl = false),
        SupportedLanguage("hi", "Hindi", "हिन्दी", isRtl = false),
        SupportedLanguage("mr", "Marathi", "मराठी", isRtl = false),
        SupportedLanguage("gu", "Gujarati", "ગુજરાતી", isRtl = false),
        SupportedLanguage("bn", "Bengali", "বাংলা", isRtl = false),
        SupportedLanguage("ta", "Tamil", "தமிழ்", isRtl = false),
        SupportedLanguage("te", "Telugu", "తెలుగు", isRtl = false),
        SupportedLanguage("kn", "Kannada", "ಕನ್ನಡ", isRtl = false),
        SupportedLanguage("ml", "Malayalam", "മലയാളം", isRtl = false),
        SupportedLanguage("pa", "Punjabi", "ਪੰਜਾਬੀ", isRtl = false),
        SupportedLanguage("ur", "Urdu", "اردو", isRtl = true)
    )

    private val SAFE_STATIC_FALLBACK_STEPS = listOf(
        "Call 112 immediately for local emergency help.",
        "Move to a safe location if you are able to do so safely.",
        "Stay calm and wait for emergency responders."
    )

    @Volatile
    private var cachedDataset: GuidanceDataset? = null

    fun resolveDeviceLanguageCode(locale: Locale = Locale.getDefault()): String {
        val lang = locale.language.trim().lowercase(Locale.ROOT)
        return if (SUPPORTED_LANGUAGES.any { it.code == lang }) lang else "en"
    }

    fun isRtlLanguage(languageCode: String): Boolean {
        val clean = languageCode.trim().lowercase(Locale.ROOT)
        return SUPPORTED_LANGUAGES.firstOrNull { it.code == clean }?.isRtl == true
    }

    fun getSavedLanguagePreference(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .getString(KEY_ASSISTANT_LANGUAGE, LANGUAGE_AUTO)
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?: LANGUAGE_AUTO
        if (raw == LANGUAGE_AUTO) return LANGUAGE_AUTO
        return if (SUPPORTED_LANGUAGES.any { it.code == raw }) raw else LANGUAGE_AUTO
    }

    fun saveLanguagePreference(context: Context, languageCodeOrAuto: String) {
        val normalized = languageCodeOrAuto.trim().lowercase(Locale.ROOT)
        val toSave = if (normalized == LANGUAGE_AUTO || SUPPORTED_LANGUAGES.any { it.code == normalized }) {
            normalized
        } else {
            LANGUAGE_AUTO
        }
        context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ASSISTANT_LANGUAGE, toSave)
            .apply()
    }

    fun resolveEffectiveLanguage(context: Context, locale: Locale = Locale.getDefault()): String {
        val pref = getSavedLanguagePreference(context)
        return if (pref == LANGUAGE_AUTO) resolveDeviceLanguageCode(locale) else pref
    }

    fun loadFromAssets(context: Context): GuidanceDataset {
        cachedDataset?.let { return it }
        return try {
            val json = context.assets.open(ASSET_FILE_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parsed = parseGuidanceJson(json)
            if (parsed.categories.isNotEmpty()) {
                cachedDataset = parsed
            }
            parsed
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load $ASSET_FILE_NAME: ${e.message}", e)
            GuidanceDataset(emptyMap())
        }
    }

    fun parseGuidanceJson(rawJson: String): GuidanceDataset {
        if (rawJson.isBlank()) return GuidanceDataset(emptyMap())
        return try {
            val root = JsonParser.parseString(rawJson)
            if (!root.isJsonObject) return GuidanceDataset(emptyMap())
            val categoriesObj = root.asJsonObject.getAsJsonObject("categories") ?: return GuidanceDataset(emptyMap())

            val categoriesMap = LinkedHashMap<String, Map<String, LocalizedCategoryGuidance>>()
            for (catEntry in categoriesObj.entrySet()) {
                val catElement = catEntry.value
                if (!catElement.isJsonObject) continue
                val langMap = LinkedHashMap<String, LocalizedCategoryGuidance>()
                for (langEntry in catElement.asJsonObject.entrySet()) {
                    val localized = parseLocalizedEntry(langEntry.value.asJsonObjectOrNull())
                    if (localized != null) {
                        langMap[langEntry.key.trim().lowercase(Locale.ROOT)] = localized
                    }
                }
                if (langMap.isNotEmpty()) {
                    categoriesMap[catEntry.key.trim().lowercase(Locale.ROOT)] = langMap
                }
            }
            GuidanceDataset(categoriesMap)
        } catch (e: Exception) {
            GuidanceDataset(emptyMap())
        }
    }

    fun getGuidance(
        dataset: GuidanceDataset,
        categoryId: String?,
        languageCode: String?
    ): GuidanceResult {
        val resolvedCategory = EmergencyCategory.fromIdOrNull(categoryId) ?: EmergencyCategory.OTHER_EMERGENCY
        val requestedLang = languageCode?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { SUPPORTED_LANGUAGES.any { lang -> lang.code == it } }
            ?: "en"

        val langEntries = dataset.categories[resolvedCategory.id]
            ?: dataset.categories[EmergencyCategory.OTHER_EMERGENCY.id]

        val requestedEntry = langEntries?.get(requestedLang)
        if (requestedEntry != null && requestedEntry.steps.isNotEmpty()) {
            return GuidanceResult(
                categoryId = resolvedCategory.id,
                requestedLanguage = requestedLang,
                resolvedLanguage = requestedLang,
                isFallbackToEnglish = false,
                isRtl = isRtlLanguage(requestedLang),
                title = requestedEntry.title,
                steps = requestedEntry.steps
            )
        }

        val englishEntry = langEntries?.get("en")
        if (englishEntry != null && englishEntry.steps.isNotEmpty()) {
            return GuidanceResult(
                categoryId = resolvedCategory.id,
                requestedLanguage = requestedLang,
                resolvedLanguage = "en",
                isFallbackToEnglish = requestedLang != "en",
                isRtl = false,
                title = englishEntry.title,
                steps = englishEntry.steps
            )
        }

        return GuidanceResult(
            categoryId = resolvedCategory.id,
            requestedLanguage = requestedLang,
            resolvedLanguage = "en",
            isFallbackToEnglish = requestedLang != "en",
            isRtl = false,
            title = resolvedCategory.defaultLabel,
            steps = SAFE_STATIC_FALLBACK_STEPS
        )
    }

    fun getGuidance(
        context: Context,
        categoryId: String?,
        languageCode: String?
    ): GuidanceResult {
        val dataset = loadFromAssets(context)
        return getGuidance(dataset, categoryId, languageCode)
    }

    private fun com.google.gson.JsonElement.asJsonObjectOrNull(): JsonObject? {
        return if (isJsonObject) asJsonObject else null
    }

    private fun parseLocalizedEntry(obj: JsonObject?): LocalizedCategoryGuidance? {
        if (obj == null) return null
        val title = obj.get("title")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val stepsArray = obj.get("steps")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val steps = stepsArray.mapNotNull { el ->
            if (el.isJsonPrimitive) el.asString.trim().takeIf { it.isNotEmpty() } else null
        }
        if (title.isEmpty() || steps.isEmpty()) return null
        return LocalizedCategoryGuidance(title = title, steps = steps)
    }
}
