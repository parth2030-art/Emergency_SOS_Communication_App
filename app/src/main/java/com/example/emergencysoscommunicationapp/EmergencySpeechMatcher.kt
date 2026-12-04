package com.example.emergencysoscommunicationapp

import com.example.emergencysoscommunicationapp.OfflineEmergencyGuidanceProvider.EmergencyCategory
import java.util.Locale

/**
 * Offline deterministic weighted-scoring matcher that maps recognized victim speech
 * (across 11 configured languages + Romanized Hindi/Marathi) to an [EmergencyCategory].
 * Never diagnoses medical conditions and returns unmatched for unclear/insufficient input.
 */
object EmergencySpeechMatcher {

    data class MatchResult(
        val matched: Boolean,
        val category: EmergencyCategory?,
        val reason: String,
        val score: Int = 0,
        val isAmbiguous: Boolean = false
    )

    private data class PhraseRule(
        val phrase: String,
        val weight: Int
    )

    private val safetyPriorityOrder: List<EmergencyCategory> = listOf(
        EmergencyCategory.SEVERE_BLEEDING,
        EmergencyCategory.UNCONSCIOUS_PERSON,
        EmergencyCategory.FIRE_OR_SMOKE,
        EmergencyCategory.MEDICAL_EMERGENCY,
        EmergencyCategory.ROAD_ACCIDENT,
        EmergencyCategory.BEING_CHASED_THREATENED,
        EmergencyCategory.ROBBERY_THEFT,
        EmergencyCategory.EARTHQUAKE_FLOOD,
        EmergencyCategory.OTHER_EMERGENCY
    )

    private val weightedCategoryRules: Map<EmergencyCategory, List<PhraseRule>> = mapOf(
        EmergencyCategory.SEVERE_BLEEDING to listOf(
            // Multi-word English
            PhraseRule("bleeding heavily", 5),
            PhraseRule("heavy bleeding", 5),
            PhraseRule("blood everywhere", 5),
            PhraseRule("knife wound", 5),
            PhraseRule("knife cut", 4),
            PhraseRule("deep cut", 4),
            PhraseRule("losing blood", 4),
            // Single-word English
            PhraseRule("bleeding", 3),
            PhraseRule("bleed", 3),
            PhraseRule("blood", 2),
            PhraseRule("hemorrhage", 4),
            PhraseRule("stabbed", 4),
            PhraseRule("wound", 2),
            // Hindi & Romanized Hindi
            PhraseRule("खून बह रहा है", 5),
            PhraseRule("बहुत खून", 5),
            PhraseRule("चाकू लगा", 4),
            PhraseRule("खून", 3),
            PhraseRule("रक्तस्राव", 4),
            PhraseRule("रक्त", 3),
            PhraseRule("khoon nikal raha hai", 5),
            PhraseRule("khoon beh raha hai", 5),
            PhraseRule("bahut khoon", 4),
            PhraseRule("khoon", 3),
            // Marathi & Romanized Marathi
            PhraseRule("जखम झाली", 4),
            PhraseRule("चाकूने वार", 5),
            PhraseRule("रक्तस्त्राव", 4),
            PhraseRule("रक्त येत", 4),
            PhraseRule("जखम", 3),
            PhraseRule("jakhm zali", 4),
            PhraseRule("rakta yet", 4),
            // Other configured languages
            PhraseRule("લોહી", 3),
            PhraseRule("રક્તસ્ત્રાવ", 4),
            PhraseRule("রক্তপাত", 4),
            PhraseRule("রক্ত", 3),
            PhraseRule("இரத்தப்போக்கு", 4),
            PhraseRule("இரத்தம்", 3),
            PhraseRule("రక్తస్రావం", 4),
            PhraseRule("రక్తం", 3),
            PhraseRule("ರಕ್ತಸ್ರಾವ", 4),
            PhraseRule("ರಕ್ತ", 3),
            PhraseRule("രക്തസ്രാവം", 4),
            PhraseRule("രക്തം", 3),
            PhraseRule("ਖੂਨ", 3),
            PhraseRule("خون بہہ رہا", 5),
            PhraseRule("خون", 3)
        ),
        EmergencyCategory.UNCONSCIOUS_PERSON to listOf(
            // Multi-word English
            PhraseRule("passed out", 5),
            PhraseRule("not waking up", 5),
            PhraseRule("not responding", 4),
            PhraseRule("not breathing", 5),
            PhraseRule("unconscious person", 5),
            // Single-word English
            PhraseRule("unconscious", 4),
            PhraseRule("fainted", 4),
            PhraseRule("faint", 3),
            PhraseRule("unresponsive", 4),
            PhraseRule("collapsed", 3),
            // Hindi & Romanized Hindi
            PhraseRule("होश नहीं", 5),
            PhraseRule("बेहोश हो गया", 5),
            PhraseRule("बेहोश", 4),
            PhraseRule("बेशुद्ध", 4),
            PhraseRule("behosh ho gaya", 5),
            PhraseRule("behosh", 4),
            // Marathi & Romanized Marathi
            PhraseRule("बेशुद्ध पडला", 5),
            PhraseRule("शुद्ध हरपली", 5),
            PhraseRule("बेभान", 4),
            PhraseRule("beshuddh", 4),
            // Other configured languages
            PhraseRule("બેભાન", 4),
            PhraseRule("অচেতন", 4),
            PhraseRule("மயக்கம்", 4),
            PhraseRule("అపస్మారక", 4),
            PhraseRule("ಪ್ರಜ್ಞಾಹೀನ", 4),
            PhraseRule("ബോധരഹിത", 4),
            PhraseRule("ਬੇਹੋਸ਼", 4),
            PhraseRule("بے ہوش", 4)
        ),
        EmergencyCategory.FIRE_OR_SMOKE to listOf(
            // Multi-word English
            PhraseRule("gas cylinder fire", 5),
            PhraseRule("short circuit", 4),
            PhraseRule("electric fire", 5),
            PhraseRule("electrical fire", 5),
            PhraseRule("smoke everywhere", 4),
            PhraseRule("building on fire", 5),
            PhraseRule("gas leak", 4),
            // Single-word English
            PhraseRule("fire", 3),
            PhraseRule("smoke", 3),
            PhraseRule("burning", 3),
            PhraseRule("flames", 3),
            PhraseRule("flame", 3),
            PhraseRule("blaze", 3),
            // Hindi & Romanized Hindi
            PhraseRule("आग लग गई", 5),
            PhraseRule("बिजली से आग", 5),
            PhraseRule("गैस लीक", 4),
            PhraseRule("आग", 3),
            PhraseRule("धुआं", 3),
            PhraseRule("धुआँ", 3),
            PhraseRule("aag lag gayi", 5),
            PhraseRule("aag lagi", 4),
            PhraseRule("dhua", 3),
            // Marathi & Romanized Marathi
            PhraseRule("आग लागली", 5),
            PhraseRule("धूर येतोय", 4),
            PhraseRule("धूर", 3),
            PhraseRule("aag lagli", 5),
            // Other configured languages
            PhraseRule("આગ", 3),
            PhraseRule("ધુમાડો", 3),
            PhraseRule("আগুন", 3),
            PhraseRule("ধোঁয়া", 3),
            PhraseRule("தீ", 3),
            PhraseRule("புகை", 3),
            PhraseRule("మంట", 3),
            PhraseRule("పొగ", 3),
            PhraseRule("ಬೆಂಕಿ", 3),
            PhraseRule("തീ", 3),
            PhraseRule("ਅੱਗ", 3),
            PhraseRule("آگ", 3),
            PhraseRule("دھواں", 3)
        ),
        EmergencyCategory.MEDICAL_EMERGENCY to listOf(
            // Multi-word English
            PhraseRule("can't breathe", 5),
            PhraseRule("cannot breathe", 5),
            PhraseRule("difficulty breathing", 5),
            PhraseRule("trouble breathing", 5),
            PhraseRule("heart attack", 5),
            PhraseRule("chest pain", 5),
            PhraseRule("high fever", 3),
            PhraseRule("severe pain", 4),
            // Single-word English
            PhraseRule("medical", 3),
            PhraseRule("choking", 4),
            PhraseRule("dizzy", 3),
            PhraseRule("asthma", 4),
            PhraseRule("seizure", 4),
            PhraseRule("stroke", 4),
            PhraseRule("ambulance", 3),
            PhraseRule("doctor", 2),
            PhraseRule("hospital", 2),
            PhraseRule("sick", 2),
            PhraseRule("pain", 1),
            PhraseRule("hurt", 1),
            // Hindi & Romanized Hindi
            PhraseRule("साँस नहीं आ रही", 5),
            PhraseRule("सांस नहीं आ रही", 5),
            PhraseRule("दिल का दौरा", 5),
            PhraseRule("हार्ट अटैक", 5),
            PhraseRule("सीने में दर्द", 5),
            PhraseRule("सांस", 3),
            PhraseRule("साँस", 3),
            PhraseRule("एम्बुलेंस", 3),
            PhraseRule("चिकित्सा", 3),
            PhraseRule("बीमार", 2),
            PhraseRule("दर्द", 1),
            PhraseRule("saans nahi aa rahi", 5),
            PhraseRule("seene mein dard", 5),
            PhraseRule("dil ka daura", 5),
            // Marathi & Romanized Marathi
            PhraseRule("छातीत दुखतंय", 5),
            PhraseRule("श्वास घेता येत नाही", 5),
            PhraseRule("चक्कर आली", 4),
            PhraseRule("श्वास", 3),
            PhraseRule("वैद्यकीय", 3),
            PhraseRule("chhatit dukhtay", 5),
            PhraseRule("chakkar aali", 4),
            // Other configured languages
            PhraseRule("તબીબી", 3),
            PhraseRule("ચક્કર", 3),
            PhraseRule("চিকিৎসা", 3),
            PhraseRule("শ্বাসকষ্ট", 4),
            PhraseRule("மருத்துவ", 3),
            PhraseRule("நெஞ்சு வலி", 4),
            PhraseRule("వైద్య", 3),
            PhraseRule("ఛాతీ నొప్పి", 4),
            PhraseRule("ವೈದ್ಯಕೀಯ", 3),
            PhraseRule("ಎದೆ ನೋವು", 4),
            PhraseRule("വൈദ്യ", 3),
            PhraseRule("നെഞ്ചുവേദന", 4),
            PhraseRule("ਮੈਡੀਕਲ", 3),
            PhraseRule("طبی", 3),
            PhraseRule("سینے میں درد", 5)
        ),
        EmergencyCategory.ROAD_ACCIDENT to listOf(
            // Multi-word English
            PhraseRule("car hit me", 5),
            PhraseRule("hit by car", 5),
            PhraseRule("car crash", 5),
            PhraseRule("bike accident", 5),
            PhraseRule("bike crash", 5),
            PhraseRule("road accident", 5),
            PhraseRule("vehicle collision", 5),
            PhraseRule("run over", 4),
            // Single-word English
            PhraseRule("accident", 3),
            PhraseRule("crash", 3),
            PhraseRule("collision", 3),
            PhraseRule("highway", 2),
            PhraseRule("traffic", 1),
            // Hindi & Romanized Hindi
            PhraseRule("सड़क दुर्घटना", 5),
            PhraseRule("गाड़ी ने टक्कर", 5),
            PhraseRule("टक्कर", 3),
            PhraseRule("दुर्घटना", 3),
            PhraseRule("एक्सीडेंट", 3),
            PhraseRule("gadi ne takkar mari", 5),
            PhraseRule("road accident hua", 5),
            PhraseRule("takkar", 3),
            // Marathi & Romanized Marathi
            PhraseRule("अपघात झाला", 5),
            PhraseRule("अपघात", 4),
            PhraseRule("रस्ते अपघात", 5),
            PhraseRule("bike padli", 4),
            PhraseRule("apghat zala", 5),
            PhraseRule("apghat", 4),
            // Other configured languages
            PhraseRule("અકસ્માત", 4),
            PhraseRule("দুর্ঘটনা", 4),
            PhraseRule("விபத்து", 4),
            PhraseRule("ప్రమాదం", 4),
            PhraseRule("ಅಪಘಾತ", 4),
            PhraseRule("അപകടം", 4),
            PhraseRule("ਹਾਦਸਾ", 4),
            PhraseRule("حادثہ", 4)
        ),
        EmergencyCategory.BEING_CHASED_THREATENED to listOf(
            // Multi-word English
            PhraseRule("someone is chasing me", 5),
            PhraseRule("someone is following me", 5),
            PhraseRule("following me", 4),
            PhraseRule("chasing me", 4),
            PhraseRule("threatening me", 4),
            // Single-word English
            PhraseRule("chased", 3),
            PhraseRule("chasing", 3),
            PhraseRule("chase", 3),
            PhraseRule("stalker", 4),
            PhraseRule("stalking", 4),
            PhraseRule("threaten", 3),
            PhraseRule("threat", 3),
            PhraseRule("harass", 3),
            PhraseRule("harassing", 3),
            // Hindi & Romanized Hindi
            PhraseRule("कोई पीछा कर रहा है", 5),
            PhraseRule("पीछा कर रहा", 5),
            PhraseRule("पीछा", 3),
            PhraseRule("धमकी", 3),
            PhraseRule("peecha kar raha", 5),
            PhraseRule("dhamki", 3),
            // Marathi & Romanized Marathi
            PhraseRule("माझा पाठलाग करत आहेत", 5),
            PhraseRule("पाठलाग", 4),
            PhraseRule("pathlag", 4),
            // Other configured languages
            PhraseRule("પીછો", 3),
            PhraseRule("পিছু", 3),
            PhraseRule("பின்தொடர்", 3),
            PhraseRule("వెంబడి", 3),
            PhraseRule("ಹಿಂಬಾಲಿಸು", 3),
            PhraseRule("പിന്തുടര", 3),
            PhraseRule("ਪਿੱਛਾ", 3),
            PhraseRule("تعاقب", 3),
            PhraseRule("دھمکی", 3)
        ),
        EmergencyCategory.ROBBERY_THEFT to listOf(
            // Multi-word English
            PhraseRule("snatched my phone", 5),
            PhraseRule("physical assault", 4),
            PhraseRule("broke into", 4),
            // Single-word English
            PhraseRule("robbery", 4),
            PhraseRule("robbed", 4),
            PhraseRule("robber", 4),
            PhraseRule("thief", 4),
            PhraseRule("theft", 4),
            PhraseRule("steal", 3),
            PhraseRule("stolen", 3),
            PhraseRule("snatch", 3),
            PhraseRule("mugged", 4),
            PhraseRule("intruder", 4),
            PhraseRule("attacked", 3),
            PhraseRule("assault", 3),
            PhraseRule("weapon", 2),
            PhraseRule("gun", 2),
            // Hindi & Romanized Hindi
            PhraseRule("हमला हुआ", 4),
            PhraseRule("चोरी हो गई", 5),
            PhraseRule("लूटपाट", 4),
            PhraseRule("लूट", 3),
            PhraseRule("चोरी", 3),
            PhraseRule("हमला", 3),
            PhraseRule("chori ho gayi", 5),
            PhraseRule("chori", 3),
            PhraseRule("loot", 3),
            // Marathi & Romanized Marathi
            PhraseRule("मारहाण", 4),
            PhraseRule("दरोडा", 4),
            PhraseRule("हल्ला", 3),
            PhraseRule("marhan", 4),
            // Other configured languages
            PhraseRule("લૂંટ", 4),
            PhraseRule("ચોરી", 3),
            PhraseRule("ডাকাতি", 4),
            PhraseRule("চুরি", 3),
            PhraseRule("கொள்ளை", 4),
            PhraseRule("திருட்டு", 3),
            PhraseRule("దోపిడీ", 4),
            PhraseRule("ದರೋಡೆ", 4),
            PhraseRule("ಕಳ್ಳತನ", 3),
            PhraseRule("കവർച്ച", 4),
            PhraseRule("ਲੁੱਟ", 4),
            PhraseRule("ڈکیتی", 4),
            PhraseRule("چوری", 3)
        ),
        EmergencyCategory.EARTHQUAKE_FLOOD to listOf(
            // Multi-word English
            PhraseRule("building shaking", 5),
            PhraseRule("ground shaking", 5),
            PhraseRule("flood water rising", 5),
            PhraseRule("water entering the house", 5),
            PhraseRule("water rising", 4),
            // Single-word English
            PhraseRule("earthquake", 4),
            PhraseRule("quake", 3),
            PhraseRule("tremor", 3),
            PhraseRule("flood", 4),
            PhraseRule("flooding", 4),
            PhraseRule("drowning", 4),
            PhraseRule("landslide", 4),
            PhraseRule("cyclone", 4),
            // Hindi & Romanized Hindi
            PhraseRule("भूकंप", 4),
            PhraseRule("बाढ़", 4),
            PhraseRule("पानी भर गया", 4),
            PhraseRule("bhukamp", 4),
            PhraseRule("baadh", 4),
            // Marathi & Romanized Marathi
            PhraseRule("पूर आला", 5),
            PhraseRule("पूर", 3),
            PhraseRule("भूकंप आला", 5),
            PhraseRule("paani gharat yet aahe", 5),
            PhraseRule("poor aala", 5),
            // Other configured languages
            PhraseRule("ભૂકંપ", 4),
            PhraseRule("પૂર", 4),
            PhraseRule("ভূমিকম্প", 4),
            PhraseRule("বন্যা", 4),
            PhraseRule("நிலநடுக்கம்", 4),
            PhraseRule("வெள்ளம்", 4),
            PhraseRule("భూకంపం", 4),
            PhraseRule("వరద", 4),
            PhraseRule("ಭೂಕಂಪ", 4),
            PhraseRule("ಪ್ರವಾಹ", 4),
            PhraseRule("ഭൂകമ്പം", 4),
            PhraseRule("വെള്ളപ്പൊക്കം", 4),
            PhraseRule("ਭੂਚਾਲ", 4),
            PhraseRule("ਹੜ੍ਹ", 4),
            PhraseRule("زلزلہ", 4),
            PhraseRule("سیلاب", 4)
        ),
        EmergencyCategory.OTHER_EMERGENCY to listOf(
            PhraseRule("save me", 2),
            PhraseRule("madad karo", 2),
            PhraseRule("emergency", 1),
            PhraseRule("help", 1),
            PhraseRule("danger", 1),
            PhraseRule("trapped", 2),
            PhraseRule("stuck", 1),
            PhraseRule("मदद", 1),
            PhraseRule("बचाओ", 2),
            PhraseRule("आपातकाल", 1),
            PhraseRule("मदत", 1),
            PhraseRule("મદદ", 1),
            PhraseRule("সাহায্য", 1),
            PhraseRule("உதவி", 1),
            PhraseRule("సహాయం", 1),
            PhraseRule("ಸಹಾಯ", 1),
            PhraseRule("സഹായം", 1),
            PhraseRule("ਮਦਦ", 1),
            PhraseRule("مدد", 1)
        )
    )

    fun matchTranscript(transcript: String?): MatchResult {
        val clean = transcript?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (clean.length < 3) {
            return MatchResult(matched = false, category = null, reason = "unclear")
        }

        val scores = LinkedHashMap<EmergencyCategory, Int>()
        val matchCounts = LinkedHashMap<EmergencyCategory, Int>()

        for ((category, rules) in weightedCategoryRules) {
            var totalScore = 0
            var hits = 0
            for (rule in rules) {
                if (containsKeyword(clean, rule.phrase)) {
                    totalScore += rule.weight
                    hits++
                }
            }
            if (totalScore > 0) {
                scores[category] = totalScore
                matchCounts[category] = hits
            }
        }

        if (scores.isEmpty()) {
            return MatchResult(matched = false, category = null, reason = "no_keyword_match")
        }

        // Choose highest weighted score; break ties using safetyPriorityOrder
        val bestCategory = safetyPriorityOrder
            .filter { scores.containsKey(it) }
            .maxWithOrNull(
                compareBy<EmergencyCategory>(
                    { scores[it] ?: 0 },
                    { matchCounts[it] ?: 0 },
                    { -safetyPriorityOrder.indexOf(it) }
                )
            ) ?: return MatchResult(matched = false, category = null, reason = "no_keyword_match")

        val bestScore = scores[bestCategory] ?: 0

        // Vague single-word "help" / "emergency" -> treat as OTHER_EMERGENCY with isAmbiguous = true
        // so the assistant can ask a safe clarifying follow-up question.
        val isVagueGeneric = bestCategory == EmergencyCategory.OTHER_EMERGENCY && bestScore <= 2

        return MatchResult(
            matched = true,
            category = bestCategory,
            reason = if (isVagueGeneric) "vague_emergency_request" else "weighted_keyword_match",
            score = bestScore,
            isAmbiguous = isVagueGeneric
        )
    }

    private fun containsKeyword(text: String, keyword: String): Boolean {
        val isAscii = keyword.all { it.code < 128 }
        if (!isAscii) {
            return text.contains(keyword)
        }
        val escaped = Regex.escape(keyword)
        return Regex("""(^|\b)$escaped(\b|$)""").containsMatchIn(text)
    }
}
