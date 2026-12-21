package com.shidongliang.qrscanner

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

object PhotoUtil {
    /** 手机型号：厂商 + 型号拼可读名（型号已含厂商名时不重复，如 HUAWEI / Mate 60、Xiaomi 14） */
    val deviceModel: String by lazy {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        when {
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() || model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }.replaceFirstChar { it.uppercase() }
    }

    fun qualityParams(quality: String): Pair<Int, Int> = when (quality) { // maxSide, jpegQuality
        "低" -> 1280 to 60
        "中" -> 1920 to 78
        "高" -> 3000 to 90
        else -> 4032 to 98 // 最高：与 iOS 一致封顶 4032px 宽
    }
    fun process(bitmap: Bitmap, quality: String): Bitmap {
        val (maxSide, _) = qualityParams(quality)
        val longest = max(bitmap.width, bitmap.height)
        var result = bitmap
        if (longest > maxSide) {
            val scale = maxSide.toFloat() / longest
            result = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        }
        return sharpen(result)
    }
    /** 轻锐化（3x3 卷积），大图先在原尺寸做，失败原样返回 */
    private fun sharpen(src: Bitmap): Bitmap = try {
        val w = src.width; val h = src.height
        if (w < 3 || h < 3 || w.toLong() * h > 20_000_000L) src else {
            val pixels = IntArray(w * h); src.getPixels(pixels, 0, w, 0, 0, w, h)
            val out = pixels.copyOf()
            val amount = 0.35f
            for (y in 1 until h - 1) {
                var idx = y * w + 1
                for (x in 1 until w - 1) {
                    val c = pixels[idx]
                    val blurR = (Color.red(pixels[idx-1]) + Color.red(pixels[idx+1]) + Color.red(pixels[idx-w]) + Color.red(pixels[idx+w])) / 4
                    val blurG = (Color.green(pixels[idx-1]) + Color.green(pixels[idx+1]) + Color.green(pixels[idx-w]) + Color.green(pixels[idx+w])) / 4
                    val blurB = (Color.blue(pixels[idx-1]) + Color.blue(pixels[idx+1]) + Color.blue(pixels[idx-w]) + Color.blue(pixels[idx+w])) / 4
                    val r = (Color.red(c) + (Color.red(c) - blurR) * amount).toInt().coerceIn(0, 255)
                    val g = (Color.green(c) + (Color.green(c) - blurG) * amount).toInt().coerceIn(0, 255)
                    val b = (Color.blue(c) + (Color.blue(c) - blurB) * amount).toInt().coerceIn(0, 255)
                    out[idx] = Color.rgb(r, g, b); idx++
                }
            }
            Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        }
    } catch (e: Exception) { src }

    fun watermarkColor(settings: Settings): Int {
        settings.watermarkCustomColorHex?.let {
            try { return Color.parseColor("#" + it.removePrefix("#")) } catch (e: Exception) { }
        }
        return when (settings.watermarkColor) {
            "黑色" -> Color.BLACK
            "黄色" -> Color.rgb(255, 204, 0)
            "红色" -> Color.rgb(255, 59, 48)
            "绿色" -> Color.rgb(52, 199, 89)
            else -> Color.WHITE
        }
    }

    /** 签名可选字体：与 iOS 互通的标识 + 显示名（绘制时映射到安卓字体族，中文字形多由系统回退） */
    val signatureFonts = SignatureFonts.options

    /** 水印：左下半透明黑底（alpha 0.45）+ 时间/方向/内容/位置，与 iOS 排版一致 */
    fun watermarked(image: Bitmap, content: String?, direction: String?, settings: Settings, locationText: String?): Bitmap {
        val result = image.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(result)
        val layoutScale = max(image.width / 1280f, 1f)
        val textScale = layoutScale * settings.watermarkFontScale
        val (timeBase, contentBase) = when (settings.watermarkFontSize) {
            "小" -> 13f to 10f; "大" -> 27f to 22f; else -> 20f to 16f
        }
        val color = watermarkColor(settings)
        fun paint(size: Float, bold: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; textSize = size * textScale
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        val timePaint = paint(timeBase, true)
        val contentPaint = paint(contentBase, false)
        val locationPaint = paint(contentBase, true)
        val directionPaint = paint(contentBase * 1.25f, true)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        fun trunc(s: String) = if (s.length > 30) s.take(30) + "..." else s
        val lines = mutableListOf<Pair<String, Paint>>()
        lines.add(time to timePaint)
        if (!direction.isNullOrBlank()) lines.add(direction to directionPaint)
        if (!content.isNullOrEmpty()) lines.add(trunc(content) to contentPaint)
        if (settings.showLocationInWatermark && !locationText.isNullOrEmpty()) lines.add(trunc(locationText) to locationPaint)
        // 手机型号与签名文字不在主水印框里，单独放照片右下角（见下方）
        val padding = 12f * textScale
        val spacing = 4f * textScale
        val maxWidth = image.width - 40f * layoutScale
        var boxW = 0f; var boxH = padding * 2
        for ((text, p) in lines) {
            var t = text
            while (p.measureText(t) > maxWidth && t.length > 4) t = t.dropLast(1)
            boxW = max(boxW, p.measureText(t))
            boxH += p.fontMetrics.let { it.descent - it.ascent } + spacing
        }
        boxH -= spacing
        boxW += padding * 2
        val x = 16f * layoutScale
        val y = image.height - boxH - 30f * layoutScale
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.argb(115, 0, 0, 0) } // 0.45 alpha
        canvas.drawRoundRect(RectF(x, y, x + boxW, y + boxH), 10f * textScale, 10f * textScale, bg)
        var drawY = y + padding
        for ((text, p) in lines) {
            var t = text
            while (p.measureText(t) > maxWidth && t.length > 4) t = t.dropLast(1)
            drawY += -p.fontMetrics.ascent
            canvas.drawText(t, x + padding, drawY, p)
            drawY += p.fontMetrics.descent + spacing
        }
        // 右下角单独一框：手机型号文字 + 签名文字（所选字体），右对齐，半透明底与主水印一致
        val modelText = if (deviceModel.isNotEmpty()) trunc("型号：$deviceModel") else null
        val sigText = settings.signatureText.trim().takeIf { it.isNotEmpty() }?.let { trunc(it) }
        val sigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = contentBase * 1.6f * textScale
            typeface = try { Typeface.create(SignatureFonts.familyOf(settings.signatureFont), Typeface.NORMAL) }
                catch (e: Exception) { Typeface.DEFAULT }
        }
        if (modelText != null || sigText != null) {
            var model = modelText ?: ""
            while (model.isNotEmpty() && contentPaint.measureText(model) > maxWidth && model.length > 4)
                model = model.dropLast(1)
            var sig = sigText ?: ""
            while (sig.isNotEmpty() && sigPaint.measureText(sig) > maxWidth && sig.length > 2)
                sig = sig.dropLast(1)
            val modelW = if (model.isEmpty()) 0f else contentPaint.measureText(model)
            val modelH = if (model.isEmpty()) 0f
                else contentPaint.fontMetrics.let { it.descent - it.ascent }
            val sigW = if (sig.isEmpty()) 0f else sigPaint.measureText(sig)
            val sigH = if (sig.isEmpty()) 0f
                else sigPaint.fontMetrics.let { it.descent - it.ascent }
            val rBoxW = max(modelW, sigW) + padding * 2
            var rBoxH = padding * 2 + modelH + sigH
            if (modelH > 0f && sigH > 0f) rBoxH += spacing
            val rx = image.width - 16f * layoutScale - rBoxW
            val ry = image.height - 30f * layoutScale - rBoxH
            canvas.drawRoundRect(RectF(rx, ry, rx + rBoxW, ry + rBoxH),
                10f * textScale, 10f * textScale, bg)
            var rDrawY = ry + padding
            if (model.isNotEmpty()) {
                rDrawY += -contentPaint.fontMetrics.ascent
                canvas.drawText(model, rx + rBoxW - padding - modelW, rDrawY, contentPaint)
                rDrawY += contentPaint.fontMetrics.descent + spacing
            }
            if (sig.isNotEmpty()) {
                rDrawY += -sigPaint.fontMetrics.ascent
                canvas.drawText(sig, rx + rBoxW - padding - sigW, rDrawY, sigPaint)
            }
        }
        return result
    }

    /**
     * 保存到系统相册 Pictures/车架号识别，写 GPS EXIF（新鲜坐标）+ 诊断 UserComment。
     * 返回 1=已进系统相册，2=无相册写权限改存应用目录，0=失败。
     * 安卓 10+ 走 MediaStore 分区存储；安卓 8/9 写公共 Pictures 目录（需 WRITE_EXTERNAL_STORAGE，
     * 清单已声明 maxSdk 28 并在启动时申请），再通知媒体库扫描。
     */
    fun saveToGallery(context: Context, bitmap: Bitmap, quality: String, location: Location?, diagnostic: String): Int {
        var pendingUri: android.net.Uri? = null
        return try {
            val (_, jpegQuality) = qualityParams(quality)
            val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it) }.toByteArray()
            val tmp = File(context.cacheDir, "photo_${System.currentTimeMillis()}.jpg")
            tmp.writeBytes(bytes)
            try {
                val exif = ExifInterface(tmp.absolutePath)
                exif.setAttribute(ExifInterface.TAG_USER_COMMENT, diagnostic)
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL,
                    SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date()))
                if (location != null && System.currentTimeMillis() - location.time <= 10 * 60 * 1000) {
                    exif.setLatLong(location.latitude, location.longitude)
                    val utc = SimpleDateFormat("yyyy:MM:dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                    val utcTime = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                    exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, utc.format(Date(location.time)))
                    exif.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, utcTime.format(Date(location.time)))
                }
                exif.saveAttributes()
            } catch (e: Exception) { }
            val data = tmp.readBytes(); tmp.delete()
            val name = "车架号识别_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}_${System.currentTimeMillis() % 1000}.jpg"
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/车架号识别")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return 0
                pendingUri = uri
                context.contentResolver.openOutputStream(uri)?.use { it.write(data) } ?: run {
                    context.contentResolver.delete(uri, null, null); return 0
                }
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
                1
            } else {
                @Suppress("DEPRECATION")
                val publicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "车架号识别")
                val target = try {
                    if (!publicDir.exists()) publicDir.mkdirs()
                    File(publicDir, name).also { it.writeBytes(data) }
                } catch (e: Exception) { null }
                if (target != null) {
                    android.media.MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath),
                        arrayOf("image/jpeg"), null)
                    1
                } else {
                    // 没给存储权限：退到应用专属目录，照片不丢，并明确告知位置
                    val fallbackDir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "车架号识别")
                    if (!fallbackDir.exists()) fallbackDir.mkdirs()
                    File(fallbackDir, name).writeBytes(data)
                    2
                }
            }
        } catch (e: Exception) {
            // 失败时清掉 MediaStore 里的 pending 占位，不留相册里的坏图
            pendingUri?.let { try { context.contentResolver.delete(it, null, null) } catch (e2: Exception) { } }
            0
        }
    }
}

class LocationHelper(private val context: Context) {
    var currentLocation: Location? = null; private set
    var currentAddress: String? = null; private set
    var currentArea: String? = null; private set
    var accuracy: Float? = null; private set
    var onUpdate: (() -> Unit)? = null
    private var bestAccuracy = Float.MAX_VALUE
    private var lastGeocodeAt = 0L
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var timeoutRunnable: Runnable? = null
    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val age = System.currentTimeMillis() - location.time
            if (age > 10_000 || !location.hasAccuracy()) return
            if (location.accuracy <= 100f) { currentLocation = location; accuracy = location.accuracy }
            if (location.accuracy >= bestAccuracy) { if (location.accuracy <= 10f) pause(); return }
            bestAccuracy = location.accuracy; accuracy = location.accuracy
            if (location.accuracy <= 10f) pause()
            if (location.accuracy > 100f) return
            val now = System.currentTimeMillis()
            if (now - lastGeocodeAt < 5000 && location.accuracy > bestAccuracy - 10) return
            lastGeocodeAt = now
            Thread {
                try {
                    @Suppress("DEPRECATION")
                    val list: List<Address>? = Geocoder(context, Locale.CHINA).getFromLocation(location.latitude, location.longitude, 1)
                    val addr = list?.firstOrNull()
                    if (addr != null) {
                        val name = addr.featureName ?: ""
                        val road = addr.thoroughfare ?: ""
                        val city = addr.locality ?: addr.adminArea ?: ""
                        val parts = listOf(name, road, city).filter { it.isNotEmpty() }.distinct()
                        currentAddress = parts.joinToString(" ").ifEmpty { addr.getAddressLine(0) }
                        currentArea = (city + (addr.subLocality ?: "")).ifEmpty { null }
                        mainHandler.post { onUpdate?.invoke() }
                    }
                } catch (e: Exception) { }
            }.start()
            onUpdate?.invoke()
        }
        @Deprecated("deprecated") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }
    @android.annotation.SuppressLint("MissingPermission")
    fun start() {
        try {
            // 防重复挂：先摘旧监听和旧超时，再重新挂，start 调多少次都只有一份
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            try { manager.removeUpdates(listener) } catch (e: Exception) { }
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (manager.isProviderEnabled(provider)) manager.requestLocationUpdates(provider, 1000L, 0f, listener)
            }
            // 30 秒超时停，避免 GPS 一直耗电
            val timeout = Runnable { pause() }
            timeoutRunnable = timeout
            mainHandler.postDelayed(timeout, 30_000)
        } catch (e: Exception) { }
    }
    fun pause() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }; timeoutRunnable = null
        try { manager.removeUpdates(listener) } catch (e: Exception) { }
    }
    fun refresh() { bestAccuracy = Float.MAX_VALUE; lastGeocodeAt = 0; start() }
    fun searchPlaces(query: String, callback: (List<Triple<String,String,Double>>) -> Unit) {
        Thread {
            val out = mutableListOf<Triple<String,String,Double>>()
            try {
                @Suppress("DEPRECATION")
                val results: List<Address>? = if (currentLocation != null) {
                    Geocoder(context, Locale.CHINA).getFromLocationName(query, 10,
                        currentLocation!!.latitude - 0.05, currentLocation!!.longitude - 0.05,
                        currentLocation!!.latitude + 0.05, currentLocation!!.longitude + 0.05)
                } else Geocoder(context, Locale.CHINA).getFromLocationName(query, 10)
                results?.forEach { addr ->
                    val name = addr.featureName ?: addr.getAddressLine(0) ?: query
                    val line = addr.getAddressLine(0) ?: ""
                    val dist = if (currentLocation != null) {
                        val r = FloatArray(1)
                        Location.distanceBetween(currentLocation!!.latitude, currentLocation!!.longitude, addr.latitude, addr.longitude, r)
                        r[0].toDouble()
                    } else 0.0
                    out.add(Triple(name, line, dist))
                }
            } catch (e: Exception) { }
            mainHandler.post { callback(out) }
        }.start()
    }
}
