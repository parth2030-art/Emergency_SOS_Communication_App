package com.example.emergencysoscommunicationapp

import com.example.emergencysoscommunicationapp.OfflineEmergencyGuidanceProvider.EmergencyCategory
import java.util.Locale

/**
 * Offline localized prompts, button labels, and safe non-diagnostic follow-up questions
 * across all 11 configured languages with English fallback.
 */
object OfflineAssistantPrompts {

    enum class FollowUpType {
        VAGUE_CLARIFY,
        MEDICAL_OR_ACCIDENT_CHECK,
        FIRE_SAFETY_CHECK,
        THREAT_DANGER_CHECK
    }

    data class LocalizedPromptPack(
        val languageCode: String,
        val isRtl: Boolean,
        val isFallbackToEnglish: Boolean,
        val initialVoicePrompt: String,
        val unclearSpeechPrompt: String,
        val retryHintPrompt: String,
        val yesLabel: String,
        val noLabel: String,
        val skipLabel: String,
        val vagueClarifyQuestion: String,
        val medicalOrAccidentQuestion: String,
        val fireSafetyQuestion: String,
        val threatDangerQuestion: String
    )

    private val packs: Map<String, LocalizedPromptPack> = mapOf(
        "en" to LocalizedPromptPack(
            languageCode = "en",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "Please tell me what happened. Describe your emergency.",
            unclearSpeechPrompt = "I did not understand clearly. Tap Retry or choose an emergency category below. Call 112 if you need immediate help.",
            retryHintPrompt = "Speech unclear. Tap Retry or select a category below.",
            yesLabel = "Yes",
            noLabel = "No",
            skipLabel = "Skip",
            vagueClarifyQuestion = "Which situation applies right now: Medical, Accident, Fire, or Threat? Select a category above or tap Skip.",
            medicalOrAccidentQuestion = "Is anyone unconscious or bleeding heavily?",
            fireSafetyQuestion = "Are you still near the fire or smoke?",
            threatDangerQuestion = "Are you in immediate danger right now?"
        ),
        "hi" to LocalizedPromptPack(
            languageCode = "hi",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "कृपया बताएं कि क्या हुआ। अपनी आपातकालीन स्थिति का वर्णन करें।",
            unclearSpeechPrompt = "मैं स्पष्ट रूप से समझ नहीं पाया। कृपया पुनः प्रयास करें या नीचे से श्रेणी चुनें। तुरंत मदद के लिए 112 पर कॉल करें।",
            retryHintPrompt = "आवाज़ स्पष्ट नहीं थी। पुनः प्रयास करें या नीचे श्रेणी चुनें।",
            yesLabel = "हाँ",
            noLabel = "नहीं",
            skipLabel = "छोड़ें",
            vagueClarifyQuestion = "अभी कौन सी स्थिति है: चिकित्सा, दुर्घटना, आग, या खतरा? ऊपर से श्रेणी चुनें या छोड़ें।",
            medicalOrAccidentQuestion = "क्या कोई व्यक्ति बेहोश है या भारी खून बह रहा है?",
            fireSafetyQuestion = "क्या आप अभी भी आग या धुएं के पास हैं?",
            threatDangerQuestion = "क्या आप अभी तत्काल खतरे में हैं?"
        ),
        "mr" to LocalizedPromptPack(
            languageCode = "mr",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "कृपया काय झाले ते सांगा. तुमच्या आणीबाणीच्या परिस्थितीचे वर्णन करा.",
            unclearSpeechPrompt = "मला स्पष्ट समजले नाही. कृपया पुन्हा प्रयत्न करा किंवा खालील प्रकार निवडा. तात्काळ मदतीसाठी 112 वर कॉल करा.",
            retryHintPrompt = "आवाज स्पष्ट नाही. पुन्हा प्रयत्न करा किंवा प्रकार निवडा.",
            yesLabel = "होय",
            noLabel = "नाही",
            skipLabel = "वगळा",
            vagueClarifyQuestion = "सध्या कोणती परिस्थिती आहे: वैद्यकीय, अपघात, आग, की धोका? वरील प्रकार निवडा किंवा वगळा.",
            medicalOrAccidentQuestion = "कोणी बेशुद्ध आहे का किंवा जास्त रक्तस्राव होत आहे का?",
            fireSafetyQuestion = "तुम्ही अजूनही आग किंवा धुराच्या जवळ आहात का?",
            threatDangerQuestion = "तुम्ही सध्या तात्काळ धोक्यात आहात का?"
        ),
        "gu" to LocalizedPromptPack(
            languageCode = "gu",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "કૃપા કરીને શું થયું તે જણાવો. તમારી કટોકટીનું વર્ણન કરો.",
            unclearSpeechPrompt = "હું સ્પષ્ટ સમજી શક્યો નહીં. કૃપા કરીને ફરી પ્રયાસ કરો અથવા નીચેથી શ્રેણી પસંદ કરો. તાત્કાલિક મદદ માટે 112 પર કૉલ કરો.",
            retryHintPrompt = "અવાજ સ્પષ્ટ નથી. ફરી પ્રયાસ કરો અથવા શ્રેણી પસંદ કરો.",
            yesLabel = "હા",
            noLabel = "ના",
            skipLabel = "છોડો",
            vagueClarifyQuestion = "અત્યારે કઈ પરિસ્થિતિ છે: તબીબી, અકસ્માત, આગ, કે ખતરો? ઉપરથી શ્રેણી પસંદ કરો.",
            medicalOrAccidentQuestion = "શું કોઈ વ્યક્તિ બેભાન છે કે વધુ રક્તસ્ત્રાવ થઈ રહ્યો છે?",
            fireSafetyQuestion = "શું તમે હજી પણ આગ કે ધુમાડાની નજીક છો?",
            threatDangerQuestion = "શું તમે અત્યારે તાત્કાલિક જોખમમાં છો?"
        ),
        "bn" to LocalizedPromptPack(
            languageCode = "bn",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "অনুগ্রহ করে বলুন কী হয়েছে। আপনার জরুরি অবস্থার বর্ণনা দিন।",
            unclearSpeechPrompt = "আমি স্পষ্ট বুঝতে পারিনি। অনুগ্রহ করে আবার চেষ্টা করুন বা নিচের বিভাগ বেছে নিন। জরুরি সাহায্যের জন্য 112-এ কল করুন।",
            retryHintPrompt = "কথা স্পষ্ট নয়। আবার চেষ্টা করুন বা বিভাগ বেছে নিন।",
            yesLabel = "হ্যাঁ",
            noLabel = "না",
            skipLabel = "এড়িয়ে যান",
            vagueClarifyQuestion = "এখন কোন পরিস্থিতি: চিকিৎসা, দুর্ঘটনা, আগুন, নাকি হুমকি? উপর থেকে বিভাগ বেছে নিন।",
            medicalOrAccidentQuestion = "কেউ কি অচেতন বা প্রবল রক্তপাত হচ্ছে?",
            fireSafetyQuestion = "আপনি কি এখনও আগুন বা ধোঁয়ার কাছাকাছি আছেন?",
            threatDangerQuestion = "আপনি কি এখন তাৎক্ষণিক বিপদে আছেন?"
        ),
        "ta" to LocalizedPromptPack(
            languageCode = "ta",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "என்ன நடந்தது என்று சொல்லுங்கள். உங்கள் அவசர நிலையை விவரிக்கவும்.",
            unclearSpeechPrompt = "தெளிவாகப் புரியவில்லை. மீண்டும் முயற்சிக்கவும் அல்லது கீழே உள்ள வகையைத் தேர்ந்தெடுக்கவும். உடனடி உதவிக்கு 112-ஐ அழைக்கவும்.",
            retryHintPrompt = "பேச்சு தெளிவாக இல்லை. மீண்டும் முயற்சிக்கவும்.",
            yesLabel = "ஆம்",
            noLabel = "இல்லை",
            skipLabel = "தவிர்",
            vagueClarifyQuestion = "தற்போது எந்த நிலை: மருத்துவம், விபத்து, தீ, அல்லது அச்சுறுத்தல்? மேலே தேர்ந்தெடுக்கவும்.",
            medicalOrAccidentQuestion = "யாராவது மயக்கமாக இருக்கிறார்களா அல்லது அதிக இரத்தப்போக்கு உள்ளதா?",
            fireSafetyQuestion = "நீங்கள் இன்னும் தீ அல்லது புகைக்கு அருகில் இருக்கிறீர்களா?",
            threatDangerQuestion = "நீங்கள் இப்போது உடனடி ஆபத்தில் இருக்கிறீர்களா?"
        ),
        "te" to LocalizedPromptPack(
            languageCode = "te",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "దయచేసి ఏమి జరిగిందో చెప్పండి. మీ అత్యవసర పరిస్థితిని వివరించండి.",
            unclearSpeechPrompt = "స్పష్టంగా అర్థం కాలేదు. దయచేసి మళ్లీ ప్రయత్నించండి లేదా క్రింది వర్గాన్ని ఎంచుకోండి. తక్షణ సహాయం కోసం 112 కు కాల్ చేయండి.",
            retryHintPrompt = "మాట స్పష్టంగా లేదు. మళ్లీ ప్రయత్నించండి.",
            yesLabel = "అవును",
            noLabel = "కాదు",
            skipLabel = "దాటవేయి",
            vagueClarifyQuestion = "ప్రస్తుతం ఏ పరిస్థితి ఉంది: వైద్యం, ప్రమాదం, మంటలు, లేదా బెదిరింపు? పైన ఎంచుకోండి.",
            medicalOrAccidentQuestion = "ఎవరైనా అపస్మారక స్థితిలో ఉన్నారా లేదా తీవ్రమైన రక్తస్రావం అవుతోందా?",
            fireSafetyQuestion = "మీరు ఇంకా మంటలు లేదా పొగ దగ్గరే ఉన్నారా?",
            threatDangerQuestion = "మీరు ప్రస్తుతం తక్షణ ప్రమాదంలో ఉన్నారా?"
        ),
        "kn" to LocalizedPromptPack(
            languageCode = "kn",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "ದಯವಿಟ್ಟು ಏನಾಯಿತು ಎಂದು ತಿಳಿಸಿ. ನಿಮ್ಮ ತುರ್ತು ಪರಿಸ್ಥಿತಿಯನ್ನು ವಿವರಿಸಿ.",
            unclearSpeechPrompt = "ಸ್ಪಷ್ಟವಾಗಿ ಅರ್ಥವಾಗಲಿಲ್ಲ. ದಯವಿಟ್ಟು ಮತ್ತೆ ಪ್ರಯತ್ನಿಸಿ ಅಥವಾ ಕೆಳಗಿನ ವರ್ಗವನ್ನು ಆಯ್ಕೆಮಾಡಿ. ತಕ್ಷಣದ ಸಹಾಯಕ್ಕೆ 112 ಕ್ಕೆ ಕರೆ ಮಾಡಿ.",
            retryHintPrompt = "ಮಾತು ಸ್ಪಷ್ಟವಾಗಿಲ್ಲ. ಮತ್ತೆ ಪ್ರಯತ್ನಿಸಿ.",
            yesLabel = "ಹೌದು",
            noLabel = "ಇಲ್ಲ",
            skipLabel = "ಬಿಟ್ಟುಬಿಡಿ",
            vagueClarifyQuestion = "ಈಗ ಯಾವ ಪರಿಸ್ಥಿತಿ ಇದೆ: ವೈದ್ಯಕೀಯ, ಅಪಘಾತ, ಬೆಂಕಿ, ಅಥವಾ ಬೆದರಿಕೆ? ಮೇಲಿನ ವರ್ಗ ಆಯ್ಕೆಮಾಡಿ.",
            medicalOrAccidentQuestion = "ಯಾರಾದರೂ ಪ್ರಜ್ಞಾಹೀನರಾಗಿದ್ದಾರೆಯೇ ಅಥವಾ ತೀವ್ರ ರಕ್ತಸ್ರಾವವಾಗುತ್ತಿದೆಯೇ?",
            fireSafetyQuestion = "ನೀವು ಇನ್ನೂ ಬೆಂಕಿ ಅಥವಾ ಹೊಗೆಯ ಹತ್ತಿರ ಇದ್ದೀರಾ?",
            threatDangerQuestion = "ನೀವು ಈಗ ತಕ್ಷಣದ ಅಪಾಯದಲ್ಲಿದ್ದೀರಾ?"
        ),
        "ml" to LocalizedPromptPack(
            languageCode = "ml",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "ദയവായി എന്താണ് സംഭവിച്ചതെന്ന് പറയൂ. നിങ്ങളുടെ അടിയന്തരാവസ്ഥ വിവരിക്കുക.",
            unclearSpeechPrompt = "വ്യക്തമായി മനസ്സിലായില്ല. ദയവായി വീണ്ടും ശ്രമിക്കുക അല്ലെങ്കിൽ താഴെ നിന്ന് വിഭാഗം തിരഞ്ഞെടുക്കുക. അടിയന്തര സഹായത്തിന് 112-ൽ വിളിക്കുക.",
            retryHintPrompt = "സംസാരം വ്യക്തമല്ല. വീണ്ടും ശ്രമിക്കുക.",
            yesLabel = "അതെ",
            noLabel = "അല്ല",
            skipLabel = "ഒഴിവാക്കുക",
            vagueClarifyQuestion = "ഇപ്പോൾ ഏത് സാഹചര്യമാണ്: വൈദ്യം, അപകടം, തീ, അല്ലെങ്കിൽ ഭീഷണി? മുകളിൽ നിന്ന് തിരഞ്ഞെടുക്കുക.",
            medicalOrAccidentQuestion = "ആരെങ്കിലും ബോധരഹിതരാണോ അതോ കടുത്ത രക്തസ്രാവമുണ്ടോ?",
            fireSafetyQuestion = "നിങ്ങൾ ഇപ്പോഴും തീയുടെയോ പുകയുടെയോ അടുത്താണോ?",
            threatDangerQuestion = "നിങ്ങൾ ഇപ്പോൾ ഉടനടിയുള്ള അപകടത്തിലാണോ?"
        ),
        "pa" to LocalizedPromptPack(
            languageCode = "pa",
            isRtl = false,
            isFallbackToEnglish = false,
            initialVoicePrompt = "ਕਿਰਪਾ ਕਰਕੇ ਦੱਸੋ ਕਿ ਕੀ ਹੋਇਆ। ਆਪਣੀ ਐਮਰਜੈਂਸੀ ਸਥਿਤੀ ਬਾਰੇ ਦੱਸੋ।",
            unclearSpeechPrompt = "ਮੈਂ ਸਪਸ਼ਟ ਨਹੀਂ ਸਮਝ ਸਕਿਆ। ਕਿਰਪਾ ਕਰਕੇ ਦੁਬਾਰਾ ਕੋਸ਼ਿਸ਼ ਕਰੋ ਜਾਂ ਹੇਠਾਂ ਤੋਂ ਸ਼੍ਰੇਣੀ ਚੁਣੋ। ਤੁਰੰਤ ਮਦਦ ਲਈ 112 'ਤੇ ਕਾਲ ਕਰੋ।",
            retryHintPrompt = "ਆਵਾਜ਼ ਸਪਸ਼ਟ ਨਹੀਂ ਸੀ। ਦੁਬਾਰਾ ਕੋਸ਼ਿਸ਼ ਕਰੋ।",
            yesLabel = "ਹਾਂ",
            noLabel = "ਨਹੀਂ",
            skipLabel = "ਛੱਡੋ",
            vagueClarifyQuestion = "ਹੁਣ ਕਿਹੜੀ ਸਥਿਤੀ ਹੈ: ਮੈਡੀਕਲ, ਹਾਦਸਾ, ਅੱਗ, ਜਾਂ ਖ਼ਤਰਾ? ਉੱਪਰੋਂ ਸ਼੍ਰੇਣੀ ਚੁਣੋ।",
            medicalOrAccidentQuestion = "ਕੀ ਕੋਈ ਬੇਹੋਸ਼ ਹੈ ਜਾਂ ਤੇਜ਼ ਖੂਨ ਵਹਿ ਰਿਹਾ ਹੈ?",
            fireSafetyQuestion = "ਕੀ ਤੁਸੀਂ ਅਜੇ ਵੀ ਅੱਗ ਜਾਂ ਧੂੰਏਂ ਦੇ ਨੇੜੇ ਹੋ?",
            threatDangerQuestion = "ਕੀ ਤੁਸੀਂ ਇਸ ਵੇਲੇ ਤੁਰੰਤ ਖ਼ਤਰੇ ਵਿੱਚ ਹੋ?"
        ),
        "ur" to LocalizedPromptPack(
            languageCode = "ur",
            isRtl = true,
            isFallbackToEnglish = false,
            initialVoicePrompt = "براہ کرم بتائیں کہ کیا ہوا۔ اپنی ہنگامی صورتحال بیان کریں۔",
            unclearSpeechPrompt = "مجھے واضح سمجھ نہیں آیا۔ براہ کرم دوبارہ کوشش کریں یا نیچے سے زمرہ منتخب کریں۔ فوری مدد کے لیے 112 پر کال کریں۔",
            retryHintPrompt = "آواز واضح نہیں تھی۔ دوبارہ کوشش کریں یا زمرہ منتخب کریں۔",
            yesLabel = "ہاں",
            noLabel = "نہیں",
            skipLabel = "چھوڑیں",
            vagueClarifyQuestion = "اس وقت کون سی صورتحال ہے: طبی، حادثہ، آگ، یا خطرہ؟ اوپر سے زمرہ منتخب کریں۔",
            medicalOrAccidentQuestion = "کیا کوئی شخص بے ہوش ہے یا شدید خون بہہ رہا ہے؟",
            fireSafetyQuestion = "کیا آپ ابھی بھی آگ یا دھوئیں کے قریب ہیں؟",
            threatDangerQuestion = "کیا آپ اس وقت فوری خطرے میں ہیں؟"
        )
    )

    fun getPromptPack(languageCode: String?): LocalizedPromptPack {
        val clean = languageCode?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val direct = packs[clean]
        if (direct != null) return direct
        val en = packs.getValue("en")
        return en.copy(isFallbackToEnglish = clean.isNotEmpty() && clean != "en")
    }

    fun selectFollowUpType(
        category: EmergencyCategory,
        isAmbiguous: Boolean
    ): FollowUpType? {
        if (isAmbiguous || category == EmergencyCategory.OTHER_EMERGENCY) {
            return FollowUpType.VAGUE_CLARIFY
        }
        return when (category) {
            EmergencyCategory.MEDICAL_EMERGENCY,
            EmergencyCategory.ROAD_ACCIDENT -> FollowUpType.MEDICAL_OR_ACCIDENT_CHECK
            EmergencyCategory.FIRE_OR_SMOKE -> FollowUpType.FIRE_SAFETY_CHECK
            EmergencyCategory.ROBBERY_THEFT,
            EmergencyCategory.BEING_CHASED_THREATENED -> FollowUpType.THREAT_DANGER_CHECK
            else -> null
        }
    }

    fun getFollowUpQuestionText(
        pack: LocalizedPromptPack,
        followUpType: FollowUpType
    ): String {
        return when (followUpType) {
            FollowUpType.VAGUE_CLARIFY -> pack.vagueClarifyQuestion
            FollowUpType.MEDICAL_OR_ACCIDENT_CHECK -> pack.medicalOrAccidentQuestion
            FollowUpType.FIRE_SAFETY_CHECK -> pack.fireSafetyQuestion
            FollowUpType.THREAT_DANGER_CHECK -> pack.threatDangerQuestion
        }
    }
}
