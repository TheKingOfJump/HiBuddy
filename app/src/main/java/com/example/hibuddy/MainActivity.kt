package com.example.hibuddy

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.Camera
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private val MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
    private val PERMISSION_REQUEST_CODE = 1001
    private val PREF_KEY_NAME = "user_" + "token_secret"
    private val UPDATE_REPO = "TheKingOfJump/HiBuddy"
    private val WAKE_PHRASES = listOf(
        "hibuddy", "haibuddy", "heibuddy", "aibuddy", "hibadi", "aibadi", "eibadi",
        "haibadi", "hibaddy", "aibaddy", "hibody", "aibody", "haibody", "eibody",
        "hibudi", "aibudi", "haibudi", "ebadi", "aibady",
        "ibody", "ibudi", "ibadi", "ibodi", "ebadi", "aibada", "haibada"
    )
    private val PREF_VOICE = "voice_name"
    private val PREF_WAKE = "wake_enabled"
    private val PREF_MODEL = "live_model"
    private val PREF_LOOSE_UPDATE = "update_loose_check"
    private val MAX_TRANSCRIPT_CHARS = 6000
    private val WAKE_TARGETS = listOf("hibuddy", "aibuddy", "hibadi", "aibadi", "hibodi", "aibodi")
    private val VOICES = listOf(
        "Aoede", "Zephyr", "Puck", "Charon", "Kore", "Fenrir", "Leda", "Orus",
        "Callirrhoe", "Autonoe", "Enceladus", "Iapetus", "Umbriel", "Algieba",
        "Despina", "Erinome", "Algenib", "Rasalgethi", "Laomedeia", "Achernar",
        "Alnilam", "Schedar", "Gacrux", "Pulcherrima", "Achird",
        "Zubenelgenubi", "Vindemiatrix", "Sadachbia", "Sadaltager", "Sulafat"
    )

    private var webSocket: WebSocket? = null
    private var isConnected = false
    private var isRecording = false
    private var isSessionReady = false
    private var isSessionStarting = false

    private lateinit var statusText: TextView
    private lateinit var etApiKey: EditText
    private lateinit var surfaceView: SurfaceView
    private lateinit var tvTranscript: TextView
    private lateinit var transcriptScroll: ScrollView
    private lateinit var etMessage: EditText
    private lateinit var spVoice: Spinner
    private var voiceName = "Aoede"
    private lateinit var cbWake: CheckBox
    private lateinit var screenChat: LinearLayout
    private lateinit var screenCamera: LinearLayout
    private lateinit var screenSettings: LinearLayout
    private lateinit var btnOpenCamera: Button
    private lateinit var btnOpenSettings: Button
    private lateinit var btnCloseCamera: Button
    private lateinit var btnCloseSettings: Button
    @Volatile
    private var cameraVisible = false
    private lateinit var btnNotes: Button
    private lateinit var btnUpdate: Button
    private var camera: Camera? = null
    private var lastFrameJpeg: ByteArray? = null

    private val transcript = StringBuilder()
    private val transcriptHandler = Handler(Looper.getMainLooper())
    private var transcriptRefreshScheduled = false
    private var frameExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val transcriptRefresh = Runnable {
        transcriptRefreshScheduled = false
        renderTranscript()
    }
    private var transcriptSpeaker: String? = null

    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile
    private var pendingFrame = false
    @Volatile
    private var currentModel = MODEL
    private var summarizedLength = 0
    private var wakeMode = false
    private var wakeListening = false
    private var wakeRestartDelay = 800L
    private val wakeHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var pendingText: String? = null
    @Volatile
    private var destroyed = false
    private var latestVersionCode: Int? = null
    private var setupAttempt = 0
    @Volatile
    private var lastAudioChunkAt = 0L
    @Volatile
    private var lastPlaybackAt = 0L
    @Volatile
    private var playbackRunning = false
    private val playbackQueue = java.util.concurrent.LinkedBlockingQueue<String>()
    private var lastFrameEncodedAt = 0L

    private val INPUT_SAMPLE_RATE = 16000
    private val OUTPUT_SAMPLE_RATE = 24000
    private var audioTrack: AudioTrack? = null

    private val videoHandler = Handler(Looper.getMainLooper())
    private val videoRunnable = object : Runnable {
        override fun run() {
            if (isConnected) {
                sendCameraFrame()
                videoHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
        if (prefs.getInt("last_version", 0) != currentVersionCode()) {
            prefs.edit()
                .putInt("last_version", currentVersionCode())
                .putBoolean("start_failed", false)
                .commit()
        }
        val previousStage = prefs.getString("last_stage", null)
        val previousFailed = prefs.getBoolean("start_failed", false)
        markStart("inizio")
        installCrashLogger()
        if (previousFailed) {
            showSafeMode(previousStage ?: "sconosciuto")
            return
        }
        try {
            initUi()
            showLastCrashIfAny()
            markStart("avvio completato")
            prefs.edit().putBoolean("start_failed", false).commit()
        } catch (t: Throwable) {
            prefs.edit().putBoolean("start_failed", true).commit()
            showFatalError(t)
        }
    }

    private fun markStart(stage: String) {
        getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
            .edit().putString("last_stage", stage).commit()
    }

    private fun showSafeMode(stage: String) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        val crashText = try {
            File(filesDir, "last_crash.txt").readText()
        } catch (t: Throwable) {
            ""
        }
        container.addView(TextView(this).apply {
            text = "L'avvio precedente si e' interrotto durante: $stage\n\n" +
                "L'app e' partita in modalita' sicura, senza fotocamera e senza controllo aggiornamenti. " +
                "Premi il pulsante per riprovare l'avvio normale.\n\n" +
                (if (crashText.isBlank()) "" else "Dettaglio:\n$crashText")
            setTextColor(Color.WHITE)
            textSize = 12f
            setTextIsSelectable(true)
        })
        container.addView(Button(this).apply {
            text = "Riprova avvio normale"
            setOnClickListener {
                getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
                    .edit().putBoolean("start_failed", false).commit()
                recreate()
            }
        })
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(container)
        }
        setContentView(scroll)
    }

    private fun initUi() {
        setContentView(R.layout.activity_main)
        statusText = findViewById(R.id.statusText)
        etApiKey = findViewById(R.id.etApiKey)
        surfaceView = findViewById(R.id.cameraPreview)
        tvTranscript = findViewById(R.id.tvTranscript)
        transcriptScroll = findViewById(R.id.transcriptScroll)
        etMessage = findViewById(R.id.etMessage)
        spVoice = findViewById(R.id.spVoice)
        cbWake = findViewById(R.id.cbWake)
        screenChat = findViewById(R.id.screenChat)
        screenCamera = findViewById(R.id.screenCamera)
        screenSettings = findViewById(R.id.screenSettings)
        btnOpenCamera = findViewById(R.id.btnOpenCamera)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)
        btnCloseCamera = findViewById(R.id.btnCloseCamera)
        btnCloseSettings = findViewById(R.id.btnCloseSettings)
        btnNotes = findViewById(R.id.btnNotes)
        btnUpdate = findViewById(R.id.btnUpdate)

        val versionLabel = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (t: Throwable) {
            "?"
        }

        val prefs = getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)

        val voiceAdapter = ArrayAdapter(this, R.layout.spinner_item, VOICES)
        voiceAdapter.setDropDownViewResource(R.layout.spinner_item)
        spVoice.adapter = voiceAdapter
        voiceName = prefs.getString(PREF_VOICE, "Aoede") ?: "Aoede"
        spVoice.setSelection(VOICES.indexOf(voiceName).coerceAtLeast(0))
        spVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                voiceName = VOICES[position]
                prefs.edit().putString(PREF_VOICE, voiceName).apply()
                if (isConnected) updateStatus("Voce $voiceName: vale dalla prossima sessione")
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val savedKey = prefs.getString(PREF_KEY_NAME, "") ?: ""
        if (savedKey.isNotEmpty()) {
            etApiKey.setText(savedKey)
            updateStatus("Pronto v$versionLabel (chiave salvata)")
        } else {
            updateStatus("Inserisci e salva la tua API Key in alto (v$versionLabel)")
        }

        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            val newKey = etApiKey.text.toString().trim()
            if (newKey.isNotEmpty()) {
                prefs.edit().putString(PREF_KEY_NAME, newKey).apply()
                updateStatus("API Key salvata sul telefono!")
            } else {
                updateStatus("Campo vuoto: incolla una chiave valida")
            }
        }

        checkAndRequestPermissions()
        setupAudioOutput()
        debugLog(
            "motore vocale: " +
                (if (SpeechRecognizer.isRecognitionAvailable(this)) "disponibile" else "ASSENTE sul telefono")
        )

        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            if (!hasRequiredPermissions()) {
                checkAndRequestPermissions()
                return@setOnClickListener
            }
            if (!isConnected) startSession() else stopSession()
        }

        findViewById<Button>(R.id.btnSendFrame).setOnClickListener {
            sendCameraFrame(true)
        }

        cbWake.isChecked = prefs.getBoolean(PREF_WAKE, true)
        wakeMode = cbWake.isChecked
        cbWake.setOnCheckedChangeListener { _, isChecked ->
            wakeMode = isChecked
            prefs.edit().putBoolean(PREF_WAKE, isChecked).apply()
            if (isChecked) {
                startWakeListening()
            } else {
                stopWakeListening()
                updateStatus("Ascolto \"HiBuddy\" disattivato")
            }
        }
        if (wakeMode) maybeResumeWake()

        findViewById<Button>(R.id.btnSendText).setOnClickListener { sendTextMessage() }
        etMessage.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTextMessage()
                true
            } else {
                false
            }
        }

        btnOpenCamera.setOnClickListener { showSection(screenCamera) }
        btnCloseCamera.setOnClickListener { showSection(screenChat) }
        btnOpenSettings.setOnClickListener { showSection(screenSettings) }
        btnCloseSettings.setOnClickListener { showSection(screenChat) }
        btnNotes.setOnClickListener { showNotes() }

        btnUpdate.setOnClickListener {
            if (latestVersionCode != null) {
                downloadAndInstallUpdate()
                return@setOnClickListener
            }
            updateStatus("Controllo aggiornamenti...")
            thread {
                val latest = findLatestVersion()
                runOnUiThread {
                    if (latest == null) {
                        updateStatus("Controllo aggiornamenti non riuscito: rete o certificati")
                    } else if (latest <= currentVersionCode()) {
                        updateStatus("Hai gia' la versione piu' recente")
                    } else {
                        latestVersionCode = latest
                        btnUpdate.text = "Aggiorna a $latest"
                        downloadAndInstallUpdate()
                    }
                }
            }
        }

        checkForUpdate()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun hasRequiredPermissions(): Boolean {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        return mic && cam
    }

    private fun checkAndRequestPermissions() {
        if (!hasRequiredPermissions()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA),
                PERMISSION_REQUEST_CODE
            )
        } else {
            setupCamera()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE && hasRequiredPermissions()) {
            setupCamera()
            updateStatus("Permessi concessi! Pronto.")
            maybeResumeWake()
        } else {
            updateStatus("Permessi Microfono/Fotocamera necessari")
        }
    }

    private fun enterVoiceSession() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.isSpeakerphoneOn = true
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun leaveVoiceSession() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun startSession() {
        val prefs = getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
        val userToken = prefs.getString(PREF_KEY_NAME, "")?.trim() ?: ""
        if (userToken.isEmpty()) {
            updateStatus("Inserisci e salva prima la API Key in alto")
            return
        }

        enterVoiceSession()
        if (audioTrack == null) setupAudioOutput()
        setupAttempt = 0
        isSessionStarting = true
        stopWakeListening()
        rememberSessionTail()
        summarizeSession()
        summarizedLength = 0
        clearTranscript()
        val model = presetModel()
        updateStatus("Apro la sessione con ${model.removePrefix("models/")}...")
        connectWebSocket(userToken, model)
    }

    private fun presetModel(): String {
        val saved = getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
            .getString(PREF_MODEL, null)
        return if (saved.isNullOrBlank()) MODEL else saved
    }

    private fun pickFallbackModel(token: String, current: String): String? {
        return try {
            val client = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            val url = "https://generativelanguage.googleapis.com/v1beta/models?key=$token&pageSize=1000"
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val models = JSONObject(body).optJSONArray("models") ?: return null
                val candidates = mutableListOf<String>()
                for (i in 0 until models.length()) {
                    val entry = models.getJSONObject(i)
                    val methods = entry.optJSONArray("supportedGenerationMethods") ?: continue
                    val name = entry.optString("name")
                    var live = false
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "bidiGenerateContent") live = true
                    }
                    if (live && !name.contains("translate") && !name.contains("transcribe")) {
                        candidates.add(name)
                    }
                }
                candidates.firstOrNull { it != current && it.contains("native-audio") }
                    ?: candidates.firstOrNull { it != current && it.contains("-live") }
                    ?: candidates.firstOrNull { it != current }
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun connectWebSocket(
        userToken: String,
        model: String,
        apiVersion: String = "v1beta",
        minimalSetup: Boolean = false
    ) {
        val wsUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.$apiVersion" +
            ".GenerativeService.BidiGenerateContent?key=$userToken"

        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        currentModel = model
        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                try {
                    isConnected = true
                    isSessionStarting = false
                    updateStatus("Configuro ${model.removePrefix("models/")}...")
                    debugLog("connessione aperta ($apiVersion)")
                    sendInitialSetup(ws, model, minimalSetup)
                    videoHandler.postDelayed({
                        if (isSessionReady) return@postDelayed
                        setupAttempt++
                        when (setupAttempt) {
                            1 -> {
                                debugLog("nessuna risposta: riprovo con v1alpha")
                                closeQuietly(ws)
                                connectWebSocket(userToken, model, "v1alpha", false)
                            }
                            2 -> {
                                debugLog("nessuna risposta: riprovo con configurazione minima")
                                closeQuietly(ws)
                                connectWebSocket(userToken, model, "v1alpha", true)
                            }
                            else -> {
                                debugLog("nessuna risposta nemmeno con la configurazione minima")
                                updateStatus("Il modello non risponde: cerco un'alternativa...")
                                thread {
                                    val fallback = pickFallbackModel(userToken, model)
                                    if (fallback == null) {
                                        updateStatus("Nessun modello Live utilizzabile con questa chiave")
                                    } else {
                                        getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
                                            .edit().remove(PREF_MODEL).apply()
                                        runOnUiThread {
                                            debugLog("provo ${fallback.removePrefix("models/")}")
                                            setupAttempt = 0
                                            connectWebSocket(userToken, fallback)
                                        }
                                    }
                                }
                            }
                        }
                    }, 10000L)
                } catch (t: Throwable) {
                    debugLog("errore all'apertura: ${t.message}")
                    updateStatus("Errore avvio sessione: ${t.message}")
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                logServerMessage(text)
                try {
                    handleServerMessage(text)
                } catch (t: Throwable) {
                    debugLog("errore lettura risposta: ${t.message}")
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                val text = bytes.utf8()
                logServerMessage(text)
                try {
                    handleServerMessage(text)
                } catch (t: Throwable) {
                    debugLog("errore lettura risposta: ${t.message}")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                isConnected = false
                isRecording = false
                isSessionReady = false
                isSessionStarting = false
                videoHandler.removeCallbacks(videoRunnable)
                updateStatus("Errore: ${t.message}")
                debugLog("connessione fallita: ${t.message} (http ${response?.code ?: "-"})")
                val body = try {
                    response?.body?.string()
                } catch (e: Throwable) {
                    null
                }
                if (!body.isNullOrBlank()) debugLog("dettaglio: " + body.take(400))
                maybeResumeWake()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                isConnected = false
                isRecording = false
                isSessionReady = false
                isSessionStarting = false
                videoHandler.removeCallbacks(videoRunnable)
                updateStatus("Disconnesso ($reason)")
                debugLog("chiuso dal server: $code $reason")
                maybeResumeWake()
            }
        })
    }

    private fun closeQuietly(ws: WebSocket) {
        try {
            ws.close(1000, "retry")
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun logServerMessage(text: String) {
        if (text.contains("inlineData")) {
            if (!isSessionReady) debugLog("server: audio (${text.length} caratteri)")
        } else {
            debugLog("server: " + text.take(400))
        }
    }

    private fun stopSession() {
        isConnected = false
        isRecording = false
        isSessionReady = false
        isSessionStarting = false
        videoHandler.removeCallbacks(videoRunnable)
        webSocket?.close(1000, "Chiusura utente")
        webSocket = null
        playbackRunning = false
        playbackQueue.clear()
        audioTrack?.pause()
        audioTrack?.flush()
        audioTrack?.release()
        audioTrack = null
        leaveVoiceSession()
        rememberSessionTail()
        summarizeSession()
        updateStatus("Sessione terminata")
        maybeResumeWake()
    }
    private fun sendInitialSetup(ws: WebSocket, model: String, minimal: Boolean = false) {
        val setup = JSONObject().apply {
            put("model", model)
            if (!minimal) {
                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", voiceName)
                            })
                        })
                    })
                })
                put("tools", JSONArray()
                    .put(JSONObject().apply {
                        put("functionDeclarations", JSONArray()
                            .put(
                                toolDeclaration(
                                    "aggiungi_elemento",
                                    "Aggiunge un elemento a una lista salvata, per esempio la lista della spesa.",
                                    listOf(
                                        "lista" to "Nome della lista, per esempio spesa",
                                        "elemento" to "Cosa aggiungere"
                                    )
                                )
                            )
                            .put(
                                toolDeclaration(
                                    "leggi_lista",
                                    "Legge il contenuto di una lista salvata.",
                                    listOf("lista" to "Nome della lista, per esempio spesa")
                                )
                            )
                            .put(
                                toolDeclaration(
                                    "rimuovi_elemento",
                                    "Toglie un elemento da una lista salvata.",
                                    listOf(
                                        "lista" to "Nome della lista",
                                        "elemento" to "Elemento da togliere"
                                    )
                                )
                            )
                            .put(
                                toolDeclaration(
                                    "ricorda",
                                    "Salva per sempre un fatto importante sull'utente: nome, gusti, famiglia, appuntamenti.",
                                    listOf("testo" to "Il fatto da ricordare, in una frase breve")
                                )
                            )
                            .put(
                                toolDeclaration(
                                    "cosa_ricordi",
                                    "Elenca i fatti salvati in memoria.",
                                    emptyList()
                                )
                            )
                            .put(
                                toolDeclaration(
                                    "dimentica",
                                    "Cancella dalla memoria un fatto che contiene il testo indicato.",
                                    listOf("testo" to "Parte del fatto da dimenticare")
                                )
                            )
                            .put(
                                toolDeclaration(
                                    "svuota_lista",
                                    "Svuota completamente una lista salvata.",
                                    listOf("lista" to "Nome della lista")
                                )
                            )
                            .put(
                                toolDeclaration(
                                    "elenca_liste",
                                    "Elenca i nomi di tutte le liste salvate.",
                                    emptyList()
                                )
                            )
                        )
                    })
                    .put(JSONObject().apply {
                        put("googleSearch", JSONObject())
                    })
                )
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", systemInstructionText())
                    }))
                })
            } else {
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                })
            }
        }
        val payload = JSONObject().put("setup", setup)
        debugLog("setup: " + payload.toString().take(220))
        val sent = ws.send(payload.toString())
        debugLog(if (sent) "setup inviato (voce $voiceName)" else "INVIO SETUP FALLITO")
    }

    private fun startAudioStreaming() {
        isRecording = true
        thread {
            try {
            val minBuffer = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return@thread
            }
            val bufferSize = if (minBuffer > 0) minBuffer else INPUT_SAMPLE_RATE
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )

            val echoCanceller = try {
                AcousticEchoCanceler.create(recorder.audioSessionId)
            } catch (t: Throwable) {
                null
            }
            try {
                echoCanceller?.enabled = true
            } catch (t: Throwable) {
                t.printStackTrace()
            }
            debugLog(
                "cancellazione eco: " +
                    (if (AcousticEchoCanceler.isAvailable()) "attiva" else "non disponibile sul telefono")
            )

            val buffer = ByteArray(bufferSize)
            recorder.startRecording()

            while (isRecording && isConnected) {
                val read = recorder.read(buffer, 0, buffer.size)
                val now = SystemClock.elapsedRealtime()
                // Keep the microphone shut until the speaker has actually finished,
                // otherwise HiBuddy transcribes its own voice as if it were the user.
                val modelIsTalking = playbackQueue.isNotEmpty() ||
                    now - lastPlaybackAt < 2500L ||
                    now - lastAudioChunkAt < 800L
                if (read > 0 && !modelIsTalking) {
                    val base64Audio = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                    val msg = JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("audio", JSONObject().apply {
                                put("mimeType", "audio/pcm;rate=16000")
                                put("data", base64Audio)
                            })
                        })
                    }
                    webSocket?.send(msg.toString())
                }
            }
            try {
                recorder.stop()
                recorder.release()
                echoCanceller?.release()
            } catch (t: Throwable) {
                t.printStackTrace()
            }
            } catch (t: Throwable) {
                isRecording = false
                updateStatus("Errore microfono: ${t.message}")
            }
        }
    }

    private fun handleServerMessage(jsonString: String) {
        try {
            val json = JSONObject(jsonString)

            if (json.has("setupComplete")) {
                isSessionReady = true
                getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
                    .edit().putString(PREF_MODEL, currentModel).apply()
                updateStatus("Connesso! Parla pure...")
                startAudioStreaming()
                if (cameraVisible) videoHandler.post(videoRunnable)
                val pending = pendingText
                if (pending != null) {
                    pendingText = null
                    appendUserText(pending)
                    sendClientText(pending)
                }
                if (pendingFrame) {
                    pendingFrame = false
                    sendCameraFrame(true)
                }
                return
            }

            val apiError = json.optJSONObject("error")
            if (apiError != null) {
                updateStatus("Errore API: ${apiError.optString("message")}")
                return
            }

            val toolCall = json.optJSONObject("toolCall")
            if (toolCall != null) {
                handleToolCall(toolCall)
                return
            }

            val serverContent = json.optJSONObject("serverContent") ?: return

            serverContent.optJSONObject("inputTranscription")?.optString("text")?.let {
                if (it.isNotEmpty()) appendTranscript("Tu", it)
            }
            serverContent.optJSONObject("outputTranscription")?.optString("text")?.let {
                if (it.isNotEmpty()) appendTranscript("HiBuddy", it)
            }

            if (serverContent.optBoolean("interrupted", false)) {
                playbackQueue.clear()
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.play()
                return
            }

            val modelTurn = serverContent.optJSONObject("modelTurn") ?: return
            val parts = modelTurn.optJSONArray("parts") ?: return

            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                val inlineData = part.optJSONObject("inlineData")
                if (inlineData != null) {
                    val mimeType = inlineData.optString("mimeType")
                    if (mimeType.startsWith("audio/pcm")) {
                        lastAudioChunkAt = SystemClock.elapsedRealtime()
                        if (playbackQueue.size > 400) playbackQueue.clear()
                        playbackQueue.offer(inlineData.getString("data"))
                    }
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun sendCameraFrame(manual: Boolean = false) {
        val jpegData = lastFrameJpeg
        if (jpegData == null) {
            if (manual) updateStatus("La fotocamera si sta avviando: riprova tra un secondo")
            return
        }
        if (!cameraVisible) return
        if (!isConnected || !isSessionReady) {
            if (manual) {
                pendingFrame = true
                updateStatus("Apro la sessione e invio la foto...")
                if (!isSessionStarting) startSession()
            }
            return
        }

        val base64Img = Base64.encodeToString(jpegData, Base64.NO_WRAP)
        val msg = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("video", JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("data", base64Img)
                })
            })
        }
        webSocket?.send(msg.toString())
        if (manual) {
            updateStatus("Foto inviata (${jpegData.size / 1024} KB)")
            videoHandler.postDelayed({
                if (isSessionReady && isConnected) {
                    sendClientText("Guarda la foto che ti ho appena inviato e dimmi in una frase cosa vedi.")
                }
            }, 400L)
        }
    }

    // AudioTrack.Builder and AudioFormat.Builder only exist from Android 6.0 (API 23);
    // the plain constructor below works on every supported Android version.
    @Suppress("DEPRECATION")
    private fun setupAudioOutput() {
        try {
            val minBuffer = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(if (minBuffer > 0) minBuffer * 4 else 0, OUTPUT_SAMPLE_RATE * 2)
            audioTrack = AudioTrack(
                AudioManager.STREAM_MUSIC,
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
                AudioTrack.MODE_STREAM
            )
            audioTrack?.play()
            startPlaybackThread()
        } catch (t: Throwable) {
            audioTrack = null
            updateStatus("Audio in uscita non disponibile: ${t.message}")
        }
    }

    private fun startPlaybackThread() {
        if (playbackRunning) return
        playbackRunning = true
        thread {
            while (playbackRunning) {
                val data = try {
                    playbackQueue.poll(300, TimeUnit.MILLISECONDS)
                } catch (t: Throwable) {
                    null
                } ?: continue
                val track = audioTrack ?: continue
                try {
                    val bytes = Base64.decode(data, Base64.DEFAULT)
                    val written = track.write(bytes, 0, bytes.size)
                    lastPlaybackAt = SystemClock.elapsedRealtime()
                    if (written < 0) debugLog("errore scrittura audio: $written")
                } catch (t: Throwable) {
                    t.printStackTrace()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun setupCamera() {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                try {
                    camera = Camera.open()
                    camera?.setDisplayOrientation(90)
                    camera?.setPreviewDisplay(holder)
                    camera?.setPreviewCallback { data, cam ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastFrameEncodedAt < 900L) return@setPreviewCallback
                        lastFrameEncodedAt = now
                        val width: Int
                        val height: Int
                        try {
                            val size = cam.parameters.previewSize
                            width = size.width
                            height = size.height
                        } catch (t: Throwable) {
                            return@setPreviewCallback
                        }
                        val copy = data.copyOf()
                        try {
                            frameExecutor.execute {
                                try {
                                    val yuv = YuvImage(copy, ImageFormat.NV21, width, height, null)
                                    val out = ByteArrayOutputStream()
                                    yuv.compressToJpeg(Rect(0, 0, width, height), 55, out)
                                    lastFrameJpeg = out.toByteArray()
                                } catch (t: Throwable) {
                                    t.printStackTrace()
                                }
                            }
                        } catch (t: Throwable) {
                            t.printStackTrace()
                        }
                    }
                    camera?.startPreview()
                } catch (t: Throwable) {
                    updateStatus("Errore fotocamera: ${t.message}")
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                try {
                    camera?.stopPreview()
                    camera?.release()
                } catch (t: Throwable) {
                    t.printStackTrace()
                }
                camera = null
            }
        })
    }

    private fun memoryFile() = File(filesDir, "memoria.json")

    private fun loadMemory(): JSONObject {
        return try {
            val file = memoryFile()
            if (file.exists()) JSONObject(file.readText()) else JSONObject()
        } catch (t: Throwable) {
            JSONObject()
        }
    }

    private fun saveMemory(memory: JSONObject) {
        try {
            memoryFile().writeText(memory.toString())
        } catch (t: Throwable) {
            debugLog("errore salvataggio memoria: ${t.message}")
        }
    }

    private fun addFact(text: String): String {
        val fact = text.trim()
        if (fact.isEmpty()) return "Nessun fatto da salvare"
        val memory = loadMemory()
        val facts = memory.optJSONArray("fatti") ?: JSONArray()
        for (i in 0 until facts.length()) {
            if (facts.optString(i).equals(fact, ignoreCase = true)) return "Lo sapevo gia': $fact"
        }
        facts.put(fact)
        try {
            memory.put("fatti", facts)
        } catch (t: Throwable) {
            return "Errore nel salvataggio"
        }
        saveMemory(memory)
        return "Ricordato: $fact"
    }

    private fun readFacts(): String {
        val facts = loadMemory().optJSONArray("fatti")
        if (facts == null || facts.length() == 0) return "Non ho ancora nulla in memoria"
        val builder = StringBuilder()
        for (i in 0 until facts.length()) {
            if (i > 0) builder.append("; ")
            builder.append(facts.optString(i))
        }
        return builder.toString()
    }

    private fun forgetFact(text: String): String {
        val needle = text.trim().lowercase()
        if (needle.isEmpty()) return "Nessun fatto indicato"
        val memory = loadMemory()
        val facts = memory.optJSONArray("fatti") ?: return "Non ho nulla in memoria"
        val kept = JSONArray()
        var removed = 0
        for (i in 0 until facts.length()) {
            val fact = facts.optString(i)
            if (fact.lowercase().contains(needle)) removed++ else kept.put(fact)
        }
        if (removed == 0) return "Non trovato in memoria: $text"
        try {
            memory.put("fatti", kept)
        } catch (t: Throwable) {
            return "Errore nella cancellazione"
        }
        saveMemory(memory)
        return "Dimenticato ($removed)"
    }

    // The Live API keeps no context between connections: the tail of each
    // conversation is stored so the next session can pick it up again.
    private fun rememberSessionTail() {
        val text = transcript.toString().trim()
        if (text.length < 40) return
        val tail = if (text.length > 800) text.substring(text.length - 800) else text
        val memory = loadMemory()
        try {
            memory.put("ultima_sessione", tail)
        } catch (t: Throwable) {
            return
        }
        saveMemory(memory)
    }

    private fun appendSummary(summary: String) {
        val clean = summary.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return
        val memory = loadMemory()
        val existing = memory.optJSONArray("riassunti") ?: JSONArray()
        val kept = JSONArray()
        val from = maxOf(0, existing.length() - 4)
        for (i in from until existing.length()) kept.put(existing.optString(i))
        kept.put(if (clean.length > 700) clean.substring(0, 700) else clean)
        try {
            memory.put("riassunti", kept)
        } catch (t: Throwable) {
            return
        }
        saveMemory(memory)
    }

    private fun requestSummary(token: String, conversation: String): String? {
        val prompt = "Sei l'archivista di un assistente personale. Dalla conversazione qui sotto ricava in italiano, " +
            "in massimo 8 righe, i fatti permanenti sull'utente (nome, famiglia, gusti, salute, appuntamenti, abitudini) " +
            "e gli argomenti rimasti aperti. Scrivi solo appunti brevi, senza saluti ne' frasi di cortesia.\n\n" + conversation
        for (model in listOf("gemini-flash-latest", "gemini-2.5-flash", "gemini-2.0-flash")) {
            try {
                val payload = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    }))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.2)
                        put("maxOutputTokens", 400)
                    })
                }
                val request = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$token")
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                buildUpdateClient().newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val raw = response.body?.string() ?: return@use
                    val text = JSONObject(raw).optJSONArray("candidates")
                        ?.optJSONObject(0)?.optJSONObject("content")
                        ?.optJSONArray("parts")?.optJSONObject(0)?.optString("text")
                    if (!text.isNullOrBlank()) return text
                }
            } catch (t: Throwable) {
                debugLog("riassunto non riuscito ($model): ${t.javaClass.simpleName}")
            }
        }
        return null
    }

    // Nothing has to be asked: every session is summarised on its own and the
    // summary is handed to the next session, so the memory grows by itself.
    private fun summarizeSession() {
        val text = transcript.toString().trim()
        if (text.length < 200) return
        if (text.length <= summarizedLength) return
        val token = getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
            .getString(PREF_KEY_NAME, "")?.trim() ?: ""
        if (token.isEmpty()) return
        summarizedLength = text.length
        val snapshot = if (text.length > 12000) text.substring(text.length - 12000) else text
        thread {
            val summary = requestSummary(token, snapshot)
            if (summary != null) {
                appendSummary(summary)
                debugLog("memoria aggiornata")
            } else {
                appendSummary("Ultima conversazione: " + snapshot.takeLast(400))
            }
        }
    }

    private fun systemInstructionText(): String {
        val builder = StringBuilder(
            "Sei HiBuddy, un assistente personale italiano conciso, amichevole e utile. Rispondi sempre in italiano a voce. " +
                "Hai una memoria permanente che sopravvive alla chiusura dell'app: quando l'utente ti dice qualcosa di importante " +
                "su di se' (nome, gusti, famiglia, appuntamenti, abitudini) salvalo con lo strumento ricorda. " +
                "Usa gli strumenti anche per le liste (per esempio la lista della spesa): aggiungi_elemento, leggi_lista, " +
                "rimuovi_elemento. Se l'utente chiede cosa ricordi, usa cosa_ricordi e rispondi elencando i fatti. " +
                "Conferma sempre in una frase quello che hai salvato."
        )
        val memory = loadMemory()
        val facts = memory.optJSONArray("fatti")
        if (facts != null && facts.length() > 0) {
            builder.append("\n\nFatti che hai gia' in memoria:")
            for (i in 0 until facts.length()) {
                builder.append("\n- ").append(facts.optString(i))
            }
        }
        val summaries = memory.optJSONArray("riassunti")
        if (summaries != null && summaries.length() > 0) {
            builder.append("\n\nCose emerse nelle conversazioni precedenti:")
            for (i in 0 until summaries.length()) {
                builder.append("\n- ").append(summaries.optString(i))
            }
        }
        val last = memory.optString("ultima_sessione").trim()
        if (last.isNotEmpty()) {
            builder.append("\n\nEstratto della conversazione precedente, per continuita':\n").append(last)
        }
        return builder.toString()
    }

    private fun notesFile() = File(filesDir, "liste.json")

    private fun loadNotes(): JSONObject {
        return try {
            val file = notesFile()
            if (file.exists()) JSONObject(file.readText()) else JSONObject()
        } catch (t: Throwable) {
            JSONObject()
        }
    }

    private fun saveNotes(notes: JSONObject) {
        try {
            notesFile().writeText(notes.toString())
        } catch (t: Throwable) {
            debugLog("errore salvataggio note: ${t.message}")
        }
    }

    private fun listKey(raw: String): String {
        val clean = raw.trim().lowercase()
        return if (clean.isEmpty()) "spesa" else clean
    }

    private fun addItem(listName: String, item: String): String {
        val key = listKey(listName)
        val element = item.trim()
        if (element.isEmpty()) return "Nessun elemento indicato."
        val notes = loadNotes()
        val items = notes.optJSONArray(key) ?: JSONArray()
        for (i in 0 until items.length()) {
            if (items.optString(i).equals(element, ignoreCase = true)) {
                return "$element e' gia' nella lista $key (${items.length()} elementi)."
            }
        }
        items.put(element)
        notes.put(key, items)
        saveNotes(notes)
        return "Aggiunto $element alla lista $key, che ora contiene ${items.length()} elementi."
    }

    private fun readList(listName: String): String {
        val key = listKey(listName)
        val items = loadNotes().optJSONArray(key)
        if (items == null || items.length() == 0) return "La lista $key e' vuota."
        val parts = mutableListOf<String>()
        for (i in 0 until items.length()) parts.add(items.optString(i))
        return "Lista $key: " + parts.joinToString(", ")
    }

    private fun removeItem(listName: String, item: String): String {
        val key = listKey(listName)
        val notes = loadNotes()
        val items = notes.optJSONArray(key) ?: return "La lista $key non esiste."
        val remaining = JSONArray()
        var removed = false
        for (i in 0 until items.length()) {
            val value = items.optString(i)
            if (!removed && value.equals(item.trim(), ignoreCase = true)) {
                removed = true
            } else {
                remaining.put(value)
            }
        }
        if (!removed) return "$item non e' nella lista $key."
        notes.put(key, remaining)
        saveNotes(notes)
        return "Rimosso $item dalla lista $key."
    }

    private fun clearList(listName: String): String {
        val key = listKey(listName)
        val notes = loadNotes()
        notes.remove(key)
        saveNotes(notes)
        return "Lista $key svuotata."
    }

    private fun listNames(): String {
        val notes = loadNotes()
        if (notes.length() == 0) return "Nessuna lista salvata."
        val names = mutableListOf<String>()
        val keys = notes.keys()
        while (keys.hasNext()) names.add(keys.next())
        return "Liste salvate: " + names.joinToString(", ")
    }

    private fun toolDeclaration(name: String, description: String, params: List<Pair<String, String>>): JSONObject {
        val properties = JSONObject()
        val required = JSONArray()
        for ((key, desc) in params) {
            properties.put(key, JSONObject().apply {
                put("type", "STRING")
                put("description", desc)
            })
            required.put(key)
        }
        val parameters = JSONObject().apply {
            put("type", "OBJECT")
            put("properties", properties)
            if (required.length() > 0) put("required", required)
        }
        return JSONObject().apply {
            put("name", name)
            put("description", description)
            put("parameters", parameters)
        }
    }

    private fun handleToolCall(toolCall: JSONObject) {
        val calls = toolCall.optJSONArray("functionCalls") ?: return
        val responses = JSONArray()
        for (i in 0 until calls.length()) {
            val call = calls.getJSONObject(i)
            val name = call.optString("name")
            val args = call.optJSONObject("args") ?: JSONObject()
            val result = when (name) {
                "aggiungi_elemento" -> addItem(args.optString("lista"), args.optString("elemento"))
                "leggi_lista" -> readList(args.optString("lista"))
                "rimuovi_elemento" -> removeItem(args.optString("lista"), args.optString("elemento"))
                "svuota_lista" -> clearList(args.optString("lista"))
                "elenca_liste" -> listNames()
                "ricorda" -> addFact(args.optString("testo"))
                "cosa_ricordi" -> readFacts()
                "dimentica" -> forgetFact(args.optString("testo"))
                else -> "Strumento sconosciuto: $name"
            }
            debugLog("strumento $name -> $result")
            responses.put(JSONObject().apply {
                put("id", call.optString("id"))
                put("name", name)
                put("response", JSONObject().put("result", result))
            })
        }
        val payload = JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses))
        webSocket?.send(payload.toString())
    }

    private fun clearAllMemory() {
        val memory = JSONObject()
        try {
            memory.put("fatti", JSONArray())
            memory.put("ultima_sessione", "")
        } catch (t: Throwable) {
            return
        }
        saveMemory(memory)
    }

    private fun showNotes() {
        val notes = loadNotes()
        val text = StringBuilder()
        val facts = loadMemory().optJSONArray("fatti")
        text.append("MEMORIA\n")
        if (facts == null || facts.length() == 0) {
            text.append("  (vuota)\n")
        } else {
            for (i in 0 until facts.length()) {
                text.append("  - ").append(facts.optString(i)).append('\n')
            }
        }
        text.append("\nLISTE\n")
        val keys = notes.keys()
        if (!keys.hasNext()) {
            text.append("  (nessuna lista salvata)\n")
            text.append("\nProva a dire: \"HiBuddy, aggiungi il latte alla lista della spesa\".")
        } else {
            while (keys.hasNext()) {
                val name = keys.next()
                val items = notes.optJSONArray(name)
                text.append("\u2022 ").append(name.uppercase()).append('\n')
                if (items == null || items.length() == 0) {
                    text.append("  (vuota)\n")
                } else {
                    for (i in 0 until items.length()) {
                        text.append("  - ").append(items.optString(i)).append('\n')
                    }
                }
                text.append('\n')
            }
        }
        val view = TextView(this).apply {
            this.text = text.toString()
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(24, 24, 24, 24)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Memoria, note e liste")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("Chiudi", null)
            .setNeutralButton("Condividi") { _, _ -> shareNotes(text.toString()) }
            .setNegativeButton("Dimentica memoria") { _, _ ->
                android.app.AlertDialog.Builder(this)
                    .setTitle("Cancellare la memoria?")
                    .setMessage("HiBuddy dimentichera' i fatti salvati e la conversazione precedente. Le liste restano.")
                    .setPositiveButton("Cancella") { _, _ ->
                        clearAllMemory()
                        updateStatus("Memoria cancellata")
                    }
                    .setNegativeButton("Annulla", null)
                    .show()
            }
            .show()
    }

    private fun shareNotes(text: String) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(intent, "Condividi note"))
        } catch (t: Throwable) {
            updateStatus("Impossibile condividere: ${t.message}")
        }
    }

    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                File(filesDir, "last_crash.txt").writeText(Log.getStackTraceString(throwable))
            } catch (t: Throwable) {
                t.printStackTrace()
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun showLastCrashIfAny() {
        val file = File(filesDir, "last_crash.txt")
        if (!file.exists()) return
        val text = try {
            file.readText()
        } catch (t: Throwable) {
            ""
        }
        file.delete()
        if (text.isBlank()) return
        val view = TextView(this).apply {
            this.text = "Ultimo errore registrato:\n\n$text"
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(24, 24, 24, 24)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("HiBuddy ha avuto un problema")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showFatalError(t: Throwable) {
        val message = Log.getStackTraceString(t)
        try {
            File(filesDir, "last_crash.txt").writeText(message)
        } catch (t: Throwable) {
            t.printStackTrace()
        }
        val view = TextView(this).apply {
            this.text = "Errore all'avvio di HiBuddy:\n\n$message"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(24, 24, 24, 24)
        }
        setContentView(view)
    }

    private fun showSection(section: LinearLayout) {
        screenChat.visibility = if (section === screenChat) View.VISIBLE else View.GONE
        screenCamera.visibility = if (section === screenCamera) View.VISIBLE else View.GONE
        screenSettings.visibility = if (section === screenSettings) View.VISIBLE else View.GONE
        cameraVisible = section === screenCamera
        videoHandler.removeCallbacks(videoRunnable)
        if (cameraVisible && isConnected) videoHandler.post(videoRunnable)
    }

    private fun updateStatus(text: String) {
        if (!::statusText.isInitialized) return
        runOnUiThread {
            statusText.text = text
        }
    }

    private fun sendTextMessage() {
        val text = etMessage.text.toString().trim()
        if (text.isEmpty()) return
        val savedKey = getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
            .getString(PREF_KEY_NAME, "")?.trim() ?: ""
        if (savedKey.isEmpty()) {
            updateStatus("Prima salva la chiave API in Impostazioni")
            return
        }
        etMessage.setText("")
        if (!isConnected || !isSessionReady) {
            pendingText = text
            updateStatus("Apro la sessione per il messaggio...")
            if (!isSessionStarting) {
                startSession()
                appendUserText(text)
            }
            return
        }
        sendClientText(text)
        appendUserText(text)
    }

    private fun sendClientText(text: String) {
        val message = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().apply { put("text", text) }))
                }))
                put("turnComplete", true)
            })
        }
        webSocket?.send(message.toString())
    }

    private fun debugLog(line: String) {
        if (!::tvTranscript.isInitialized) return
        runOnUiThread {
            if (transcript.isNotEmpty()) transcript.append('\n')
            transcript.append("\u2022 ").append(line)
            transcriptSpeaker = null
            trimTranscript()
            requestTranscriptRender()
        }
    }

    private fun appendUserText(text: String) {
        runOnUiThread {
            if (transcript.isNotEmpty()) transcript.append('\n')
            transcript.append("Tu: ").append(text)
            transcriptSpeaker = null
            trimTranscript()
            requestTranscriptRender()
        }
    }

    private fun appendTranscript(speaker: String, chunk: String) {
        runOnUiThread {
            if (transcriptSpeaker != speaker) {
                if (transcript.isNotEmpty()) transcript.append('\n')
                transcript.append(speaker).append(": ")
                transcriptSpeaker = speaker
            }
            transcript.append(chunk)
            trimTranscript()
            requestTranscriptRender()
        }
    }

    // Audio transcription arrives in many small chunks: repainting for each one
    // froze the UI on this phone, so renders are coalesced and the text is capped.
    private fun requestTranscriptRender() {
        if (transcriptRefreshScheduled) return
        transcriptRefreshScheduled = true
        transcriptHandler.postDelayed(transcriptRefresh, 250L)
    }

    private fun renderTranscript() {
        if (!::tvTranscript.isInitialized) return
        tvTranscript.text = transcript.toString()
        transcriptScroll.post { transcriptScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun trimTranscript() {
        if (transcript.length <= MAX_TRANSCRIPT_CHARS) return
        val cut = transcript.length - MAX_TRANSCRIPT_CHARS
        val newline = transcript.indexOf("\n", cut)
        if (newline > 0) {
            transcript.delete(0, newline + 1)
        } else {
            transcript.delete(0, cut)
        }
        transcriptSpeaker = null
    }

    private fun clearTranscript() {
        runOnUiThread {
            transcript.setLength(0)
            transcriptSpeaker = null
            tvTranscript.text = ""
        }
    }

    private val wakeWatchdog = Runnable {
        if (wakeListening && !isConnected && !isSessionStarting) {
            debugLog("nessun evento dal riconoscitore: lo riavvio")
            wakeListening = false
            dropWakeRecognizer()
            scheduleWakeRestart()
        }
    }

    private val wakeListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            wakeListening = false
            wakeHandler.removeCallbacks(wakeWatchdog)
            if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                updateStatus("Riconoscimento: ${wakeErrorName(error)}")
                if (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                    dropWakeRecognizer()
                }
            }
            scheduleWakeRestart()
        }

        override fun onResults(results: Bundle?) {
            wakeListening = false
            wakeHandler.removeCallbacks(wakeWatchdog)
            val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!checkWakePhrase(candidates)) {
                val heard = candidates?.firstOrNull()
                if (!heard.isNullOrBlank()) updateStatus("In ascolto (ho sentito: \"$heard\")")
            }
            scheduleWakeRestart()
        }

        override fun onPartialResults(partialResults: Bundle?) {
            wakeHandler.removeCallbacks(wakeWatchdog)
            wakeHandler.postDelayed(wakeWatchdog, 8000L)
            checkWakePhrase(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
        }
    }

    private fun wakeErrorName(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "rete lenta (1)"
        SpeechRecognizer.ERROR_NETWORK -> "rete assente (2)"
        SpeechRecognizer.ERROR_AUDIO -> "microfono occupato (3)"
        SpeechRecognizer.ERROR_SERVER -> "server (4)"
        SpeechRecognizer.ERROR_CLIENT -> "client (5)"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "occupato (8)"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "permessi (9)"
        else -> "codice $code"
    }

    private fun dropWakeRecognizer() {
        try {
            speechRecognizer?.destroy()
        } catch (t: Throwable) {
            t.printStackTrace()
        }
        speechRecognizer = null
    }

    private fun startWakeListening() {
        if (destroyed || !wakeMode || wakeListening || isConnected || isSessionStarting) return
        if (!hasMicPermission()) {
            updateStatus("Serve il permesso microfono per ascoltare \"HiBuddy\"")
            scheduleWakeRestart()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateStatus("Riconoscimento vocale non disponibile sul telefono")
            return
        }

        val recognizer = speechRecognizer ?: try {
            SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(wakeListener)
                speechRecognizer = it
            }
        } catch (t: Throwable) {
            debugLog("riconoscitore non creato: ${t.message}")
            scheduleWakeRestart()
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "it-IT")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        wakeListening = true
        wakeRestartDelay = 800L
        updateStatus("In ascolto: dì \"HiBuddy\"")
        wakeHandler.removeCallbacks(wakeWatchdog)
        wakeHandler.postDelayed(wakeWatchdog, 8000L)
        try {
            recognizer.startListening(intent)
        } catch (t: Throwable) {
            wakeListening = false
            debugLog("avvio ascolto fallito: ${t.message}")
            dropWakeRecognizer()
            scheduleWakeRestart()
        }
    }

    private fun checkWakePhrase(candidates: List<String>?): Boolean {
        val heard = candidates?.any { looksLikeWakeWord(it) } ?: false
        if (!heard) {
            val first = candidates?.firstOrNull()
            if (!first.isNullOrBlank()) debugLog("voce: \"$first\"")
            return false
        }

        stopWakeListening()
        beep()
        updateStatus("HiBuddy ti ha sentito!")
        startSession()
        return true
    }

    private fun looksLikeWakeWord(text: String): Boolean {
        val normalized = text.lowercase().replace(Regex("[^a-z]"), "")
        if (normalized.isEmpty()) return false
        if (WAKE_PHRASES.any { normalized.contains(it) }) return true
        val minWindow = 5
        val maxWindow = 9
        for (start in 0..maxOf(0, normalized.length - minWindow)) {
            val maxLength = minOf(maxWindow, normalized.length - start)
            for (length in minWindow..maxLength) {
                val window = normalized.substring(start, start + length)
                for (target in WAKE_TARGETS) {
                    if (Math.abs(window.length - target.length) > 2) continue
                    val allowed = if (window.length >= 6) 2 else 1
                    if (editDistance(window, target) <= allowed) return true
                }
            }
        }
        return false
    }

    private fun editDistance(a: String, b: String): Int {
        val previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var diagonal = previous[0]
            previous[0] = i
            for (j in 1..b.length) {
                val saved = previous[j]
                previous[j] = minOf(
                    previous[j] + 1,
                    previous[j - 1] + 1,
                    diagonal + if (a[i - 1] == b[j - 1]) 0 else 1
                )
                diagonal = saved
            }
        }
        return previous[b.length]
    }

    private fun scheduleWakeRestart() {
        if (destroyed || !wakeMode || isConnected || isSessionStarting) return
        wakeRestartDelay = minOf(wakeRestartDelay * 2, 5000L)
        wakeHandler.postDelayed({
            if (wakeMode && !isConnected && !isSessionStarting) startWakeListening()
        }, wakeRestartDelay)
    }

    private fun stopWakeListening() {
        wakeListening = false
        wakeHandler.removeCallbacksAndMessages(null)
        try {
            speechRecognizer?.cancel()
        } catch (t: Throwable) {
            t.printStackTrace()
        }
        dropWakeRecognizer()
    }

    private fun maybeResumeWake() {
        if (destroyed || !wakeMode || isSessionStarting) return
        wakeHandler.postDelayed({
            if (wakeMode && !isConnected && !isSessionStarting) startWakeListening()
        }, 600L)
    }

    private fun beep() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            Handler(Looper.getMainLooper()).postDelayed({ tone.release() }, 400L)
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    // Android 5.x does not ship ISRG Root X1, which GitHub's download CDN uses,
    // so downloads failed with CertPathValidatorException on this phone.
    private fun buildUpdateClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
        try {
            val factory = CertificateFactory.getInstance("X.509")
            val extra = resources.openRawResource(R.raw.isrg_root_x1).use {
                factory.generateCertificate(it) as X509Certificate
            }
            val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            store.setCertificateEntry("isrg-root-x1", extra)
            val trustManager = TrustManagerFactory.getInstance("X509")
                .apply { init(store) }
                .trustManagers
                .filterIsInstance<X509TrustManager>()
                .first()
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf(trustManager), null)
            builder.sslSocketFactory(context.socketFactory, trustManager)
        } catch (t: Throwable) {
            t.printStackTrace()
        }
        return builder.build()
    }

    // Android 5 rejects the CDN chain for reasons we cannot fix from here, so the
    // download is retried with a permissive chain check: the APK itself is then
    // verified against the signature of the installed app before installing it.
    private fun buildLooseUpdateClient(): OkHttpClient {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trustManager), null)
        return OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, trustManager)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun isOurApk(apk: File): Boolean {
        return try {
            val archive = packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
                ?: return false
            if (archive.packageName != packageName) return false
            val downloaded = archive.signatures ?: return false
            val installed = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
                ?: return false
            downloaded.any { candidate ->
                installed.any { it.toByteArray().contentEquals(candidate.toByteArray()) }
            }
        } catch (t: Throwable) {
            debugLog("verifica firma fallita: ${t.message}")
            false
        }
    }

    private fun downloadApk(client: OkHttpClient, version: Int, apk: File) {
        val request = Request.Builder()
            .url("https://github.com/$UPDATE_REPO/releases/download/v$version/app-debug.apk")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("il server ha risposto ${response.code}")
            }
            val stream = response.body?.byteStream() ?: throw IllegalStateException("risposta vuota")
            stream.use { input ->
                apk.outputStream().use { output -> input.copyTo(output) }
            }
        }
    }

    private fun findLatestVersion(): Int? {
        val request = Request.Builder()
            .url("https://api.github.com/repos/$UPDATE_REPO/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .build()
        for (client in listOf(buildUpdateClient(), buildLooseUpdateClient())) {
            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val body = response.body?.string() ?: return@use
                    val tag = JSONObject(body).optString("tag_name")
                    val latest = tag.filter { it.isDigit() }.toIntOrNull() ?: return@use
                    if (latest > 0) return latest
                }
            } catch (t: Throwable) {
                debugLog("controllo aggiornamenti fallito: ${t.javaClass.simpleName}")
            }
        }
        return null
    }

    private fun checkForUpdate() {
        thread {
            val latest = findLatestVersion() ?: return@thread
            latestVersionCode = latest
            runOnUiThread {
                if (latest > currentVersionCode()) {
                    btnUpdate.text = "Aggiorna a $latest"
                } else {
                    btnUpdate.text = "Aggiorna"
                    updateStatus("Hai gia' la versione piu' recente")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun currentVersionCode(): Int {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            info.versionCode
        }
    }

    private fun downloadAndInstallUpdate() {
        val version = latestVersionCode ?: return
        btnUpdate.isEnabled = false
        updateStatus("Scarico la versione $version...")
        thread {
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                val apk = File(dir, "hibuddy-$version.apk")
                val prefs = getSharedPreferences("HiBuddyPrefs", Context.MODE_PRIVATE)
                val looseFirst = prefs.getBoolean(PREF_LOOSE_UPDATE, false)
                var error: String? = null
                var usedLoose = false
                for (loose in if (looseFirst) listOf(true, false) else listOf(false, true)) {
                    try {
                        val client = if (loose) buildLooseUpdateClient() else buildUpdateClient()
                        downloadApk(client, version, apk)
                        if (apk.length() > 1_000_000L) {
                            error = null
                            usedLoose = loose
                            break
                        }
                        error = "file incompleto (${apk.length()} byte)"
                    } catch (t: Throwable) {
                        error = "${t.javaClass.simpleName}: ${t.message ?: "nessun dettaglio"}"
                        debugLog("download fallito: $error")
                    }
                }
                if (error == null) {
                    prefs.edit().putBoolean(PREF_LOOSE_UPDATE, usedLoose).apply()
                }
                if (error != null) {
                    updateStatus("Download non riuscito: $error")
                    offerBrowserDownload(version, error)
                    return@thread
                }
                if (!isOurApk(apk)) {
                    apk.delete()
                    updateStatus("File scaricato non valido: firma non riconosciuta")
                    debugLog("firma APK non corrispondente, installazione annullata")
                    return@thread
                }
                runOnUiThread { installApk(apk) }
            } catch (t: Throwable) {
                val reason = "${t.javaClass.simpleName}: ${t.message ?: "nessun dettaglio"}"
                updateStatus("Errore aggiornamento: $reason")
                debugLog("aggiornamento fallito: $reason")
            } finally {
                runOnUiThread { btnUpdate.isEnabled = true }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun copyApkToDownloads(apk: File): File? {
        return try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, "HiBuddy-update.apk")
            apk.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target
        } catch (t: Throwable) {
            debugLog("copia in Download fallita: ${t.message}")
            null
        }
    }

    private fun openReleasePage(version: Int) {
        updateStatus("Scarico la versione $version dal browser")
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/$UPDATE_REPO/releases/tag/v$version")
                )
            )
        } catch (t: Throwable) {
            updateStatus("Impossibile aprire il browser: ${t.message}")
        }
    }

    private fun offerBrowserDownload(version: Int, reason: String) {
        runOnUiThread {
            android.app.AlertDialog.Builder(this)
                .setTitle("Download automatico non riuscito")
                .setMessage("$reason\n\nVuoi aprire la pagina di download nel browser?")
                .setPositiveButton("Apri browser") { _, _ -> openReleasePage(version) }
                .setNegativeButton("Annulla", null)
                .show()
        }
    }

    private fun installApk(apk: File) {
        btnUpdate.isEnabled = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            updateStatus("Consenti l'installazione, poi tocca di nuovo Aggiorna")
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                // Android 5 and 6 hand the file to the installer as a plain path,
                // so it must be copied where the installer is allowed to read it.
                val shared = copyApkToDownloads(apk)
                    ?: throw IllegalStateException("memoria esterna non disponibile")
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.fromFile(shared), "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            startActivity(intent)
            updateStatus("Completa l'installazione dalla finestra di Android")
        } catch (t: Throwable) {
            updateStatus("Impossibile avviare l'installazione: ${t.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        if (wakeMode && !isConnected && !isSessionStarting) maybeResumeWake()
    }

    override fun onPause() {
        super.onPause()
        stopWakeListening()
        rememberSessionTail()
        summarizeSession()
    }

    override fun onDestroy() {
        destroyed = true
        wakeMode = false
        transcriptHandler.removeCallbacksAndMessages(null)
        frameExecutor.shutdownNow()
        stopWakeListening()
        stopSession()
        audioTrack?.release()
        super.onDestroy()
    }
}
