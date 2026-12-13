package com.example.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.R
import com.example.core.NairoCoordinator
import com.example.core.NairoPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin

/**
 * Foreground overlay service displaying a draggable floating NAIRO orb over all apps.
 * - Single tap toggles voice listening ON/OFF (or interrupts active speech).
 * - Long press reveals a compact quick-action menu ("Read Screen", "Open App", "Mute", "Hide").
 * - Dragging smoothly moves the orb and snaps to the nearest screen edge on release.
 */
class FloatingBubbleService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var coordinator: NairoCoordinator
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var orbView: NairoOrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var quickMenuView: LinearLayout? = null
    private var quickMenuParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        coordinator = NairoCoordinator.getInstance(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_BUBBLE -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (orbView == null) {
            attachFloatingOrb()
        }

        isRunning = true
        coordinator.setBubbleRunning(true)

        serviceScope.launch {
            coordinator.state.collect { uiState ->
                orbView?.updatePhase(uiState.phase, uiState.audioLevel)
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        coordinator.setBubbleRunning(false)
        coordinator.stopAllVoiceActivity()
        dismissQuickMenu()
        orbView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        orbView = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("ClickableViewAccessibility")
    private fun attachFloatingOrb() {
        val density = resources.displayMetrics.density
        val orbSizePx = (64 * density).toInt()
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            orbSizePx,
            orbSizePx,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenWidth - orbSizePx - (16 * density).toInt()
            y = (screenHeight * 0.35f).toInt()
        }

        val orb = NairoOrbView(this)
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            if (!isDragging) {
                longPressTriggered = true
                triggerHaptic(orb)
                toggleQuickMenu()
            }
        }

        orb.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    longPressTriggered = false
                    view.postDelayed(longPressRunnable, longPressTimeout)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                        view.removeCallbacks(longPressRunnable)
                        dismissQuickMenu()
                    }
                    if (isDragging) {
                        params.x = (initialX + dx).coerceIn(0, screenWidth - orbSizePx)
                        params.y = (initialY + dy).coerceIn(0, screenHeight - orbSizePx)
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(longPressRunnable)
                    if (isDragging) {
                        snapToNearestEdge(view, params, orbSizePx, screenWidth, (12 * density).toInt())
                    } else if (!longPressTriggered) {
                        dismissQuickMenu()
                        triggerHaptic(view)
                        coordinator.toggleVoiceFromOverlayOrApp(fromOverlay = true)
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(longPressRunnable)
                    true
                }

                else -> false
            }
        }

        orbView = orb
        orbParams = params
        windowManager.addView(orb, params)
    }

    private fun snapToNearestEdge(
        view: View,
        params: WindowManager.LayoutParams,
        orbSizePx: Int,
        screenWidth: Int,
        marginPx: Int
    ) {
        val centerX = params.x + orbSizePx / 2
        val targetX = if (centerX < screenWidth / 2) {
            marginPx
        } else {
            screenWidth - orbSizePx - marginPx
        }
        val startX = params.x
        ValueAnimator.ofInt(startX, targetX).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                params.x = animator.animatedValue as Int
                try {
                    if (view.isAttachedToWindow) {
                        windowManager.updateViewLayout(view, params)
                    }
                } catch (_: Exception) {
                }
            }
            start()
        }
    }

    private fun toggleQuickMenu() {
        if (quickMenuView != null) {
            dismissQuickMenu()
            return
        }
        val anchor = orbParams ?: return
        val density = resources.displayMetrics.density
        val screenWidth = resources.displayMetrics.widthPixels

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (12 * density).toInt(),
                (10 * density).toInt(),
                (12 * density).toInt(),
                (10 * density).toInt()
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * density
                setColor(Color.parseColor("#EE0E1526"))
                setStroke((1.2f * density).toInt(), Color.parseColor("#6622D3EE"))
            }
        }

        fun addActionItem(label: String, textColor: Int = Color.WHITE, onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(
                    (12 * density).toInt(),
                    (10 * density).toInt(),
                    (12 * density).toInt(),
                    (10 * density).toInt()
                )
                setOnClickListener {
                    dismissQuickMenu()
                    onClick()
                }
            }
            container.addView(tv)
        }

        addActionItem("Read Screen", Color.parseColor("#22D3EE")) {
            coordinator.sendUserQuery("Read my current screen and summarize what's visible.")
        }
        addActionItem("Open NAIRO") {
            coordinator.openMainApp()
        }
        addActionItem("Stop Voice") {
            coordinator.stopAllVoiceActivity()
        }
        addActionItem("Hide Bubble", Color.parseColor("#FCA5A5")) {
            stopSelf()
        }

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val menuWidth = (168 * density).toInt()
        val orbOnRight = anchor.x > screenWidth / 2
        val menuX = if (orbOnRight) {
            (anchor.x - menuWidth - (8 * density).toInt()).coerceAtLeast((8 * density).toInt())
        } else {
            (anchor.x + (72 * density).toInt()).coerceAtMost(screenWidth - menuWidth - (8 * density).toInt())
        }

        val menuParams = WindowManager.LayoutParams(
            menuWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = menuX
            y = anchor.y.coerceAtLeast((24 * density).toInt())
        }

        quickMenuView = container
        quickMenuParams = menuParams
        try {
            windowManager.addView(container, menuParams)
        } catch (_: Exception) {
            quickMenuView = null
        }
    }

    private fun dismissQuickMenu() {
        quickMenuView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        quickMenuView = null
        quickMenuParams = null
    }

    private fun triggerHaptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(20L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(
                        VibrationEffect.createOneShot(20L, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(20L)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channelId = getString(R.string.bubble_notification_channel_id)
            val channelName = getString(R.string.bubble_notification_channel_name)
            val channel = NotificationChannel(
                channelId,
                channelName,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.bubble_notification_text)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, FloatingBubbleService::class.java).apply {
            action = ACTION_STOP_BUBBLE
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, getString(R.string.bubble_notification_channel_id))
            .setContentTitle(getString(R.string.bubble_notification_title))
            .setContentText(getString(R.string.bubble_notification_text))
            .setSmallIcon(R.drawable.ic_nairo_notification)
            .setOngoing(true)
            .setContentIntent(openPendingIntent)
            .addAction(0, getString(R.string.bubble_action_open), openPendingIntent)
            .addAction(0, getString(R.string.bubble_action_stop), stopPendingIntent)
            .build()
    }

    /**
     * Custom Canvas-drawn luminous orb reflecting NAIRO's live phase (Idle, Listening, Thinking, Speaking).
     */
    private class NairoOrbView(context: Context) : View(context) {
        private var currentPhase = NairoPhase.IDLE
        private var audioLevel = 0f
        private var animProgress = 0f

        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }

        private val pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                animProgress = it.animatedValue as Float
                invalidate()
            }
        }

        init {
            pulseAnimator.start()
        }

        fun updatePhase(phase: NairoPhase, level: Float) {
            currentPhase = phase
            audioLevel = level
            invalidate()
        }

        override fun onDetachedFromWindow() {
            pulseAnimator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val maxRadius = (width.coerceAtMost(height) / 2f) * 0.92f
            val pulseWave = (sin(animProgress * Math.PI * 2.0) * 0.5 + 0.5).toFloat()

            val primaryColor: Int
            val secondaryColor: Int
            val haloAlpha: Int

            when (currentPhase) {
                NairoPhase.LISTENING -> {
                    primaryColor = Color.parseColor("#22D3EE")
                    secondaryColor = Color.parseColor("#06B6D4")
                    haloAlpha = (95 + (audioLevel * 120)).toInt().coerceIn(80, 220)
                }
                NairoPhase.THINKING -> {
                    primaryColor = Color.parseColor("#818CF8")
                    secondaryColor = Color.parseColor("#6366F1")
                    haloAlpha = (90 + (pulseWave * 90)).toInt()
                }
                NairoPhase.SPEAKING -> {
                    primaryColor = Color.parseColor("#34D399")
                    secondaryColor = Color.parseColor("#22D3EE")
                    haloAlpha = (95 + (pulseWave * 85)).toInt()
                }
                NairoPhase.ERROR -> {
                    primaryColor = Color.parseColor("#F87171")
                    secondaryColor = Color.parseColor("#EF4444")
                    haloAlpha = 110
                }
                NairoPhase.IDLE -> {
                    primaryColor = Color.parseColor("#22D3EE")
                    secondaryColor = Color.parseColor("#4F46E5")
                    haloAlpha = (45 + (pulseWave * 35)).toInt()
                }
            }

            // Outer ambient glow
            val outerScale = when (currentPhase) {
                NairoPhase.LISTENING -> 0.78f + (audioLevel * 0.22f)
                else -> 0.75f + (pulseWave * 0.12f)
            }
            haloPaint.color = primaryColor
            haloPaint.alpha = haloAlpha
            canvas.drawCircle(cx, cy, maxRadius * outerScale, haloPaint)

            // Core gradient sphere
            val coreRadius = maxRadius * 0.64f
            corePaint.shader = LinearGradient(
                cx - coreRadius,
                cy - coreRadius,
                cx + coreRadius,
                cy + coreRadius,
                primaryColor,
                secondaryColor,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, coreRadius, corePaint)

            // Inner orbital ring
            ringPaint.color = Color.WHITE
            ringPaint.alpha = if (currentPhase == NairoPhase.IDLE) 130 else 220
            ringPaint.strokeWidth = maxRadius * 0.06f
            canvas.drawCircle(cx, cy, coreRadius * 0.74f, ringPaint)

            // Center neural dot / pulsing core
            val dotRadius = if (currentPhase == NairoPhase.LISTENING) {
                coreRadius * (0.22f + audioLevel * 0.14f)
            } else {
                coreRadius * (0.18f + pulseWave * 0.06f)
            }
            dotPaint.alpha = 240
            canvas.drawCircle(cx, cy, dotRadius, dotPaint)
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 4109
        const val ACTION_STOP_BUBBLE = "com.example.action.STOP_BUBBLE"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, FloatingBubbleService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingBubbleService::class.java))
        }
    }
}
