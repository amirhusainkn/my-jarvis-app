package com.jarvis.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.location.Location
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.max

class MainActivity : AppCompatActivity(), RecognitionListener {

    private lateinit var statusText: TextView
    private lateinit var dbHelper: MarcoDatabaseHelper

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var startupSpoken: Boolean = false
    private var activityCreatedAtMs: Long = 0L

    private var voskModel: Model? = null
    private var recognizer: Recognizer? = null
    private var speechService: SpeechService? = null
    private var mediaPlayer: MediaPlayer? = null

    private var isBoschRunning: Boolean = false
    private var isMarcoSpeaking: Boolean = false
    private var isPausedByUser: Boolean = false
    private var isActivityDestroyed: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private var lastCommandKey: String = ""
    private var lastCommandTimeMs: Long = 0L
    private var lastSpokenText: String = ""
    private var lastSpokenTimeMs: Long = 0L

    private var lastCheckedLat: Double? = null
    private var lastCheckedLng: Double? = null
    private var awaiting500mNetworkPermission: Boolean = false
    private var pending500mLat: Double? = null
    private var pending500mLng: Double? = null

    // शुरुआती और डिफ़ॉल्ट डायलॉग (ठहराव के साथ)
    private val startupHindi = "I am Marco, sir... सभी सिस्टम... एक्टिव हैं..."
    private val startupEnglish = "I'm Marco, sir... All systems are active..."

    private val notFoundDialogueHindi =
        "सर... यह बात... अभी मेरे लोकल में मौजूद नहीं है... अगर आप चाहें... तो इसे सेव कर सकते हैं..."
    private val notFoundDialogueEnglish =
        "Sir... this is not available... in my local memory right now... if you want... you can save it..."

    private val similarMatchIntroHindi =
        "सर... ठीक वही बात तो नहीं मिली है... लेकिन इससे मिलती-जुलती यह जानकारी मौजूद है..."
    private val similarMatchIntroEnglish =
        "Sir... I didn't find the exact match... but here is similar information..."

    private val fiveHundredMeterPromptHindi =
        "सर... आप 500 मीटर की दूरी तय कर चुके हैं... अब इसके आगे अगर लोकेशन सेव करवानी है... तो अनुमति दें..."
    private val fiveHundredMeterPromptEnglish =
        "Sir... you have covered 500 meters... if you want to save this location further... please allow..."

    // बाद में ElevenLabs जोड़ने के लिए तैयार (अभी ऑफ़लाइन लोकल TTS सक्रिय)
    private val useElevenLabs: Boolean = false
    private val elevenLabsApiKey: String = "YOUR_ELEVENLABS_API_KEY"
    private val elevenLabsVoiceId: String = "21m00Tcm4TlvDq8ikWAM"

    companion object {
        private const val PERMISSION_REQUEST_CODE = 1
        private const val SAMPLE_RATE = 16000.0f
        private const val MODEL_FOLDER_NAME = "model-en-us"
        private const val STARTUP_IGNORE_WINDOW_MS = 2200L
        private const val SAME_COMMAND_COOLDOWN_MS = 2200L
        private const val SAME_TEXT_REPEAT_GUARD_MS = 4500L
        private const val RESUME_LISTEN_DELAY_MS = 550L
    }

    // यह फ़ंक्शन स्क्रीन, डेटाबेस, लोकल TTS और Bosch (Vosk) इंजन को शुरू करने के काम आएगा
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isActivityDestroyed = false
        activityCreatedAtMs = SystemClock.elapsedRealtime()
        dbHelper = MarcoDatabaseHelper(this)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }

        statusText = TextView(this).apply {
            text = startupHindi
            textSize = 16f
        }

        layout.addView(statusText)
        setContentView(layout)

        initCalmOfflineTts()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST_CODE)
        } else {
            startBoschEngine()
        }
    }

    // यह फ़ंक्शन ठहराव वाली आवाज़ के लिए लोकल TextToSpeech तैयार करने के काम आएगा
    private fun initCalmOfflineTts() {
        tts = TextToSpeech(applicationContext) { status ->
            if (isActivityDestroyed) return@TextToSpeech
            if (status == TextToSpeech.SUCCESS) {
                configureTtsLanguage(isEnglish = false)
                tts?.setSpeechRate(0.78f)
                tts?.setPitch(0.95f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isMarcoSpeaking = true
                        pauseBoschListening()
                    }

                    override fun onDone(utteranceId: String?) {
                        isMarcoSpeaking = false
                        resumeBoschListening(RESUME_LISTEN_DELAY_MS)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        isMarcoSpeaking = false
                        resumeBoschListening(RESUME_LISTEN_DELAY_MS)
                    }
                })
                ttsReady = true
                if (!startupSpoken) {
                    startupSpoken = true
                    speak(startupHindi, speak = true, isEnglish = false)
                }
            } else {
                ttsReady = false
            }
        }
    }

    private fun configureTtsLanguage(isEnglish: Boolean) {
        if (isEnglish) {
            val enStatus = tts?.setLanguage(Locale.US)
            if (enStatus == TextToSpeech.LANG_MISSING_DATA || enStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.ENGLISH)
            }
        } else {
            val hiStatus = tts?.setLanguage(Locale("hi", "IN"))
            if (hiStatus == TextToSpeech.LANG_MISSING_DATA || hiStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.getDefault())
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startBoschEngine()
            } else {
                val msg = "माइक अनुमति नहीं मिली है। कृपया माइक अनुमति दें।"
                statusText.text = msg
                speak(msg, speak = true, isEnglish = false)
            }
        }
    }

    // यह फ़ंक्शन Bosch (Vosk) मॉडल को assets से लोड करने और न मिलने पर साफ़ वजह बताने के काम आएगा
    private fun startBoschEngine() {
        if (isActivityDestroyed) return
        isBoschRunning = false

        Thread {
            val outDir = File(filesDir, MODEL_FOLDER_NAME)
            try {
                val assetList = assets.list(MODEL_FOLDER_NAME)
                if (assetList == null || assetList.isEmpty()) {
                    reportBoschFailure("बॉक्स (Vosk) नहीं मिला: 'assets/$MODEL_FOLDER_NAME' फ़ोल्डर खाली है या मौजूद नहीं है।")
                    return@Thread
                }

                if (outDir.exists()) {
                    outDir.deleteRecursively()
                }

                val copiedFiles = copyAssetFolder(assets, MODEL_FOLDER_NAME, outDir.absolutePath)
                if (copiedFiles == 0) {
                    reportBoschFailure("बॉक्स (Vosk) की फ़ाइलें कॉपी नहीं हो सकीं (0 फ़ाइल कॉपी हुई)।")
                    return@Thread
                }

                val missingOrEmpty = checkRequiredModelDirs(outDir)
                if (missingOrEmpty.isNotEmpty()) {
                    reportBoschFailure("बॉक्स (Vosk) का मॉडल अधूरा है: ${missingOrEmpty.joinToString(", ")}।")
                    return@Thread
                }

                val loadedModel = Model(outDir.absolutePath)
                val rec = Recognizer(loadedModel, SAMPLE_RATE)
                val service = SpeechService(rec, SAMPLE_RATE)

                voskModel = loadedModel
                recognizer = rec
                speechService = service
                isBoschRunning = true

                runOnUiThread {
                    statusText.text = "$startupHindi\nबॉक्स (Vosk) चालू है — सुन रहा हूँ..."
                }

                if (!isMarcoSpeaking && !isPausedByUser) {
                    service.startListening(this)
                }
            } catch (ex: Exception) {
                val reason = ex.message?.takeIf { it.isNotBlank() } ?: ex.javaClass.simpleName
                reportBoschFailure("बॉक्स (Vosk) चालू नहीं हो सका — वजह: $reason")
            }
        }.start()
    }

    private fun checkRequiredModelDirs(dir: File): List<String> {
        val issues = mutableListOf<String>()
        for (sub in listOf("am", "conf", "graph", "ivector")) {
            val subDir = File(dir, sub)
            when {
                !subDir.exists() -> issues.add("$sub फ़ोल्डर नहीं मिला")
                subDir.listFiles().isNullOrEmpty() -> issues.add("$sub फ़ोल्डर खाली है")
            }
        }
        return issues
    }

    private fun reportBoschFailure(reason: String) {
        isBoschRunning = false
        runOnUiThread {
            statusText.text = "$reason\nसिस्टम स्पीच रिकग्निशन लूप बंद रखा गया है ताकि बार-बार टुडुंग-टुडुंग न बजे।"
        }
        speak(reason, speak = true, isEnglish = false)
    }

    private fun copyAssetFolder(assetManager: AssetManager, fromAssetPath: String, toPath: String): Int {
        var count = 0
        try {
            val files = assetManager.list(fromAssetPath)
            if (files != null && files.isNotEmpty()) {
                val targetDir = File(toPath)
                if (!targetDir.exists()) targetDir.mkdirs()
                for (file in files) {
                    count += copyAssetFolder(assetManager, "$fromAssetPath/$file", "$toPath/$file")
                }
            } else {
                assetManager.open(fromAssetPath).use { input ->
                    val outFile = File(toPath)
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { output -> input.copyTo(output) }
                }
                count = 1
            }
        } catch (_: Exception) {
        }
        return count
    }

    // यह फ़ंक्शन मार्को के बोलते वक़्त Bosch का सुनना रोकने के काम आएगा
    private fun pauseBoschListening() {
        if (!isBoschRunning) return
        try {
            speechService?.stop()
        } catch (_: Exception) {
        }
    }

    // यह फ़ंक्शन बोलना पूरा होने के बाद Bosch को फिर से सुनने पर लगाने के काम आएगा
    private fun resumeBoschListening(delayMs: Long = RESUME_LISTEN_DELAY_MS) {
        if (isActivityDestroyed || isPausedByUser || isMarcoSpeaking || !isBoschRunning) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if (!isActivityDestroyed && !isPausedByUser && !isMarcoSpeaking && isBoschRunning) {
                try {
                    speechService?.startListening(this)
                    runOnUiThread {
                        statusText.text = "बॉक्स (Vosk) सुन रहा हूँ..."
                    }
                } catch (ex: Exception) {
                    reportBoschFailure("बॉक्स (Vosk) दोबारा सुनने में विफल: ${ex.message ?: "त्रुटि"}")
                }
            }
        }, delayMs)
    }

    private fun extractHeardText(jsonText: String?): String {
        if (jsonText.isNullOrBlank()) return ""
        return try {
            JSONObject(jsonText).optString("text", "")
        } catch (_: Exception) {
            jsonText
        }
    }

    private fun canRunCommand(key: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (key == lastCommandKey && (now - lastCommandTimeMs) < SAME_COMMAND_COOLDOWN_MS) {
            return false
        }
        lastCommandKey = key
        lastCommandTimeMs = now
        return true
    }

    private fun shouldSpeakOnce(replyText: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (replyText == lastSpokenText && (now - lastSpokenTimeMs) < SAME_TEXT_REPEAT_GUARD_MS) {
            return false
        }
        lastSpokenText = replyText
        lastSpokenTimeMs = now
        return true
    }

    private fun normalizeText(text: String): String {
        return text.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\u0900-\\u097F\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun looksEnglish(text: String): Boolean {
        val devanagariLetters = text.count { it in '\u0900'..'\u097F' }
        if (devanagariLetters > 0) return false
        return text.count { it in 'a'..'z' || it in 'A'..'Z' } > 0
    }

    // दिन और तारीख के फ़ंक्शन्स
    private fun getCurrentDayText(isEnglish: Boolean): String {
        val now = Date()
        val engDay = SimpleDateFormat("EEEE", Locale.ENGLISH).format(now)
        if (isEnglish) return "Sir... today is... $engDay..."
        val hindiDay = when (engDay.lowercase(Locale.ROOT)) {
            "monday" -> "सोमवार"
            "tuesday" -> "मंगलवार"
            "wednesday" -> "बुधवार"
            "thursday" -> "गुरुवार"
            "friday" -> "जुमा"
            "saturday" -> "शनिवार"
            "sunday" -> "इतवार"
            else -> engDay
        }
        return "सर... आज... $hindiDay... है..."
    }

    private fun getCurrentDateText(isEnglish: Boolean): String {
        val now = Date()
        return if (isEnglish) {
            "Sir... today's date is... ${SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH).format(now)}..."
        } else {
            "सर... आज की तारीख... ${SimpleDateFormat("d MMMM yyyy", Locale("hi", "IN")).format(now)}... है..."
        }
    }

    private fun getCurrentLocation(): Location? {
        val fineGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) return null

        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gpsLoc = if (fineGranted) lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null
        val netLoc = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        return gpsLoc ?: netLoc
    }

    private fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val results = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, results)
        return results[0]
    }

    private fun saveVisitToLocal(placeName: String, lat: Double, lng: Double, summary: String) {
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            put("place_name", placeName)
            put("lat", lat)
            put("lng", lng)
            put("visited_at", System.currentTimeMillis())
            put("visit_count", 1)
            put("summary", summary)
        }
        db.insert("visits", null, values)
    }

    private fun markCurrentLocationAsHome(isEnglish: Boolean): String {
        val loc = getCurrentLocation() ?: return if (isEnglish) {
            "Sir... I can't get your current location right now... Please enable location permission or GPS..."
        } else {
            "सर... अभी लोकेशन नहीं मिल पाई है... कृपया लोकेशन अनुमति या GPS चालू करें..."
        }

        val db = dbHelper.writableDatabase
        db.delete("home_location", null, null)
        val now = System.currentTimeMillis()
        db.insert("home_location", null, ContentValues().apply {
            put("lat", loc.latitude)
            put("lng", loc.longitude)
            put("updated_at", now)
        })
        saveVisitToLocal("Home", loc.latitude, loc.longitude, "Home marked")

        lastCheckedLat = loc.latitude
        lastCheckedLng = loc.longitude

        return if (isEnglish) "Got it, Sir... I have saved this place as home..."
        else "ठीक है सर... यह जगह घर के तौर पर सेव कर ली है..."
    }

    private fun getVisitsSummaryReply(isEnglish: Boolean, monthOnly: Boolean): String {
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery("SELECT place_name, visited_at FROM visits ORDER BY id DESC", null)
        var totalCount = 0
        val recentPlaces = mutableListOf<String>()
        val sdf = SimpleDateFormat("dd MMM hh:mm a", Locale.getDefault())

        val nowCal = Calendar.getInstance()
        val currentMonth = nowCal.get(Calendar.MONTH)
        val currentYear = nowCal.get(Calendar.YEAR)
        val itemCal = Calendar.getInstance()

        cursor.use {
            while (it.moveToNext()) {
                val place = it.getString(0) ?: if (isEnglish) "Place" else "जगह"
                val ts = it.getLong(1)
                if (monthOnly) {
                    itemCal.timeInMillis = ts
                    if (itemCal.get(Calendar.MONTH) != currentMonth || itemCal.get(Calendar.YEAR) != currentYear) {
                        continue
                    }
                }
                totalCount++
                if (recentPlaces.size < 3) {
                    recentPlaces.add("$place (${sdf.format(Date(ts))})")
                }
            }
        }

        if (totalCount == 0) {
            return if (monthOnly) {
                if (isEnglish) "Sir... no visits are recorded for this month in local memory yet..."
                else "सर... इस महीने का कोई विज़िट रिकॉर्ड लोकल मेमोरी में दर्ज नहीं है..."
            } else {
                if (isEnglish) "Sir... no visits are recorded in local memory yet..."
                else "सर... लोकल मेमोरी में अभी तक बाहर जाने या विज़िट का कोई रिकॉर्ड दर्ज नहीं है..."
            }
        }

        val listText = recentPlaces.joinToString(", ")
        return if (monthOnly) {
            if (isEnglish) "Sir... your record for this month shows $totalCount visits... Recent ones: $listText..."
            else "सर... आपके इस महीने के रिकॉर्ड में कुल $totalCount विज़िट दर्ज हैं... हाल की जगहें: $listText..."
        } else {
            if (isEnglish) "Sir... you have $totalCount recorded visits... Recent ones: $listText..."
            else "सर... अब तक कुल $totalCount विज़िट दर्ज हैं... हाल की जगहें: $listText..."
        }
    }

    private fun evaluate500MeterLocalRule(isEnglish: Boolean): String {
        val loc = getCurrentLocation() ?: return if (isEnglish) {
            "Sir... location is not available right now..."
        } else {
            "सर... अभी लोकेशन उपलब्ध नहीं है..."
        }

        if (lastCheckedLat == null || lastCheckedLng == null) {
            lastCheckedLat = loc.latitude
            lastCheckedLng = loc.longitude
            saveVisitToLocal("Start Point", loc.latitude, loc.longitude, "Initial point saved locally")
            return if (isEnglish) "Sir... I have saved your starting point in local memory..."
            else "सर... आपकी शुरुआती लोकेशन लोकल मेमोरी में सेव कर ली गई है..."
        }

        val movedMeters = distanceMeters(lastCheckedLat!!, lastCheckedLng!!, loc.latitude, loc.longitude)
        if (movedMeters >= 500f) {
            lastCheckedLat = loc.latitude
            lastCheckedLng = loc.longitude
            pending500mLat = loc.latitude
            pending500mLng = loc.longitude
            awaiting500mNetworkPermission = true
            return if (isEnglish) fiveHundredMeterPromptEnglish else fiveHundredMeterPromptHindi
        }

        return if (isEnglish) "Sir... you have moved ${movedMeters.toInt()} meters... I will alert you at 500 meters..."
        else "सर... अभी ${movedMeters.toInt()} मीटर दूरी तय हुई है... 500 मीटर पूरे होते ही आवाज़ आएगी..."
    }

    private fun handle500mPermissionResponse(isApproved: Boolean, isEnglish: Boolean): String {
        val lat = pending500mLat ?: getCurrentLocation()?.latitude
        val lng = pending500mLng ?: getCurrentLocation()?.longitude
        awaiting500mNetworkPermission = false
        pending500mLat = null
        pending500mLng = null

        if (!isApproved) {
            return if (isEnglish) "Understood, Sir... I will not save this 500-meter location right now..."
            else "ठीक है सर... अभी यह 500 मीटर वाली लोकेशन सेव नहीं करूँगा..."
        }

        if (lat != null && lng != null) {
            saveVisitToLocal("500m Checkpoint", lat, lng, "Saved after user permission")
        }

        return if (isEnglish) "Permission received, Sir... Saved in local database..."
        else "अनुमति मिल गई सर... लोकेशन लोकल डेटाबेस में सेव कर ली गई है..."
    }

    private fun parseTeachStatement(rawText: String): Pair<String, String>? {
        val cleaned = rawText.trim()
        val lower = cleaned.lowercase(Locale.ROOT)

        val triggers = listOf(
            "yaad rakho ", "yad rakho ", "याद रखो ",
            "samjha do ", "समझा दो ", "sekh lo ", "seekh lo ", "सीख लो ",
            "save karo ", "सेव करो ", "remember "
        )
        val separators = listOf(
            " ka jawab hai ", " ka matlab hai ", " ka arth hai ", " matlab ",
            " का जवाब है ", " का मतलब है ", " का अर्थ है ", " मतलब ",
            " answer is ", " means ", " is "
        )

        var body = cleaned
        for (t in triggers) {
            val idx = lower.indexOf(t)
            if (idx >= 0) {
                body = cleaned.substring(idx + t.length).trim()
                break
            }
        }

        val bodyLower = body.lowercase(Locale.ROOT)
        for (sep in separators) {
            val sepIdx = bodyLower.indexOf(sep)
            if (sepIdx > 0) {
                val qNorm = normalizeText(body.substring(0, sepIdx).trim())
                val ans = body.substring(sepIdx + sep.length).trim()
                if (qNorm.isNotBlank() && ans.isNotBlank()) {
                    return Pair(qNorm, ans)
                }
            }
        }
        return null
    }

    private fun saveLearnedKnowledge(questionNorm: String, answer: String): Boolean {
        if (questionNorm.isBlank() || answer.isBlank()) return false
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            put("question_norm", questionNorm)
            put("answer", answer)
            put("created_at", System.currentTimeMillis())
        }
        return db.insertWithOnConflict(
            "learned_knowledge",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        ) != -1L
    }

    private fun isExactPhraseAlreadySaved(phraseNorm: String): Boolean {
        if (phraseNorm.isBlank()) return false
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery(
            "SELECT 1 FROM learned_knowledge WHERE question_norm = ? LIMIT 1",
            arrayOf(phraseNorm)
        )
        cursor.use { return it.moveToFirst() }
    }

    private fun recordSpokenPhraseIfNew(rawPhrase: String, phraseNorm: String): String {
        if (phraseNorm.isBlank()) return "FAILED"
        if (isExactPhraseAlreadySaved(phraseNorm)) return "ALREADY_EXISTS"
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            put("question_norm", phraseNorm)
            put("answer", rawPhrase.trim())
            put("created_at", System.currentTimeMillis())
        }
        val rowId = db.insertWithOnConflict(
            "learned_knowledge",
            null,
            values,
            SQLiteDatabase.CONFLICT_IGNORE
        )
        return if (rowId != -1L) "SAVED" else "ALREADY_EXISTS"
    }

    private fun findExactLearnedAnswer(queryNormalized: String): String? {
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery(
            "SELECT answer FROM learned_knowledge WHERE question_norm = ? LIMIT 1",
            arrayOf(queryNormalized)
        )
        cursor.use {
            if (it.moveToFirst()) return it.getString(0)
        }
        return null
    }

    private fun findSimilarLearnedAnswers(queryNormalized: String): List<String> {
        val queryWords = queryNormalized.split(" ")
            .filter { it.isNotBlank() && it != "marco" && it != "मार्को" }
            .toSet()
        if (queryWords.isEmpty()) return emptyList()

        val matches = mutableListOf<String>()
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery("SELECT question_norm, answer FROM learned_knowledge", null)
        cursor.use {
            while (it.moveToNext()) {
                val qNorm = it.getString(0)
                val ans = it.getString(1)
                val storedWords = qNorm.split(" ").filter { w -> w.isNotBlank() }.toSet()
                if (storedWords.isNotEmpty()) {
                    val overlap = queryWords.intersect(storedWords).size.toFloat()
                    val ratio = overlap / max(queryWords.size, storedWords.size).toFloat()
                    if (ratio >= 0.60f) {
                        matches.add(ans)
                    }
                }
            }
        }
        return matches.take(3)
    }

    private fun getBatteryInfoText(isEnglish: Boolean): String {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level < 0 || scale <= 0) {
            return if (isEnglish) "Sir... battery information is not available right now..."
            else "सर... बैटरी की जानकारी नहीं मिल सकी..."
        }
        val pct = (level * 100) / scale
        return if (isEnglish) "Sir... battery is at $pct percent..."
        else "सर... बैटरी अभी $pct प्रतिशत है..."
    }

    private fun sayCheckAndResult(checkMsg: String, resultMsg: String, isEnglish: Boolean) {
        runOnUiThread { statusText.text = "$checkMsg\n$resultMsg" }
        if (shouldSpeakOnce(resultMsg)) {
            speak("$checkMsg $resultMsg", speak = true, isEnglish = isEnglish)
        }
    }

    // यह फ़ंक्शन Bosch से सुने गए जुमले को कैप्चर करके लोकल में ढूँढने और जवाब देने के काम आएगा
    private fun processHeardUtterance(rawHeardInput: String) {
        if (!isBoschRunning) return
        if ((SystemClock.elapsedRealtime() - activityCreatedAtMs) < STARTUP_IGNORE_WINDOW_MS) {
            return
        }

        val rawHeard = rawHeardInput.trim()
        val spoken = rawHeard.lowercase(Locale.getDefault())
        if (spoken.isBlank()) return

        val isEnglish = looksEnglish(rawHeard)
        val normalized = normalizeText(rawHeard)

        // काम शुरू करने का आदेश
        val isStartWork = normalized.contains("kam shuru") || normalized.contains("kaam shuru") ||
            normalized.contains("काम शुरू") || normalized.contains("start work") ||
            normalized.contains("begin work") || normalized.contains("shuru karte")
        if (isStartWork && canRunCommand("start_work")) {
            isPausedByUser = false
            val reply = if (isEnglish) "Yes, sir... what are your orders... All systems are active..."
            else "यस सर... क्या हुक्म है... सारे सिस्टम एक्टिव हैं..."
            runOnUiThread { statusText.text = reply }
            if (shouldSpeakOnce(reply)) speak(reply, speak = true, isEnglish = isEnglish)
            resumeBoschListening(450L)
            return
        }

        // रुकने का आदेश
        val isPause = normalized.contains("ruko") || normalized.contains("रुको") ||
            normalized.contains("chup raho") || normalized.contains("pause") || normalized.contains("stop listening")
        if (isPause && canRunCommand("pause_marco")) {
            isPausedByUser = true
            pauseBoschListening()
            val reply = if (isEnglish) "Standing by, sir... Say start work whenever you need me..."
            else "ठीक है सर... मैं रुकता हूँ... ज़रूरत पड़ने पर काम शुरू करने को कहें..."
            runOnUiThread { statusText.text = reply }
            if (shouldSpeakOnce(reply)) speak(reply, speak = true, isEnglish = isEnglish)
            return
        }

        // समझाकर सवाल-जवाब सेव करना
        val teachPair = parseTeachStatement(rawHeard)
        if (teachPair != null && canRunCommand("teach_local")) {
            val saved = saveLearnedKnowledge(teachPair.first, teachPair.second)
            val reply = if (saved) {
                if (isEnglish) "Understood, sir... I have saved this in local memory..."
                else "जी सर... मैंने यह बात समझ ली है... और लोकल मेमोरी में जमा कर ली है..."
            } else {
                if (isEnglish) "Sir... I could not save that in local memory..."
                else "सर... यह बात लोकल मेमोरी में सेव नहीं हो सकी..."
            }
            runOnUiThread { statusText.text = "$reply\n[${teachPair.first} → ${teachPair.second}]" }
            if (shouldSpeakOnce(reply)) speak(reply, speak = true, isEnglish = isEnglish)
            return
        }

        // 500 मीटर अनुमति
        if (awaiting500mNetworkPermission) {
            val isNo = normalized.contains("nahi") || normalized.contains("nahin") || normalized.contains("नहीं") ||
                normalized.contains("no") || normalized.contains("mat") || normalized.contains("मत")
            val isYes = !isNo && (
                normalized.contains("haan") || normalized.contains("han") || normalized.contains("हाँ") ||
                    normalized.contains("yes") || normalized.contains("ok") || normalized.contains("okay") ||
                    normalized.contains("anumati") || normalized.contains("अनुमति") || normalized.contains("allow") ||
                    normalized.contains("kar do") || normalized.contains("कर दो") || normalized.contains("do it")
                )

            if (isYes && canRunCommand("perm_yes")) {
                val reply = handle500mPermissionResponse(isApproved = true, isEnglish = isEnglish)
                runOnUiThread { statusText.text = reply }
                if (shouldSpeakOnce(reply)) speak(reply, speak = true, isEnglish = isEnglish)
                return
            }
            if (isNo && canRunCommand("perm_no")) {
                val reply = handle500mPermissionResponse(isApproved = false, isEnglish = isEnglish)
                runOnUiThread { statusText.text = reply }
                if (shouldSpeakOnce(reply)) speak(reply, speak = true, isEnglish = isEnglish)
                return
            }
        }

        // घर सेव करना
        val isSaveHome = (normalized.contains("ghar") && (normalized.contains("save") || normalized.contains("mark") || normalized.contains("set") || normalized.contains("सेव") || normalized.contains("मार्क") || normalized.contains("करो"))) ||
            (normalized.contains("save") && (normalized.contains("home") || normalized.contains("place")))
        if (isSaveHome && canRunCommand("save_home")) {
            val checkMsg = if (isEnglish) "Checking location, sir..." else "सर... लोकेशन चेक की जा रही है..."
            val reply = markCurrentLocationAsHome(isEnglish)
            sayCheckAndResult(checkMsg, reply, isEnglish)
            return
        }

        // विज़िट्स
        val isMonthOnly = normalized.contains("mahine") || normalized.contains("mahina") ||
            normalized.contains("महीने") || normalized.contains("महीना") || normalized.contains("month")
        val isVisitsQuery = normalized.contains("kitni bar") || normalized.contains("kitni baar") ||
            normalized.contains("kab kab") || normalized.contains("kab-kab") ||
            normalized.contains("bahar gaya") || normalized.contains("bahar gaye") ||
            normalized.contains("visit") || normalized.contains("visits") ||
            normalized.contains("कब कब") || normalized.contains("कितनी बार") || normalized.contains("विज़िट") ||
            isMonthOnly
        if (isVisitsQuery && canRunCommand("visits")) {
            val checkMsg = if (isEnglish) "Checking records, sir..." else "सर... रिकॉर्ड चेक किया जा रहा है..."
            val reply = getVisitsSummaryReply(isEnglish, monthOnly = isMonthOnly)
            sayCheckAndResult(checkMsg, reply, isEnglish)
            return
        }

        // 500 मीटर / लोकेशन
        if ((normalized.contains("500") || normalized.contains("meter") || normalized.contains("मीटर") || normalized.contains("location") || normalized.contains("लोकेशन")) && canRunCommand("500m")) {
            val checkMsg = if (isEnglish) "Checking location, sir..." else "सर... लोकेशन चेक की जा रही है..."
            val reply = evaluate500MeterLocalRule(isEnglish)
            sayCheckAndResult(checkMsg, reply, isEnglish)
            return
        }

        // दिन
        val isDayQuery = normalized.contains("kaun sa din") || normalized.contains("kaunsa din") ||
            normalized.contains("kon sa din") || normalized.contains("konsa din") ||
            normalized.contains("कौन सा दिन") || normalized.contains("कौनसा दिन") ||
            normalized.contains("aaj ka din") || normalized.contains("आज का दिन") ||
            normalized.contains("what day") || normalized.contains("which day") || normalized.contains("day today")
        if (isDayQuery && canRunCommand("day")) {
            val reply = getCurrentDayText(isEnglish)
            runOnUiThread { statusText.text = reply }
            if (shouldSpeakOnce(reply)) speak(reply, speak = true, isEnglish = isEnglish)
            return
        }

        // तारीख
        val isDateQuery = normalized.contains("kya tarikh") || normalized.contains("kya tarik") ||
            normalized.contains("kaun si tarikh") || normalized.contains("konsi tarikh") ||
            normalized.contains("क्या तारीख") || normalized.contains("कौन सी तारीख") ||
            normalized.contains("aaj ki tarikh") || normalized.contains("आज की तारीख") ||
            normalized.contains("what date") || normalized.contains("date today")
        if (isDateQuery && canRunCommand("date")) {
            val reply = getCurrentDateText(isEnglish)
            runOnUiThread { statusText.text = reply }
            if (shouldSpeakOnce(reply)) speak(reply, speak = true, isEnglish = isEnglish)
            return
        }

        // टाइम पूरा होने की सूचना
        val isTimeUp = (normalized.contains("time") && normalized.contains("up")) ||
            (normalized.contains("टाइम") && normalized.contains("हो गया")) ||
            (normalized.contains("समय") && normalized.contains("हो गया")) ||
            normalized.contains("waqt ho gaya") || normalized.contains("वक्त हो गया")
        if (isTimeUp && canRunCommand("time_up")) {
            val reply = if (isEnglish) "Sir... your time is up..." else "सर... आपका टाइम हो गया है..."
            runOnUiThread { statusText.text = reply }
            if (shouldSpeakOnce(reply)) speak(reply, speak = true, isEnglish = isEnglish)
            return
        }

        // टाइम
        if (spoken.contains("time") || spoken.contains("टाइम") || spoken.contains("समय") || spoken.contains("वक्त") || spoken.contains("waqt")) {
            if (!canRunCommand("time")) return
            val currentTime = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            val checkMsg = if (isEnglish) "Checking the time, sir..." else "सर... टाइम चेक किया जा रहा है..."
            val reply = if (isEnglish) "Time is $currentTime, sir..." else "सर... अभी वक्त $currentTime हो रहा है..."
            sayCheckAndResult(checkMsg, reply, isEnglish)
            return
        }

        // बैटरी
        if ((spoken.contains("battery") || spoken.contains("बैटरी")) && canRunCommand("battery")) {
            val checkMsg = if (isEnglish) "Checking battery, sir..." else "सर... बैटरी चेक की जा रही है..."
            sayCheckAndResult(checkMsg, getBatteryInfoText(isEnglish), isEnglish)
            return
        }

        // अतिरिक्त ऑफ़लाइन बातचीत
        val extraReply = getExtraOfflineConversationReply(normalized, isEnglish)
        if (extraReply != null && canRunCommand("extra_chat")) {
            runOnUiThread { statusText.text = extraReply }
            if (shouldSpeakOnce(extraReply)) speak(extraReply, speak = true, isEnglish = isEnglish)
            return
        }

        // लोकल में ढूँढना: पहले पूरा मैच, फिर 60% मिलता-जुलता मैच
        val exactAnswer = findExactLearnedAnswer(normalized)
        if (exactAnswer != null && canRunCommand("learned_exact")) {
            runOnUiThread { statusText.text = exactAnswer }
            if (shouldSpeakOnce(exactAnswer)) speak(exactAnswer, speak = true, isEnglish = looksEnglish(exactAnswer))
            return
        }

        val similarAnswers = findSimilarLearnedAnswers(normalized)
        if (similarAnswers.isNotEmpty() && canRunCommand("learned_similar")) {
            val intro = if (isEnglish) similarMatchIntroEnglish else similarMatchIntroHindi
            val fullText = "$intro\n\n• " + similarAnswers.joinToString("\n• ")
            runOnUiThread { statusText.text = fullText }
            if (shouldSpeakOnce(intro)) speak(intro, speak = true, isEnglish = isEnglish)
            return
        }

        // नई बात को बिना डुप्लीकेट किए सेव करना और लोकल में न मिलने पर अपने डायलॉग से जवाब देना
        if (canRunCommand("record_or_not_found")) {
            recordSpokenPhraseIfNew(rawHeard, normalized)
            val fallbackReply = if (isEnglish) notFoundDialogueEnglish else notFoundDialogueHindi
            runOnUiThread { statusText.text = "$fallbackReply\n[सुना गया: $rawHeard]" }
            if (shouldSpeakOnce(fallbackReply)) speak(fallbackReply, speak = true, isEnglish = isEnglish)
        }
    }

    private fun getExtraOfflineConversationReply(norm: String, isEnglish: Boolean): String? {
        if (norm.contains("offline") || norm.contains("ऑफलाइन") || norm.contains("नेटवर्क") || norm.contains("internet")) {
            return if (isEnglish) "Yes, sir... I am running in offline mode using Bosch and local database..."
            else "जी सर... मैं ऑफ़लाइन मोड में Bosch और लोकल डेटाबेस के साथ काम कर रहा हूँ..."
        }
        if (norm.contains("madad") || norm.contains("मदद") || norm.contains("help") || norm.contains("kya kar sakte")) {
            return if (isEnglish) "Sir... I can check time and battery, save home, track 500 meters, show visit history, and check local memory..."
            else "सर... मैं टाइम और बैटरी बता सकता हूँ... घर सेव कर सकता हूँ... 500 मीटर दूरी देख सकता हूँ... विज़िट रिकॉर्ड बता सकता हूँ... और लोकल मेमोरी से जवाब ढूँढ सकता हूँ..."
        }
        if (norm.contains("shukriya") || norm.contains("dhanyawad") || norm.contains("शुक्रिया") || norm.contains("धन्यवाद") || norm.contains("thank you") || norm.contains("thanks")) {
            return if (isEnglish) "You are welcome, sir... Always ready for your command..."
            else "आपका स्वागत है सर... मैं हमेशा आपके आदेश के लिए तैयार हूँ..."
        }
        if (norm.contains("good morning") || norm.contains("suprabhat") || norm.contains("सुप्रभात")) {
            return if (isEnglish) "Good morning, sir... All systems are active..."
            else "सुप्रभात सर... सभी सिस्टम एक्टिव हैं..."
        }
        if (norm.contains("good night") || norm.contains("shubh ratri") || norm.contains("शुभ रात्रि")) {
            return if (isEnglish) "Good night, sir... Local memory and records remain safe..."
            else "शुभ रात्रि सर... लोकल मेमोरी और रिकॉर्ड सुरक्षित हैं..."
        }
        if (norm.contains("kaun ho") || norm.contains("who are you") || norm.contains("tumhara naam") || norm.contains("आपका नाम")) {
            return if (isEnglish) startupEnglish else startupHindi
        }
        return null
    }

    override fun onResult(hypothesis: String?) {
        if (!isBoschRunning || isMarcoSpeaking || isPausedByUser) return
        val heard = extractHeardText(hypothesis)
        if (heard.isNotBlank()) processHeardUtterance(heard)
    }

    override fun onFinalResult(hypothesis: String?) {
        if (!isBoschRunning || isMarcoSpeaking || isPausedByUser) return
        val heard = extractHeardText(hypothesis)
        if (heard.isNotBlank()) processHeardUtterance(heard)
    }

    override fun onPartialResult(hypothesis: String?) {}

    override fun onError(exception: Exception?) {
        val reason = exception?.message?.takeIf { it.isNotBlank() } ?: "अज्ञात त्रुटि"
        reportBoschFailure("बॉक्स (Vosk) में समस्या आई — वजह: $reason")
    }

    override fun onTimeout() {
        if (!isActivityDestroyed && isBoschRunning && !isMarcoSpeaking && !isPausedByUser) {
            try {
                speechService?.startListening(this)
            } catch (_: Exception) {
            }
        }
    }

    fun speak(text: String, speak: Boolean = true, isEnglish: Boolean = false) {
        if (!speak || text.isBlank() || isActivityDestroyed) return
        isMarcoSpeaking = true
        pauseBoschListening()

        val hasElevenLabsKey = useElevenLabs &&
            elevenLabsApiKey.isNotBlank() &&
            elevenLabsApiKey != "YOUR_ELEVENLABS_API_KEY"

        if (hasElevenLabsKey) {
            speakOnlineElevenLabs(text, isEnglish)
        } else {
            speakOfflineCalm(text, isEnglish)
        }
    }

    private fun speakOfflineCalm(text: String, isEnglish: Boolean) {
        runOnUiThread {
            if (!ttsReady || text.isBlank()) {
                isMarcoSpeaking = false
                resumeBoschListening(RESUME_LISTEN_DELAY_MS)
                return@runOnUiThread
            }
            configureTtsLanguage(isEnglish)
            tts?.setSpeechRate(0.78f)
            tts?.setPitch(0.95f)
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "MarcoCalmUtterance")
        }
    }

    private fun speakOnlineElevenLabs(text: String, isEnglish: Boolean) {
        Thread {
            try {
                val endpoint = URL("https://api.elevenlabs.io/v1/text-to-speech/$elevenLabsVoiceId")
                val conn = (endpoint.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("xi-api-key", elevenLabsApiKey)
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "audio/mpeg")
                }
                val payload = JSONObject().apply {
                    put("text", text)
                    put("model_id", "eleven_multilingual_v2")
                }.toString()

                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val tempFile = File(cacheDir, "marco_reply.mp3")
                    conn.inputStream.use { input ->
                        FileOutputStream(tempFile).use { output -> input.copyTo(output) }
                    }
                    runOnUiThread { playMp3File(tempFile, text, isEnglish) }
                } else {
                    speakOfflineCalm(text, isEnglish)
                }
                conn.disconnect()
            } catch (_: Exception) {
                speakOfflineCalm(text, isEnglish)
            }
        }.start()
    }

    private fun playMp3File(file: File, fallbackText: String, isEnglish: Boolean) {
        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    isMarcoSpeaking = false
                    resumeBoschListening(RESUME_LISTEN_DELAY_MS)
                }
                setOnErrorListener { _, _, _ ->
                    isMarcoSpeaking = false
                    speakOfflineCalm(fallbackText, isEnglish)
                    true
                }
                prepare()
                start()
            }
        } catch (_: Exception) {
            isMarcoSpeaking = false
            speakOfflineCalm(fallbackText, isEnglish)
        }
    }

    override fun onDestroy() {
        isActivityDestroyed = true
        isBoschRunning = false
        isMarcoSpeaking = false
        mainHandler.removeCallbacksAndMessages(null)
        try {
            speechService?.stop()
            speechService?.shutdown()
            recognizer?.close()
            voskModel?.close()
        } catch (_: Exception) {
        }
        mediaPlayer?.release()
        tts?.stop()
        tts?.shutdown()
        tts = null
        dbHelper.close()
        super.onDestroy()
    }

    class MarcoDatabaseHelper(context: Context) :
        SQLiteOpenHelper(context, "marco_local.db", null, 1) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS home_location (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    lat REAL NOT NULL,
                    lng REAL NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS visits (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    place_name TEXT,
                    lat REAL,
                    lng REAL,
                    visited_at INTEGER NOT NULL,
                    visit_count INTEGER DEFAULT 1,
                    summary TEXT
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS learned_knowledge (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    question_norm TEXT UNIQUE NOT NULL,
                    answer TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS home_location")
            db.execSQL("DROP TABLE IF EXISTS visits")
            db.execSQL("DROP TABLE IF EXISTS learned_knowledge")
            onCreate(db)
        }
    }
}
