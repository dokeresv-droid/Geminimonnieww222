package com.helper.monniautowake

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlin.coroutines.resume

class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var windowManager: WindowManager? = null
    private var floatingBtn: Button? = null

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var isRunningBot = false
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    data class SlotInfo(
        val index: Int,
        val monniName: String,
        val searchKeyword: String,
        val replaceBtnX: Float,
        val replaceBtnY: Float,
        val wakeBtnSampleX: Int,
        val wakeBtnSampleY: Int
    )

    private val slots = listOf(
        SlotInfo(0, "Mole Mika", "Mika", 605f, 365f, 760, 440),
        SlotInfo(1, "Gnome Greta", "Greta", 605f, 755f, 760, 830),
        SlotInfo(2, "Penguin Polar", "Polar", 605f, 1145f, 760, 1220),
        SlotInfo(3, "Goat Gia", "Gia", 605f, 1535f, 760, 1610),
        SlotInfo(4, "Snail Sunny", "Sunny", 605f, 1925f, 760, 2000)
    )

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "monni_bot_channel")
            .setContentTitle("Monni Wake Bot")
            .setContentText("Ожидание запуска...")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(101, notification)

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data: Intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("DATA")
        } ?: return START_NOT_STICKY

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resultCode, data)

        setupVirtualDisplay()
        showFloatingButton()
        startMainLoop()

        return START_STICKY
    }

    private fun setupVirtualDisplay() {
        val width = 1080
        val height = 2400
        val density = resources.displayMetrics.densityDpi
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MonniScreen",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun showFloatingButton() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        floatingBtn = Button(this).apply {
            text = "▶ СТАРТ"
            setBackgroundColor(Color.parseColor("#2E7D32"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                isRunningBot = !isRunningBot
                if (isRunningBot) {
                    text = "⏸ ПАУЗА"
                    setBackgroundColor(Color.parseColor("#C62828"))
                } else {
                    text = "▶ СТАРТ"
                    setBackgroundColor(Color.parseColor("#2E7D32"))
                }
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 140
        }

        windowManager?.addView(floatingBtn, params)
    }

    private fun captureBitmap(): Bitmap? {
        val image = imageReader?.acquireLatestImage() ?: return null
        val planes = image.planes
        val buffer = planes[0].buffer
        val pixelStride = planes[0].pixelStride
        val rowStride = planes[0].rowStride
        val rowPadding = rowStride - pixelStride * 1080
        val bitmap = Bitmap.createBitmap(
            1080 + rowPadding / pixelStride,
            2400,
            Bitmap.Config.ARGB_8888
        )
        bitmap.copyPixelsFromBuffer(buffer)
        image.close()
        return Bitmap.createBitmap(bitmap, 0, 0, 1080, 2400)
    }

    private fun isGreenWakeButton(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return g > 150 && g > r + 70 && g > b + 40
    }

    private fun startMainLoop() {
        scope.launch {
            while (isActive) {
                delay(2500L)
                if (!isRunningBot) continue
                val clicker = AutoClickService.instance ?: continue
                val bmp = captureBitmap() ?: continue

                for (slot in slots) {
                    if (!isRunningBot) break
                    val pixel = bmp.getPixel(slot.wakeBtnSampleX, slot.wakeBtnSampleY)
                    if (isGreenWakeButton(pixel)) {
                        swapAndRestoreSlot(clicker, slot)
                        delay(1200L)
                        break
                    }
                }
                bmp.recycle()
            }
        }
    }

    private suspend fun swapAndRestoreSlot(clicker: AutoClickService, slot: SlotInfo) {
        clicker.tap(slot.replaceBtnX, slot.replaceBtnY)
        delay(900L)

        clicker.tap(540f, 1180f)
        delay(900L)

        clicker.tap(slot.replaceBtnX, slot.replaceBtnY)
        delay(900L)

        for (attempt in 0 until 12) {
            if (!isRunningBot) return
            val screen = captureBitmap()
            if (screen != null) {
                val foundPoint = findTextCenter(screen, slot.searchKeyword)
                screen.recycle()
                if (foundPoint != null) {
                    clicker.tap(foundPoint.first, foundPoint.second)
                    delay(800L)
                    return
                }
            }
            clicker.swipe(540f, 1850f, 540f, 1150f, 350L)
            delay(650L)
        }
    }

    private suspend fun findTextCenter(bitmap: Bitmap, keyword: String): Pair<Float, Float>? {
        val image = InputImage.fromBitmap(bitmap, 0)
        val result: Text? = suspendCancellableCoroutine<Text?> { cont ->
            recognizer.process(image)
                .addOnSuccessListener { text -> if (cont.isActive) cont.resume(text) }
                .addOnFailureListener { if (cont.isActive) cont.resume(null) }
        } ?: return null
        for (block in result?.textBlocks.orEmpty()) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (box.centerY() > 950 && line.text.contains(keyword, ignoreCase = true)) {
                    return Pair(540f, box.centerY().toFloat())
                }
            }
        }
        return null
    }


    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            "monni_bot_channel",
            "Monni Wake Bot Service",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        floatingBtn?.let { windowManager?.removeView(it) }
        virtualDisplay?.release()
        mediaProjection?.stop()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
