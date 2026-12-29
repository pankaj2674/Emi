package com.pankaj.emi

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
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Clean Floating Bubble — koi glow / rainbow / mascot animation nahi.
 * Chhota "E" bubble draggable hai. Tap par compact panel khulta hai:
 * status text, text input, Mic / Karo / Stop, aur sensitive-action par Allow/Cancel.
 */
class EmiOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: View
    private lateinit var panelView: View

    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var panelParams: WindowManager.LayoutParams

    private lateinit var txtStatus: TextView
    private lateinit var edtCommand: EditText
    private lateinit var confirmRow: LinearLayout
    private lateinit var txtConfirmReason: TextView

    private var panelVisible = false
    private var controller: EmiAgentController? = null

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_MANAGER_SERVICE) as WindowManager

        startAsForeground()

        createController()
        initTts()
        addBubble()
        addPanel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Bubble pehle se laga hai; dobara start par bas panel dikha do
        if (!panelVisible) showPanel()
        return START_STICKY
    }

    override fun onDestroy() {
        destroyRecognizer()
        tts?.stop()
        tts?.shutdown()
        controller?.stop()
        try { if (::bubbleView.isInitialized) windowManager.removeView(bubbleView) } catch (_: Exception) {}
        try { if (::panelView.isInitialized) windowManager.removeView(panelView) } catch (_: Exception) {}
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Foreground notification (Android 14 specialUse ke liye)
    // ------------------------------------------------------------------

    private fun startAsForeground() {
        val channelId = "emi_service"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Emi Assistant",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Emi chal raha hai")
            .setContentText("Bubble par tap karke Emi ko bolo")
            .setSmallIcon(R.drawable.ic_stat_emi)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE)
            } else {
                startForeground(1, notification)
            }
        } catch (e: Exception) {
            // Kuch devices par type mismatch ho to normal foreground try karo
            try {
                startForeground(1, notification)
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Controller wiring
    // ------------------------------------------------------------------

    private fun createController() {
        val c = EmiAgentController(applicationContext)
        c.onStatus = { msg -> setStatus(msg) }
        c.onDone = { msg ->
            setStatus(msg)
            speak(msg)
            hideConfirmRow()
        }
        c.onError = { msg ->
            setStatus("Error: $msg")
            speak("Error aaya. $msg")
            hideConfirmRow()
        }
        c.onConfirmNeeded = { reason ->
            if (reason.isBlank()) {
                // ask_user: input par focus do, confirm row mat dikhao
                edtCommand.requestFocus()
                showKeyboard()
            } else {
                txtConfirmReason.text = reason
                confirmRow.visibility = View.VISIBLE
                showPanel()
            }
        }
        controller = c
    }

    // ------------------------------------------------------------------
    // Bubble
    // ------------------------------------------------------------------

    private fun addBubble() {
        val inflater = LayoutInflater.from(this)
        bubbleView = inflater.inflate(R.layout.overlay_bubble, null, false)

        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 240
        }

        attachDragAndTap(bubbleView, bubbleParams)
        windowManager.addView(bubbleView, bubbleParams)
    }

    private fun attachDragAndTap(
        view: View,
        params: WindowManager.LayoutParams
    ) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var downTime = 0L
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    downTime = System.currentTimeMillis()
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > 12 || kotlin.math.abs(dy) > 12) moved = true
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val quickTap = !moved &&
                        (System.currentTimeMillis() - downTime < 350L)
                    if (quickTap) togglePanel()
                    true
                }
                else -> false
            }
        }
    }

    // ------------------------------------------------------------------
    // Panel
    // ------------------------------------------------------------------

    private fun addPanel() {
        val inflater = LayoutInflater.from(this)
        panelView = inflater.inflate(R.layout.overlay_panel, null, false)

        txtStatus = panelView.findViewById(R.id.txtStatus)
        edtCommand = panelView.findViewById(R.id.edtCommand)
        confirmRow = panelView.findViewById(R.id.confirmRow)
        txtConfirmReason = panelView.findViewById(R.id.txtConfirmReason)

        val panelWidth = kotlin.math.min(dp(330), resources.displayMetrics.widthPixels - dp(24))
        panelParams = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Bubble ke liye NOT_FOCUSABLE, panel ko EditText focus chahiye isliye flag nahi lagate
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(72)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        panelView.findViewById<Button>(R.id.btnMic).setOnClickListener {
            startVoiceInput()
        }

        panelView.findViewById<Button>(R.id.btnGo).setOnClickListener {
            val text = edtCommand.text.toString().trim()
            val c = controller ?: return@setOnClickListener
            if (c.isWaitingForUser) {
                if (text.isBlank()) {
                    setStatus("Pehle jawab likho, phir Karo dabao")
                } else {
                    hideKeyboard()
                    c.submitUserAnswer(text)
                    edtCommand.text.clear()
                }
            } else if (c.isRunning) {
                setStatus("Emi pehle se kaam kar raha hai… Stop dabao ya ruk jao")
            } else {
                startTask(text)
            }
        }

        panelView.findViewById<Button>(R.id.btnStopTask).setOnClickListener {
            hideConfirmRow()
            controller?.stop()
        }

        panelView.findViewById<Button>(R.id.btnAllow).setOnClickListener {
            hideConfirmRow()
            controller?.resolveConfirmation(true)
        }

        panelView.findViewById<Button>(R.id.btnDeny).setOnClickListener {
            hideConfirmRow()
            controller?.resolveConfirmation(false)
        }

        // Bahar tap: panel chhupao (keyboard ke saath)
        panelView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                hidePanel()
                true
            } else {
                false
            }
        }

        panelView.visibility = View.GONE
    }

    private fun togglePanel() {
        if (panelVisible) hidePanel() else showPanel()
    }

    private fun showPanel() {
        if (panelVisible) return
        panelVisible = true
        if (panelView.parent == null) {
            windowManager.addView(panelView, panelParams)
        }
        panelView.visibility = View.VISIBLE
        edtCommand.requestFocus()
    }

    private fun hidePanel() {
        if (!panelVisible) return
        panelVisible = false
        panelView.visibility = View.GONE
        edtCommand.clearFocus()
        hideKeyboard()
        try { windowManager.removeView(panelView) } catch (_: Exception) {}
    }

    private fun hideConfirmRow() {
        runOnMain {
            if (::confirmRow.isInitialized) confirmRow.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------
    // Task start / status
    // ------------------------------------------------------------------

    private fun startTask(text: String) {
        if (text.isBlank()) {
            setStatus("Kuch likho ya Mic se bolo")
            edtCommand.requestFocus()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            setStatus("Overlay permission nahi hai")
            return
        }
        if (!EmiAccessibilityService.isRunning()) {
            setStatus("Accessibility ON karo pehle (MainActivity)")
            Toast.makeText(this, "Accessibility ON karo", Toast.LENGTH_LONG).show()
            return
        }
        hideKeyboard()
        setStatus("Samajh gaya…")
        controller?.start(text)
    }

    private fun setStatus(msg: String) {
        runOnMain {
            if (::txtStatus.isInitialized) txtStatus.text = msg
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    private fun showKeyboard() {
        runOnMain {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            edtCommand.post {
                imm.showSoftInput(edtCommand, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun hideKeyboard() {
        runOnMain {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(edtCommand.windowToken, 0)
        }
    }

    // ------------------------------------------------------------------
    // Voice: SpeechRecognizer hi-IN default, fallback en-IN
    // ------------------------------------------------------------------

    private fun startVoiceInput() {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            setStatus("Microphone permission nahi hai. MainActivity se do.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("Is device par voice recognition available nahi hai")
            return
        }
        listenWithLocale("hi-IN", allowFallback = true)
    }

    private fun listenWithLocale(localeTag: String, allowFallback: Boolean) {
        destroyRecognizer()
        setStatus(if (localeTag.startsWith("hi")) "Sun raha hoon… bolo (Hindi)" else "Sun raha hoon… bolo (English)")

        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        this.recognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {
                setStatus("Sun raha hoon…")
            }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                setStatus("Samajh raha hoon…")
            }
            override fun onError(error: Int) {
                destroyRecognizer()
                if (allowFallback && localeTag.startsWith("hi")) {
                    // Hindi support nahi mila to ek baar English try karo
                    mainHandler.postDelayed({ listenWithLocale("en-IN", allowFallback = false) }, 400)
                } else {
                    setStatus("Aawaz samajh nahi aayi. Dobara Mic dabao.")
                }
            }
            override fun onResults(results: Bundle?) {
                destroyRecognizer()
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull().orEmpty()
                if (text.isBlank()) {
                    setStatus("Kuch sunai nahi diya. Phir se bolo.")
                    return
                }
                edtCommand.setText(text)
                edtCommand.setSelection(text.length)
                val c = controller
                if (c != null && c.isWaitingForUser) {
                    setStatus("Jawab mil gaya: $text")
                    c.submitUserAnswer(text)
                    edtCommand.text.clear()
                } else {
                    startTask(text)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull().orEmpty()
                if (text.isNotBlank()) edtCommand.setText(text)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, localeTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            destroyRecognizer()
            setStatus("Mic chal nahi paya: ${e.message}")
        }
    }

    private fun destroyRecognizer() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    // ------------------------------------------------------------------
    // TTS — sirf task complete / error par
    // ------------------------------------------------------------------

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale("hi", "IN"))
                if (res == TextToSpeech.LANG_MISSING_DATA ||
                    res == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    tts?.setLanguage(Locale.ENGLISH)
                }
            }
        }
    }

    private fun speak(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        try {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "emi_${System.currentTimeMillis()}")
        } catch (_: Exception) {
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
