package com.estudio.agentevoz

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.WindowManager
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageView
import android.widget.Toast
import kotlin.math.abs

class FloatingMicService : Service() {

    companion object {
        private const val CHANNEL_ID = "floating_mic"
        private const val NOTIF_ID = 1

        fun start(context: Context) {
            val intent = Intent(context, FloatingMicService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingMicService::class.java))
        }
    }

    private lateinit var windowManager: WindowManager
    private var overlayView: android.view.View? = null
    private var speech: SpeechManager? = null
    private var orchestrator: AgentOrchestrator? = null
    private var listening = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification())
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        speech = SpeechManager(this)
        speech?.initTts()

        val prefs = getSharedPreferences("agente_voz", Context.MODE_PRIVATE)
        val baseUrl = prefs.getString("base_url", LlmClient.DEFAULT_BASE_URL)
            ?: LlmClient.DEFAULT_BASE_URL
        val apiKey = prefs.getString("api_key", "") ?: ""
        val model = prefs.getString("model", LlmClient.DEFAULT_MODEL) ?: LlmClient.DEFAULT_MODEL
        val sessionId = LlmClient.getOrCreateSessionId(this)
        val llm = LlmClient(baseUrl, apiKey, model, sessionId)
        orchestrator = AgentOrchestrator(this, speech!!, llm)

        speech?.onResult = { text ->
            listening = false
            setMicVisual(false)
            orchestrator?.onUserSpoke(text)
        }
        speech?.onError = { err ->
            listening = false
            setMicVisual(false)
            Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
        }

        addOverlay()
    }

    private fun addOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_mic_button, null)
        val prefs = getSharedPreferences("agente_voz", Context.MODE_PRIVATE)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.TOP
            x = prefs.getInt("mic_x", 24)
            y = prefs.getInt("mic_y", 160)
        }
        val mic: ImageView = view.findViewById(R.id.iv_mic)
        mic.setOnClickListener {
            if (listening) {
                speech?.stopListening()
                listening = false
                setMicVisual(false)
            } else {
                listening = true
                setMicVisual(true)
                speech?.listen()
            }
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = params.x
        var startY = params.y
        var dragged = false
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        mic.setOnTouchListener { touchedView, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.rawX - downRawX
                    val deltaY = event.rawY - downRawY
                    if (!dragged && (abs(deltaX) > touchSlop || abs(deltaY) > touchSlop)) {
                        dragged = true
                    }
                    if (dragged) {
                        params.x = (startX - deltaX.toInt()).coerceAtLeast(0)
                        params.y = (startY + deltaY.toInt()).coerceAtLeast(0)
                        clampOverlayPosition(params, view)
                        windowManager.updateViewLayout(view, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragged) {
                        prefs.edit().putInt("mic_x", params.x).putInt("mic_y", params.y).apply()
                    } else {
                        touchedView.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }

        windowManager.addView(view, params)
        overlayView = view
        view.post {
            clampOverlayPosition(params, view)
            windowManager.updateViewLayout(view, params)
        }
    }

    private fun clampOverlayPosition(params: WindowManager.LayoutParams, view: View) {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        params.x = params.x.coerceIn(0, (screenWidth - view.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (screenHeight - view.height).coerceAtLeast(0))
    }

    private fun setMicVisual(active: Boolean) {
        val view = overlayView ?: return
        val mic = view.findViewById<ImageView>(R.id.iv_mic)
        mic.setImageResource(if (active) R.drawable.ic_mic_active else R.drawable.ic_mic)
    }

    override fun onDestroy() {
        overlayView?.let { windowManager.removeView(it) }
        overlayView = null
        speech?.shutdown()
        speech = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        createChannel()
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Asistente de voz")
            .setContentText("El asistente está activo")
            .setSmallIcon(R.drawable.ic_mic)
            .setContentIntent(pending)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Asistente de voz", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
