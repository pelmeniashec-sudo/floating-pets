package com.example.floatingpets

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.random.Random

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val pets = mutableListOf<FloatingPetView>()
    private val handler = Handler(Looper.getMainLooper())
    private var lastFrame = 0L

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0f, 0.05f)
            lastFrame = now
            for (p in pets) p.step(dt)
            handler.postDelayed(this, 16)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startForeground(NOTIF_ID, buildNotification())
        loadAllPets()
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD) loadAllPets()
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        removeAllPets()
        super.onDestroy()
    }

    private fun removeAllPets() {
        for (p in pets) { try { wm.removeView(p) } catch (_: Exception) {} }
        pets.clear()
    }

    private fun loadAllPets() {
        removeAllPets()
        val repo = PetRepository(this)
        val (sw, sh) = screenSize()
        val floorOffset = (48 * resources.displayMetrics.density).toInt()
        for (f in repo.listPets()) {
            val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: continue
            addPet(bmp, sw, sh, floorOffset)
        }
    }

    private fun screenSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val p = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(p)
            p.x to p.y
        }

    private fun addPet(bitmap: Bitmap, sw: Int, sh: Int, floor: Int) {
        val pet = FloatingPetView(this, bitmap, sw, sh, floor)
        val sx = Random.nextInt(0, maxOf(1, sw - pet.desiredWidth)).toFloat()
        val sy = (sh - pet.desiredHeight - floor).toFloat()
        pet.placeInitial(sx, sy)
        pet.launch()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val lp = WindowManager.LayoutParams(
            pet.desiredWidth, pet.desiredHeight, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = pet.x.toInt()
            y = pet.y.toInt()
        }
        try {
            wm.addView(pet, lp)
            pets.add(pet)
        } catch (_: Exception) {}
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Питомцы", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Питомцы бегают по экрану")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "overlay_channel"
        const val NOTIF_ID = 1
        const val ACTION_RELOAD = "com.example.floatingpets.RELOAD"
    }
}

class FloatingPetView(
    context: Context,
    bitmap: Bitmap,
    private val screenW: Int,
    private val screenH: Int,
    private val floorOffsetPx: Int
) : View(context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    val scaledBitmap: Bitmap = run {
        val targetW = 180.coerceAtMost(bitmap.width)
        val ratio = targetW.toFloat() / bitmap.width
        Bitmap.createScaledBitmap(bitmap, targetW, (bitmap.height * ratio).toInt(), true)
    }
    val desiredWidth = scaledBitmap.width
    val desiredHeight = scaledBitmap.height

    var x = 0f
    var y = 0f
    var vx = 0f
    var vy = 0f

    private var dragging = false
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var lastTouchTime = 0L
    private var dragVx = 0f
    private var dragVy = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val floorY get() = (screenH - desiredHeight - floorOffsetPx).toFloat()

    fun placeInitial(px: Float, py: Float) { x = px; y = py; applyLayout() }

    fun launch() {
        vy = -700f
        vx = (Random.nextFloat() - 0.5f) * 500f
    }

    fun step(dt: Float) {
        if (dragging) return
        vy += 2400f * dt
        x += vx * dt
        y += vy * dt
        if (y >= floorY) {
            y = floorY
            vy = if (abs(vy) < 150f) 0f else -vy * 0.55f
            vx *= 0.9f
            if (abs(vx) < 30f && Random.nextFloat() < 0.015f) {
                vx = (Random.nextFloat() - 0.5f) * 600f
                vy = -600f - Random.nextFloat() * 400f
            }
        }
        if (x < 0f) { x = 0f; vx = -vx * 0.7f }
        if (x > screenW - desiredWidth) { x = (screenW - desiredWidth).toFloat(); vx = -vx * 0.7f }
        applyLayout()
    }

    private fun applyLayout() {
        val lp = layoutParams as? WindowManager.LayoutParams ?: return
        lp.x = x.toInt()
        lp.y = y.toInt()
        try { wm.updateViewLayout(this, lp) } catch (_: Exception) {}
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(desiredWidth, desiredHeight)

    override fun onDraw(canvas: Canvas) { canvas.drawBitmap(scaledBitmap, 0f, 0f, paint) }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                lastRawX = event.rawX; lastRawY = event.rawY
                lastTouchTime = SystemClock.uptimeMillis()
                vx = 0f; vy = 0f; dragVx = 0f; dragVy = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - lastRawX
                val dy = event.rawY - lastRawY
                x = (x + dx).coerceIn(0f, (screenW - desiredWidth).toFloat())
                y = (y + dy).coerceIn(0f, (screenH - desiredHeight).toFloat())
                val now = SystemClock.uptimeMillis()
                val dtSec = (now - lastTouchTime).coerceAtLeast(1L) / 1000f
                dragVx = dx / dtSec
                dragVy = dy / dtSec
                lastRawX = event.rawX; lastRawY = event.rawY; lastTouchTime = now
                applyLayout()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                vx = dragVx.coerceIn(-3000f, 3000f)
                vy = dragVy.coerceIn(-3000f, 3000f)
            }
        }
        return true
    }
}
