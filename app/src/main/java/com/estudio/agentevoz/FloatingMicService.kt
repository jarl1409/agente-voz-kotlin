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
import kotlinx.coroutines.*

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
    private val scope = MainScope()
    private var turn: Job? = null
    private var expiry: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification())
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        addOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        turn?.cancel()
        expiry?.cancel()
        speech?.shutdown()
        listening = false
        setMicVisual(false)
        val prefs = getSharedPreferences("agente_voz", Context.MODE_PRIVATE)
        val config = Config.load(prefs)
        val phone = VoiceAgentService.instance ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        Diagnostics.active = "${config.profile} · ${config.model}"
        orchestrator = AgentOrchestrator(phone, LlmClient(config), android.os.SystemClock::elapsedRealtime)
        val voice = SpeechManager(this, config.strict || !prefs.getBoolean("network_voice", false))
        speech = voice
        voice.onResult = { text ->
            listening = false
            setMicVisual(false)
            expiry?.cancel()
            turn = scope.launch {
                // Un turno cancelado nunca publica sus opciones o confirmaciones.
                val agent = orchestrator?.nextTurn() ?: return@launch
                orchestrator?.state?.pending = null
                val start = android.os.SystemClock.elapsedRealtime()
                val reply = try {
                    val result = withContext(Dispatchers.IO) { agent.respond(text) }
                    Diagnostics.elapsed = android.os.SystemClock.elapsedRealtime() - start
                    orchestrator = agent
                    if (result.readAfter) {
                        delay(650)
                        val summary = withContext(Dispatchers.IO) { phone.screen()?.summary(short = true).orEmpty() }
                        "${result.text} $summary"
                    } else result.text
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Diagnostics.incidents.record(Issue.PROCESAMIENTO)
                    agent.state.pending = null
                    "No pude completar esa solicitud."
                }
                orchestrator = agent
                agent.state.spoken = reply
                agent.state.phase = Phase.SPEAKING
                agent.state.pending?.let { request ->
                    expiry = scope.launch {
                        delay(request.expires - android.os.SystemClock.elapsedRealtime())
                        if (agent.state.pending === request) agent.state.pending = null
                    }
                }
                voice.speak(reply) { listen() }
            }
        }
        voice.onError = { err ->
            orchestrator?.state?.phase = Phase.ERROR
            orchestrator?.state?.pending = null
            listening = false
            setMicVisual(false)
            Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
        }
        voice.initTts()
        return START_NOT_STICKY
    }

    private fun listen() {
        val state = orchestrator?.state ?: return
        state.phase = when {
            state.pending?.action != null -> Phase.WAITING_CONFIRMATION
            state.pending != null -> Phase.WAITING_CLARIFICATION
            else -> Phase.LISTENING
        }
        listening = true
        setMicVisual(true)
        speech?.listen()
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
            if (listening || turn?.isActive == true || orchestrator?.state?.phase == Phase.SPEAKING) {
                turn?.cancel()
                expiry?.cancel()
                speech?.stop()
                orchestrator?.state?.pending = null
                orchestrator?.state?.phase = Phase.IDLE
                listening = false
                setMicVisual(false)
            } else {
                listen()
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
            if (overlayView !== view) return@post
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
        Diagnostics.active = null
        scope.cancel()
        orchestrator = null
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
