package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.local.AssistantPreferences
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Background Foreground Service using open-source Vosk Android SDK for offline wake-word detection.
 * Constrained with a grammar for ["hey echo", "echo", "[unk]"] for ultra-low CPU, memory, and battery usage.
 *
 * Microphone handoff:
 * - Listens for wake words offline without network latency.
 * - When "hey echo" or "echo" is detected:
 *   1. Immediately releases microphone from Vosk SpeechService.
 *   2. Launches the Echo floating overlay / orb and triggers the primary voice recognizer.
 *   3. Suspends Vosk background audio capture during active user conversation.
 *   4. Seamlessly resumes wake-word listening when conversation completes or cancels.
 */
class VoskWakeWordService : Service(), RecognitionListener {

    companion object {
        private const val TAG = "VoskWakeWord"
        const val ACTION_START = "com.example.service.VOSK_START_LISTENING"
        const val ACTION_STOP = "com.example.service.VOSK_STOP_LISTENING"
        const val ACTION_PAUSE_FOR_MIC_HANDOFF = "com.example.service.VOSK_PAUSE_MIC"
        const val ACTION_RESUME_FROM_MIC_HANDOFF = "com.example.service.VOSK_RESUME_MIC"

        const val NOTIFICATION_CHANNEL_ID = "echo_wake_word_channel"
        const val NOTIFICATION_ID = 3003

        // Constrained Vosk grammar to minimize CPU and power consumption
        const val WAKE_WORD_GRAMMAR = "[\"hey echo\", \"echo\", \"[unk]\"]"

        var isServiceRunning: Boolean = false
            private set

        var isListeningForWakeWord: Boolean = false
            private set

        var modelLoaded: Boolean = false
            private set

        var lastDetectedWakeWord: String = ""
            private set

        fun start(context: Context) {
            val intent = Intent(context, VoskWakeWordService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoskWakeWordService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun pauseForHandoff(context: Context) {
            if (!isServiceRunning) return
            val intent = Intent(context, VoskWakeWordService::class.java).apply {
                action = ACTION_PAUSE_FOR_MIC_HANDOFF
            }
            context.startService(intent)
        }

        fun resumeAfterHandoff(context: Context) {
            if (!isServiceRunning) return
            val intent = Intent(context, VoskWakeWordService::class.java).apply {
                action = ACTION_RESUME_FROM_MIC_HANDOFF
            }
            context.startService(intent)
        }
    }

    private lateinit var preferences: AssistantPreferences
    private val mainHandler = Handler(Looper.getMainLooper())
    private val backgroundExecutor = Executors.newSingleThreadExecutor()

    private var voskModel: Model? = null
    private var speechService: SpeechService? = null
    private var isMicPausedByHandoff: Boolean = false
    private var isUnpackingModel: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        preferences = AssistantPreferences(this)
        createNotificationChannel()
        startForegroundWithMicrophone()

        initVoskModel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.d(TAG, "Stopping VoskWakeWordService")
                stopWakeWordDetection()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_FOR_MIC_HANDOFF -> {
                Log.d(TAG, "Microphone handoff: pausing Vosk listener so primary recognizer can use mic")
                isMicPausedByHandoff = true
                pauseListening()
            }
            ACTION_RESUME_FROM_MIC_HANDOFF -> {
                Log.d(TAG, "Microphone handoff: primary recognizer finished, resuming Vosk wake word listener")
                isMicPausedByHandoff = false
                if (preferences.isWakeWordEnabled) {
                    mainHandler.postDelayed({
                        resumeListeningIfAllowed()
                    }, 500L) // Small delay to let OS audio subsystem fully release the microphone
                }
            }
            ACTION_START, null -> {
                if (preferences.isWakeWordEnabled && !isMicPausedByHandoff) {
                    resumeListeningIfAllowed()
                }
            }
        }
        return START_STICKY
    }

    private fun startForegroundWithMicrophone() {
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val notification = buildForegroundNotification()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val serviceType = if (hasMic) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val serviceType = if (hasMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error starting foreground service: ${e.message}", e)
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (ignored: Exception) {}
        }
    }

    private fun initVoskModel() {
        if (voskModel != null) {
            modelLoaded = true
            resumeListeningIfAllowed()
            return
        }

        if (isUnpackingModel) return
        isUnpackingModel = true

        backgroundExecutor.execute {
            try {
                // Check if pre-existing unpacked model directory exists in app storage
                val modelDir = File(getExternalFilesDir(null), "model-en-us")
                if (modelDir.exists() && File(modelDir, "am/final.mdl").exists()) {
                    Log.d(TAG, "Found pre-existing unpacked model at ${modelDir.absolutePath}")
                    loadModelFromPath(modelDir.absolutePath)
                } else {
                    Log.d(TAG, "Unpacking Vosk model from assets: model-en-us")
                    StorageService.unpack(
                        this@VoskWakeWordService,
                        "model-en-us",
                        "model",
                        { model ->
                            Log.d(TAG, "Vosk model successfully unpacked and loaded")
                            voskModel = model
                            modelLoaded = true
                            isUnpackingModel = false
                            mainHandler.post {
                                resumeListeningIfAllowed()
                            }
                        },
                        { exception ->
                            Log.w(TAG, "StorageService unpack completed with notice: ${exception.message}")
                            isUnpackingModel = false
                            // Attempt direct directory loading if assets exist
                            try {
                                val fallbackDir = File(getExternalFilesDir(null), "model")
                                if (fallbackDir.exists()) {
                                    loadModelFromPath(fallbackDir.absolutePath)
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Fallback model load failed", e)
                            }
                        }
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed initializing Vosk model: ${e.message}", e)
                isUnpackingModel = false
            }
        }
    }

    private fun loadModelFromPath(path: String) {
        try {
            voskModel = Model(path)
            modelLoaded = true
            isUnpackingModel = false
            Log.d(TAG, "Vosk model loaded from $path")
            mainHandler.post {
                resumeListeningIfAllowed()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading model from $path: ${e.message}", e)
            isUnpackingModel = false
        }
    }

    private fun resumeListeningIfAllowed() {
        if (!preferences.isWakeWordEnabled) {
            Log.d(TAG, "Wake-word detection is disabled in settings")
            return
        }

        if (isMicPausedByHandoff) {
            Log.d(TAG, "Cannot listen: mic currently handed off to active assistant")
            return
        }

        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPermission) {
            Log.w(TAG, "Cannot start Vosk: RECORD_AUDIO permission missing")
            return
        }

        val model = voskModel
        if (model == null) {
            Log.d(TAG, "Model not yet loaded, postponing wake-word listening")
            return
        }

        if (speechService != null) {
            Log.d(TAG, "SpeechService already active")
            return
        }

        try {
            Log.d(TAG, "Starting Vosk SpeechService with constrained grammar: $WAKE_WORD_GRAMMAR")
            val recognizer = Recognizer(model, 16000.0f, WAKE_WORD_GRAMMAR)
            val service = SpeechService(recognizer, 16000.0f)
            service.startListening(this)
            speechService = service
            isListeningForWakeWord = true
            Log.i(TAG, "Vosk offline wake-word listener is now ACTIVE for 'Hey Echo'")
        } catch (e: IOException) {
            Log.e(TAG, "Failed to start Vosk SpeechService: ${e.message}", e)
            speechService = null
            isListeningForWakeWord = false
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error starting Vosk SpeechService: ${e.message}", e)
            speechService = null
            isListeningForWakeWord = false
        }
    }

    private fun pauseListening() {
        try {
            speechService?.let { service ->
                Log.d(TAG, "Releasing microphone from Vosk SpeechService")
                service.stop()
                service.shutdown()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error shutting down Vosk SpeechService: ${e.message}", e)
        } finally {
            speechService = null
            isListeningForWakeWord = false
        }
    }

    private fun stopWakeWordDetection() {
        pauseListening()
        voskModel?.close()
        voskModel = null
        modelLoaded = false
    }

    // --- Vosk RecognitionListener Callbacks ---

    override fun onPartialResult(hypothesis: String?) {
        if (hypothesis.isNullOrBlank()) return
        checkHypothesisForWakeWord(hypothesis)
    }

    override fun onResult(hypothesis: String?) {
        if (hypothesis.isNullOrBlank()) return
        checkHypothesisForWakeWord(hypothesis)
    }

    override fun onFinalResult(hypothesis: String?) {
        if (hypothesis.isNullOrBlank()) return
        checkHypothesisForWakeWord(hypothesis)
    }

    override fun onError(e: Exception?) {
        Log.e(TAG, "Vosk recognition error: ${e?.message}", e)
        // Automatically attempt restart after transient error
        if (preferences.isWakeWordEnabled && !isMicPausedByHandoff) {
            mainHandler.postDelayed({
                pauseListening()
                resumeListeningIfAllowed()
            }, 1000L)
        }
    }

    override fun onTimeout() {
        Log.d(TAG, "Vosk recognition timeout, refreshing stream")
        if (preferences.isWakeWordEnabled && !isMicPausedByHandoff) {
            pauseListening()
            resumeListeningIfAllowed()
        }
    }

    /**
     * Parses Vosk hypothesis JSON to check for wake words "hey echo" or "echo".
     * E.g. {"partial": "hey echo"} or {"text": "hey echo"}
     */
    private fun checkHypothesisForWakeWord(jsonHypothesis: String) {
        if (isMicPausedByHandoff) return

        try {
            val json = JSONObject(jsonHypothesis)
            val text = (json.optString("partial", "") + " " + json.optString("text", "")).lowercase().trim()

            if (text.contains("hey echo") || text.contains("echo")) {
                Log.i(TAG, ">>> WAKE-WORD DETECTED: '$text' <<<")
                lastDetectedWakeWord = text
                mainHandler.post {
                    triggerAssistantMicHandoff()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing Vosk hypothesis JSON: ${e.message}")
        }
    }

    /**
     * Proper microphone handoff:
     * 1. Release microphone from Vosk background listener immediately.
     * 2. Mark handoff state as paused.
     * 3. Launch the Echo floating overlay / orb and initiate Google SpeechRecognizer.
     */
    private fun triggerAssistantMicHandoff() {
        if (isMicPausedByHandoff) return
        isMicPausedByHandoff = true

        Log.d(TAG, "Executing microphone handoff: Stopping Vosk audio capture")
        pauseListening()

        // Launch the floating bubble overlay and start primary speech recognition
        EchoFloatingBubbleService.startVoiceInteraction(this)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Echo Wake-Word Detection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Offline wake-word listener for 'Hey Echo'"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Echo 'Hey Echo' Wake-Word")
            .setContentText("Listening offline for 'Hey Echo' hands-free activation")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        isServiceRunning = false
        stopWakeWordDetection()
        backgroundExecutor.shutdown()
        super.onDestroy()
    }
}
