package com.shidongliang.qrscanner

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CaptureRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { App() } }
    }
}

enum class Screen { Scan, History, Today, Settings, Data, LocationPicker }

class CameraHolder {
    var camera: Camera? = null
    var imageCapture: ImageCapture? = null
    var previewView: PreviewView? = null
    var provider: ProcessCameraProvider? = null
    var previewUseCase: Preview? = null
    var analysis: ImageAnalysis? = null
    var analyzerExecutor: java.util.concurrent.ExecutorService? = null
    var maxZoom: Float = 1f
    var minZoom: Float = 1f
    @Volatile var viewWidth: Int = 0
    @Volatile var viewHeight: Int = 0
    @Volatile var bindGeneration: Int = 0
    var selector: CameraSelector? = null
    var lifecycleOwner: androidx.lifecycle.LifecycleOwner? = null
    /** 扫描页诊断行：实际协商分辨率/镜头/AF 状态，Ws 截图即可定位模糊原因 */
    var diag by mutableStateOf("相机诊断：等待绑定")
    @Volatile var diagBase: String = ""
    @Volatile var analysisSizeText: String = "-"
    @Volatile var afText: String = "-"
    @Volatile var diagLenses: String = ""
    @Volatile var manualFocusActive: Boolean = false
    @Volatile var lastAfUnlock: Long = 0
    fun refreshDiag() {
        diag = if (diagBase.isEmpty()) "相机诊断：等待绑定"
            else "$diagBase 分析$analysisSizeText AF:$afText" +
                (if (diagLenses.isEmpty()) "" else "\n镜头 $diagLenses")
    }
    /** 恢复连续对焦：AF 被单次触发锁死（已锁定 0.05m）时取消测光锁定并重申连续模式 */
    fun applyContinuousAf() {
        val cam = camera ?: return
        try {
            cam.cameraControl.cancelFocusAndMetering()
            val opts = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON)
                .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                .build()
            Camera2CameraControl.from(cam.cameraControl).captureRequestOptions = opts
        } catch (e: Exception) { }
    }
    /**
     * 拍照用例不常驻：预览+分析+4032 拍照三用例同绑时，多数机型（尤其 LIMITED 硬件等级）
     * 会把预览/分析流降级到低清，扫描界面整幅发糊。扫码时只绑预览+分析，
     * 拍照瞬间才动态绑 ImageCapture，拍完立即解绑，预览恢复高清。
     */
    fun ensureImageCapture(): ImageCapture? {
        imageCapture?.let { return it }
        val prov = provider ?: return null
        val owner = lifecycleOwner ?: return null
        val sel = selector ?: return null
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(
                androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        androidx.camera.core.resolutionselector.ResolutionStrategy(
                            android.util.Size(4032, 3024),
                            androidx.camera.core.resolutionselector.ResolutionStrategy
                                .FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                    .build())
            .build()
        return try {
            prov.bindToLifecycle(owner, sel, capture)
            imageCapture = capture
            capture
        } catch (e: Exception) { null }
    }
    fun releaseImageCapture() {
        val capture = imageCapture ?: return
        imageCapture = null
        try { provider?.unbind(capture) } catch (e: Exception) { }
    }
    fun setZoom(ratio: Float) {
        val z = ratio.coerceIn(minZoom, maxZoom)
        camera?.cameraControl?.setZoomRatio(z)
    }
    fun setTorch(on: Boolean) { camera?.cameraControl?.enableTorch(on) }
    fun tapFocus(x: Float, y: Float) {
        val pv = previewView ?: return
        val point = pv.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS).build()
        camera?.cameraControl?.startFocusAndMetering(action)
    }
    fun setManualFocus(enabled: Boolean, position: Float) {
        manualFocusActive = enabled
        val cam = camera ?: return
        try {
            val control = Camera2CameraControl.from(cam.cameraControl)
            val builder = CaptureRequestOptions.Builder()
            if (enabled) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                // position 0=近 1=远；LENS_FOCUS_DISTANCE 单位屈光度，近大远小
                builder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, (1f - position) * 10f)
            } else {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            control.captureRequestOptions = builder.build()
        } catch (e: Exception) { }
    }
}

/** 任意线程可调用：后台线程直接 Toast 会抛异常/不显示，统一切回主线程 */
fun Context.toast(msg: String) {
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    else android.os.Handler(android.os.Looper.getMainLooper()).post {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
fun Context.copyText(text: String) {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("车架号", text))
}
fun Context.clipboardText(): String? {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
}
fun Context.vibrateSuccess() {
    try {
        val vib = if (android.os.Build.VERSION.SDK_INT >= 31)
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        vib.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
    } catch (e: Exception) { }
}
fun barcodeName(format: Int): String = when (format) {
    Barcode.FORMAT_QR_CODE -> "QR Code"
    Barcode.FORMAT_AZTEC -> "Aztec"
    Barcode.FORMAT_PDF417 -> "PDF417"
    Barcode.FORMAT_DATA_MATRIX -> "Data Matrix"
    Barcode.FORMAT_EAN_8 -> "EAN-8"
    Barcode.FORMAT_EAN_13 -> "EAN-13"
    Barcode.FORMAT_UPC_E -> "UPC-E"
    Barcode.FORMAT_CODE_39 -> "Code 39"
    Barcode.FORMAT_CODE_93 -> "Code 93"
    Barcode.FORMAT_CODE_128 -> "Code 128"
    Barcode.FORMAT_ITF -> "Interleaved 2 of 5"
    Barcode.FORMAT_CODABAR -> "Codabar"
    Barcode.FORMAT_UPC_A -> "UPC-A"
    else -> "条形码"
}
fun isOneDimensional(format: Int) = format !in listOf(Barcode.FORMAT_QR_CODE, Barcode.FORMAT_AZTEC,
    Barcode.FORMAT_PDF417, Barcode.FORMAT_DATA_MATRIX)

/** ML Kit 客户端进程内共享：避免每次进扫码页/选相册都重建、模型重复加载 */
object MlKit {
    val barcodeScanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                // 只扫车辆标签/常用码制：全码制会拖慢每帧并增加误检；enableAllPotentialBarcodes 保留小码/远码召回
                .setBarcodeFormats(Barcode.FORMAT_CODE_128, Barcode.FORMAT_CODE_39,
                    Barcode.FORMAT_CODE_93, Barcode.FORMAT_QR_CODE, Barcode.FORMAT_DATA_MATRIX,
                    Barcode.FORMAT_PDF417, Barcode.FORMAT_AZTEC, Barcode.FORMAT_EAN_13,
                    Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E,
                    Barcode.FORMAT_ITF, Barcode.FORMAT_CODABAR)
                .enableAllPotentialBarcodes().build())
    }
    val textRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
}

@Composable
fun App() {
    val context = LocalContext.current
    val store = remember { RecordStore(context) }
    val settings = remember { Settings(context) }
    val locationHelper = remember { LocationHelper(context) }
    val records = remember { mutableStateListOf<ScanRecord>() }
    var brands by remember { mutableStateOf<Map<String,String>>(emptyMap()) }
    var screen by remember { mutableStateOf(Screen.Scan) }
    var settingsTick by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    // 数据库写操作全部进单线程串行队列：插入/删/改方向/清空/品牌按调用顺序执行，
    // 取消（删）不会被先发的插入追上复活，选方向也不会被后到的插入覆盖丢方向。
    val dbExecutor = remember { java.util.concurrent.Executors.newSingleThreadExecutor() }
    fun dbOp(block: () -> Unit) { dbExecutor.execute { try { block() } catch (e: Exception) { } } }
    // 启动加载完成前的记录操作先排队，加载完按序应用到完整列表上，不丢不乱
    val pendingOps = remember { mutableListOf<() -> Unit>() }
    fun enqueueRecordOp(op: () -> Unit) { if (loaded) op() else pendingOps.add(op) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val loadedRecords = store.allRecords(); val b = store.brandMap()
            withContext(Dispatchers.Main) {
                records.clear(); records.addAll(loadedRecords); brands = b
                loaded = true
                val ops = pendingOps.toList(); pendingOps.clear()
                ops.forEach { it() }
                records.sortByDescending { it.timestamp }
            }
        }
    }
    // 定位从进入 App 就开始（照片 GPS 不依赖水印位置开关），与 iOS 2.10.16 一致
    val locationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.any { it }) locationHelper.start()
    }
    // 安卓 8/9 保存照片到系统相册需要写存储权限，启动时一并申请
    val storagePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        // 延后 1 秒：先让相机首屏出来、相机权限先处理，定位不抢启动路径
        delay(1000)
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (granted) locationHelper.start()
        else locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        if (android.os.Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    fun addRecord(content: String, source: String, symbology: String, direction: String? = null): String {
        val r = ScanRecord(content = content, source = source, symbology = symbology, direction = direction)
        enqueueRecordOp { records.add(0, r) }
        dbOp { store.insert(r) }
        return r.id
    }
    fun removeRecord(id: String) {
        enqueueRecordOp { records.removeAll { it.id == id } }
        dbOp { store.delete(id) }
    }
    fun updateDirection(id: String, direction: String?) {
        enqueueRecordOp {
            val idx = records.indexOfFirst { it.id == id }
            if (idx >= 0) records[idx] = records[idx].copy(direction = direction)
        }
        dbOp { store.updateDirection(id, direction) }
    }

    // 系统返回键：子页面先回上一级，扫码页才退出 App
    BackHandler(enabled = screen != Screen.Scan) {
        screen = when (screen) {
            Screen.Data, Screen.LocationPicker -> { settingsTick++; Screen.Settings }
            else -> Screen.Scan
        }
    }

    when (screen) {
        Screen.Scan -> ScanScreen(
            records = records, settings = settings, locationHelper = locationHelper,
            settingsTick = settingsTick,
            onAddRecord = ::addRecord, onRemoveRecord = ::removeRecord, onUpdateDirection = ::updateDirection,
            onOpenToday = { screen = Screen.Today },
            onOpenSettings = { screen = Screen.Settings },
            onOpenHistory = { screen = Screen.History }
        )
        Screen.History -> HistoryScreen(records, brands,
            onBack = { screen = Screen.Scan },
            onDelete = ::removeRecord,
            onClearAll = {
                enqueueRecordOp { records.clear() }
                dbOp { store.deleteAll() }
            },
            onOpenData = { screen = Screen.Data })
        Screen.Today -> TodayScreen(records, brands, onBack = { screen = Screen.Scan }, onDelete = ::removeRecord)
        Screen.Settings -> SettingsScreen(settings, records.size,
            onBack = { settingsTick++; screen = Screen.Scan },
            onOpenHistory = { screen = Screen.History },
            onOpenData = { screen = Screen.Data },
            onOpenLocationPicker = { screen = Screen.LocationPicker },
            locationHelper = locationHelper)
        Screen.Data -> DataScreen(records, brands, store, settings,
            onBack = { screen = Screen.Settings },
            onBrandsChanged = { brands = it; dbOp { store.saveBrandMap(it) } },
            onImported = { imported, newBrands ->
                // 去重键含日期/时间（秒级）+内容+方向：不同日期扫的同车同方向是合法重复，不丢；
                // 同一条备份重复导入仍能去重。id 相同也视为同一条。
                var added = 0; var brandAdded = 0
                val toInsert = mutableListOf<ScanRecord>()
                enqueueRecordOp {
                    val seenIds = records.map { it.id }.toMutableSet()
                    val seen = records.map { it.content + "|" + (it.direction ?: "") + "|" + (it.timestamp / 1000) }.toMutableSet()
                    for (r in imported) {
                        val key = r.content + "|" + (r.direction ?: "") + "|" + (r.timestamp / 1000)
                        if (r.id !in seenIds && seen.add(key)) {
                            seenIds.add(r.id); records.add(r); toInsert.add(r); added++
                        }
                    }
                    records.sortByDescending { it.timestamp }
                    // 落库在排队操作内部提交：启动加载期导入也不会在 toInsert 填好前先跑
                    if (toInsert.isNotEmpty()) { val batch = toInsert.toList(); dbOp { store.insertAll(batch) } }
                }
                val mergedBrands = brands.toMutableMap()
                for ((k, v) in newBrands) if (k !in mergedBrands) { mergedBrands[k] = v; brandAdded++ }
                if (brandAdded > 0) { brands = mergedBrands; dbOp { store.saveBrandMap(mergedBrands) } }
                settingsTick++
                Triple(added, brandAdded, imported.size)
            })
        Screen.LocationPicker -> LocationPickerScreen(settings, locationHelper,
            onBack = { settingsTick++; screen = Screen.Settings })
    }
}

@Composable
fun ScanScreen(
    records: List<ScanRecord>, settings: Settings, locationHelper: LocationHelper, settingsTick: Int,
    onAddRecord: (String, String, String, String?) -> String,
    onRemoveRecord: (String) -> Unit,
    onUpdateDirection: (String, String?) -> Unit,
    onOpenToday: () -> Unit, onOpenSettings: () -> Unit, onOpenHistory: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val holder = remember { CameraHolder() }
    val tone = remember { try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60) } catch (e: Exception) { null } }
    DisposableEffect(Unit) { onDispose { try { tone?.release() } catch (e: Exception) { } } }
    var hasCameraPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCameraPermission = it }
    LaunchedEffect(Unit) { if (!hasCameraPermission) cameraPermission.launch(Manifest.permission.CAMERA) }

    var torchOn by remember { mutableStateOf(false) }
    var flashMode by remember(settingsTick) { mutableStateOf(settings.flashMode) }
    // 扫描后复制车架号快捷开关：与设置页同一状态，settingsTick 变化（从设置返回）时同步刷新
    var scanCopyOnly by remember(settingsTick) { mutableStateOf(settings.scanCopyOnly) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var manualFocus by remember { mutableStateOf(false) }
    var focusPosition by remember { mutableFloatStateOf(0.5f) }
    var scanningPaused by remember { mutableStateOf(false) }
    var successText by remember { mutableStateOf<String?>(null) }
    var scanFlash by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }

    // 待选方向状态
    var pendingRecordId by remember { mutableStateOf<String?>(null) }
    var pendingText by remember { mutableStateOf<String?>(null) }
    var showDirectionPicker by remember { mutableStateOf(false) }
    var pendingRawPhoto by remember { mutableStateOf<Bitmap?>(null) }
    var pendingPhoto by remember { mutableStateOf<Bitmap?>(null) }
    var captureForThumbOnly by remember { mutableStateOf(false) }
    var previewPhoto by remember { mutableStateOf<Bitmap?>(null) }
    var previewRawPhoto by remember { mutableStateOf<Bitmap?>(null) }
    var previewContent by remember { mutableStateOf<String?>(null) }
    var previewDirection by remember { mutableStateOf<String?>(null) }
    var isManualPhoto by remember { mutableStateOf(false) }
    var cameraReady by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var cameraRetry by remember { mutableIntStateOf(0) }
    var minZoomState by remember { mutableFloatStateOf(1f) }
    var maxZoomState by remember { mutableFloatStateOf(1f) }
    var lastConfirmedId by remember { mutableStateOf<String?>(null) }
    var lastConfirmedDirection by remember { mutableStateOf<String?>(null) }
    // 复制连扫去重：刚自动保存的车架号还留在框内时静默忽略，不刷屏提示/重复复制
    var lastCopySavedContent by remember { mutableStateOf<String?>(null) }
    var lastCopySavedAt by remember { mutableLongStateOf(0L) }
    var lastCopyDuplicateToastContent by remember { mutableStateOf<String?>(null) }
    var lastCopyDuplicateToastAt by remember { mutableLongStateOf(0L) }
    var showVinConfirm by remember { mutableStateOf<String?>(null) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }

    val todayCount = remember(records.map { it.id }) {
        val start = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        records.count { it.timestamp >= start }
    }

    fun watermarkLocation(): String? =
        settings.customLocationText.trim().ifEmpty { locationHelper.currentAddress ?: "" }.ifEmpty { null }

    fun showPreview(bitmap: Bitmap, raw: Bitmap?, content: String?, direction: String?, manual: Boolean) {
        previewPhoto = bitmap; previewRawPhoto = raw; previewContent = content
        previewDirection = direction; isManualPhoto = manual; scanningPaused = true
    }

    fun confirmDirection(direction: String?) {
        var duplicate = false
        val id = pendingRecordId
        if (id != null && direction != null) {
            val vin = pendingText?.let { Vin.vinInText(it) } ?: ""
            val dup = records.any { it.content == vin && it.direction == direction && it.id != id &&
                System.currentTimeMillis() - it.timestamp < 300_000 }
            if (dup) { onRemoveRecord(id); duplicate = true } else onUpdateDirection(id, direction)
        }
        if (duplicate) {
            pendingPhoto = null; pendingRawPhoto = null
            pendingText?.let { context.copyText(Vin.vinInText(it) ?: it) }
            context.toast("该车架号 5 分钟内已记过${direction ?: ""}，未重复添加（已复制到剪贴板）")
        }
        val content = pendingText
        if (!duplicate && id != null) { lastConfirmedId = id; lastConfirmedDirection = direction }
        showDirectionPicker = false; pendingRecordId = null; pendingText = null; captureForThumbOnly = false
        val raw = pendingRawPhoto; val photo = pendingPhoto
        pendingRawPhoto = null; pendingPhoto = null
        if (!duplicate) {
            if (raw != null && photo != null) {
                val redone = PhotoUtil.watermarked(raw, content, direction, settings, watermarkLocation())
                showPreview(redone, raw, content, direction, false)
            } else if (photo != null) {
                showPreview(photo, raw, content, direction, false)
            } else scanningPaused = false
        } else scanningPaused = false
    }

    fun cancelDirection() {
        pendingRecordId?.let { onRemoveRecord(it) }
        pendingRecordId = null; pendingText = null; pendingPhoto = null; pendingRawPhoto = null
        captureForThumbOnly = false
        showDirectionPicker = false; successText = null; scanningPaused = false
    }

    /**
     * 拍照。任何失败（相机未就绪/正在拍/报错/解码失败/处理异常/超时）都走 onFail，
     * 调用方据此清待确认状态或弹出方向选择，绝不把界面锁死在暂停状态。
     */
    fun capturePhoto(content: String?, manual: Boolean, recordId: String? = null,
                     onSettled: () -> Unit = {}, onFail: (String) -> Unit = {}) {
        val capture = holder.ensureImageCapture()
        if (capture == null) { onFail("相机没有启动"); onSettled(); return }
        if (capturing) { onFail("正在拍照，请稍候"); onSettled(); return }
        capturing = true
        var settled = false
        fun fail(reason: String) {
            if (settled) return; settled = true; capturing = false
            holder.releaseImageCapture(); onFail(reason); onSettled()
        }
        // 看门狗：15 秒没回调按失败处理，恢复界面
        scope.launch { delay(15_000); fail("拍照超时") }
        capture.flashMode = when (settings.flashMode) {
            "开" -> ImageCapture.FLASH_MODE_ON
            "关" -> ImageCapture.FLASH_MODE_OFF
            else -> ImageCapture.FLASH_MODE_AUTO
        }
        try {
            capture.takePicture(ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    scope.launch(Dispatchers.Default) {
                        val bitmap = try { imageProxyToBitmap(image) } catch (e: Exception) { null }
                        try { image.close() } catch (e: Exception) { }
                        if (bitmap == null) {
                            withContext(Dispatchers.Main) { fail("拍照失败，照片解码不出来") }
                            return@launch
                        }
                        val processed: Bitmap; val watermarked: Bitmap
                        try {
                            processed = PhotoUtil.process(bitmap, settings.photoQuality)
                            watermarked = PhotoUtil.watermarked(processed, content, null, settings, watermarkLocation())
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { fail("拍照失败，照片处理出错") }
                            return@launch
                        }
                        withContext(Dispatchers.Main) {
                            holder.releaseImageCapture()
                            if (settled) return@withContext
                            settled = true; capturing = false
                            when {
                                manual -> showPreview(watermarked, processed, content, null, true)
                                pendingRecordId != null && pendingRecordId == recordId -> {
                                    pendingPhoto = watermarked; pendingRawPhoto = processed
                                    if (!showDirectionPicker) showDirectionPicker = true
                                }
                                recordId != null && recordId == lastConfirmedId -> {
                                    // 方向已选完照片才到：带方向水印直接存相册，不弹预览打断下一扫
                                    val dir = lastConfirmedDirection
                                    val finalPhoto = PhotoUtil.watermarked(processed, content, dir, settings, watermarkLocation())
                                    savePreview(context, scope, finalPhoto, settings, locationHelper, content)
                                }
                                else -> { /* 已取消的记录的迟到照片，丢弃不复活 */ }
                            }
                            onSettled()
                        }
                    }
                }
                override fun onError(exception: ImageCaptureException) {
                    fail("拍照失败：${exception.message ?: "相机报错"}")
                }
            })
        } catch (e: Exception) {
            fail("拍照失败：${e.message ?: "相机报错"}")
        }
    }

    fun finishScan(result: String, symbology: String, source: String) {
        // 相册与相机并发防双单：已有待确认/预览时新结果不入账
        if (pendingRecordId != null || showDirectionPicker || previewPhoto != null) {
            context.toast("正在处理上一条，请先完成确认")
            return
        }
        context.vibrateSuccess()
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (e: Exception) { }
        if (source == "相机") { scanFlash = true; scope.launch { delay(700); scanFlash = false } }
        // 记录先以无方向形态入账（与方向框「跳过，不记录方向」同一形态）
        val recordId = onAddRecord(result, source, symbology, null)
        // 复制开关开：剪贴板只放车架号本身（条码带多余文本也只复制 VIN），记录自动保存不记方向，
        // 不弹方向选择/照片预览，短暂提示后解锁直接连扫下一辆。
        // 自动拍照开着时照片照常拍、水印后直接存相册（走 lastConfirmed 直存路径，方向为空）；
        // 拍照结束/失败即解锁，失败不回退到方向框。自动拍照关时不拍照。
        if (settings.scanCopyOnly) {
            val vin = Vin.vinInText(result) ?: result
            context.copyText(vin)
            context.toast("已复制车架号：$vin")
            successText = result
            scanningPaused = true
            lastCopySavedContent = result; lastCopySavedAt = System.currentTimeMillis()
            lastConfirmedId = recordId; lastConfirmedDirection = null
            if (source == "相机" && settings.autoSavePhoto) {
                capturePhoto(result, manual = false, recordId = recordId,
                    onSettled = { scanningPaused = false },
                    onFail = { reason -> context.toast("$reason，记录已保存、车架号已复制") })
                scope.launch { delay(1500); if (successText == result) successText = null }
            } else {
                scope.launch {
                    delay(1200)
                    if (successText == result) successText = null
                    scanningPaused = false
                }
            }
            return
        }
        context.copyText(result)
        successText = result
        if (source == "相册") {
            scope.launch { delay(1500); successText = null; scanningPaused = false }
            return
        }
        scanningPaused = true
        pendingRecordId = recordId; pendingText = result
        if (settings.autoSavePhoto) {
            captureForThumbOnly = false
            capturePhoto(result, manual = false, recordId = recordId) { reason ->
                // 自动拍照失败不锁死：记录已入账，弹出方向选择让用户继续或取消
                if (pendingRecordId == recordId && !showDirectionPicker) {
                    context.toast("$reason，已记录，可先选方向")
                    showDirectionPicker = true
                }
            }
        } else {
            captureForThumbOnly = true
            showDirectionPicker = true
            capturePhoto(result, manual = false, recordId = recordId) { reason ->
                if (pendingRecordId == recordId) context.toast("$reason（记录和方向选择不受影响）")
            }
        }
        scope.launch { delay(1500); successText = null }
    }

    var lastIncompleteToastAt by remember { mutableLongStateOf(0L) }
    fun handleScanResult(result: String, symbology: String, source: String = "相机") {
        if (pendingRecordId != null || showDirectionPicker || previewPhoto != null || capturing) {
            if (source == "相册") context.toast("正在处理上一条，请先完成确认")
            return
        }
        // 「仅 L 开头」模式：L 开头但校验位不对的车架号明确提示重扫，不入账
        if (!settings.recognizeAnyCode) {
            val vin = Vin.vinInText(result)
            if (vin == null || !vin.startsWith("L")) return
            if (!Vin.isValidLStartVin(vin)) {
                val now = System.currentTimeMillis()
                if (now - lastIncompleteToastAt > 3000) {
                    lastIncompleteToastAt = now
                    context.toast(Vin.incompleteReason(vin) ?: "车架号校验不正确，请重新扫描")
                }
                scanningPaused = false; return
            }
        }
        // 识别范围关闭（只认 L 开头车架号）时，记录提取出的 VIN 本身而不是整段条码文本
        val normalized = if (symbology.contains("车架号") || !settings.recognizeAnyCode)
            Vin.vinInText(result) ?: result
        else Vin.vinString(result) ?: result
        if (symbology.contains("车架号")) {
            Vin.incompleteReason(normalized)?.let {
                // 同一误读会连续两帧触发，提示节流 3 秒避免刷屏
                val now = System.currentTimeMillis()
                if (now - lastIncompleteToastAt > 3000) { lastIncompleteToastAt = now; context.toast(it) }
                scanningPaused = false; return
            }
        }
        // 重复扫去重沿用（5 秒内同一内容不重复入账），两种模式都不弹方向框；
        // 复制开关开时刚连扫保存的车架号还留在框内则静默忽略（已复制过），不刷屏提示。
        if (source == "相机" && records.any { it.content == normalized && System.currentTimeMillis() - it.timestamp < 5000 }) {
            if (settings.scanCopyOnly) {
                val now = System.currentTimeMillis()
                val silent = (normalized == lastCopySavedContent && now - lastCopySavedAt < 5000) ||
                    (normalized == lastCopyDuplicateToastContent && now - lastCopyDuplicateToastAt < 3000)
                if (silent) return
                lastCopyDuplicateToastContent = normalized; lastCopyDuplicateToastAt = now
            }
            context.copyText(if (settings.scanCopyOnly) Vin.vinInText(normalized) ?: normalized else normalized)
            context.toast("刚记录过，未重复添加（已复制到剪贴板）"); return
        }
        if (source == "相册" && records.any { it.content == normalized && System.currentTimeMillis() - it.timestamp < 300_000 }) {
            context.copyText(if (settings.scanCopyOnly) Vin.vinInText(normalized) ?: normalized else normalized)
            context.toast("该内容 5 分钟内已记过，未重复记录（已复制到剪贴板）"); return
        }
        finishScan(normalized, symbology, source)
    }

    // 相册识别
    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (pendingRecordId != null || showDirectionPicker || previewPhoto != null || capturing) {
            context.toast("正在处理上一条，请先完成确认"); return@rememberLauncherForActivityResult
        }
        scope.launch(Dispatchers.Default) {
            val bitmap = decodeSampled(context, uri, 1800)
            if (bitmap == null) { withContext(Dispatchers.Main) { context.toast("图片读取失败") }; return@launch }
            val scaled = scaleBitmap(bitmap, 1800)
            // 识别范围关时非 L 条码不算命中，继续走钢印 OCR，不被无关条码挡住
            recognizeInBitmap(scaled, acceptBarcode = { value ->
                settings.recognizeAnyCode ||
                    Vin.vinInText(value)?.let { Vin.isValidLStartVin(it) } == true
            }) { result, symbology ->
                scope.launch(Dispatchers.Main) {
                    if (result == null) context.toast("未识别到二维码 / 条形码 / 车架号")
                    else handleScanResult(result, symbology ?: "未知", "相册")
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)
        .onSizeChanged { holder.viewWidth = it.width; holder.viewHeight = it.height }) {
        if (hasCameraPermission) {
            key(cameraRetry) {
                CameraPreview(holder, settings, scanningPaused || previewPhoto != null || showDirectionPicker,
                    onBarcode = { value, format ->
                        if (!settings.recognizeAnyCode) {
                            val vin = Vin.vinInText(value)
                            if (vin == null || !vin.startsWith("L")) return@CameraPreview
                        }
                        handleScanResult(value, barcodeName(format))
                    },
                    onVinOcr = { vin ->
                        if (!settings.recognizeAnyCode && !vin.startsWith("L")) return@CameraPreview
                        handleScanResult(vin, "车架号·钢印OCR")
                    },
                    onZoomChanged = { zoom = it },
                    onZoomRangeChanged = { minZ, maxZ -> minZoomState = minZ; maxZoomState = maxZ },
                    onCameraState = { ready, error -> cameraReady = ready; cameraError = error })
            }
            // 相机绑定失败/长时间黑屏：明确提示 + 一键重试，不让用户对着黑屏猜
            LaunchedEffect(cameraRetry, hasCameraPermission) {
                if (!cameraReady) {
                    delay(4000)
                    if (!cameraReady && cameraError == null)
                        cameraError = "相机画面没有出来，可能是相机被占用或初始化失败"
                }
            }
            if (cameraError != null && !cameraReady) {
                Surface(shape = RoundedCornerShape(12.dp), color = Color.Black.copy(alpha = 0.75f),
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp)) {
                    Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(cameraError ?: "相机没有启动", color = Color.White)
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = {
                            cameraError = null; cameraReady = false; cameraRetry++
                        }) { Text("重试启动相机") }
                    }
                }
            }
            // 框外玻璃 + 取景框 + 扫描线
            ScanOverlay(settings.scanGlassTransparency, scanFlash, running = !scanningPaused && previewPhoto == null)
            // 点按对焦 + 双指变焦
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { offset ->
                    holder.tapFocus(offset.x, offset.y); focusPoint = offset
                    scope.launch { delay(800); focusPoint = null }
                }
            }.pointerInput(Unit) {
                detectTransformGestures { _, _, gestureZoom, _ ->
                    if (gestureZoom != 1f) {
                        zoom = (zoom * gestureZoom).coerceIn(holder.minZoom, holder.maxZoom)
                        holder.setZoom(zoom)
                    }
                }
            })
            focusPoint?.let { p ->
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(Color.Yellow, topLeft = Offset(p.x - 40, p.y - 40), size = Size(80f, 80f), style = Stroke(3f))
                }
            }
        } else {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("相机没有启动", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("请允许相机权限后重新初始化相机", color = Color.LightGray)
                Spacer(Modifier.height(16.dp))
                Button(onClick = { cameraPermission.launch(Manifest.permission.CAMERA) }) { Text("重新初始化相机") }
            }
        }

        // 顶部：今日已扫 / 闪光灯 / 设置
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.45f),
                modifier = Modifier.clickable { onOpenToday() }) {
                Text("今日已扫 $todayCount", color = Color.White, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
            Spacer(Modifier.weight(1f))
            // 快捷开关：扫描后复制车架号（与设置页同步）。开=绿底高亮，关=半透明黑底
            Surface(shape = RoundedCornerShape(50),
                color = if (scanCopyOnly) Color(0xFF1B5E20) else Color.Black.copy(alpha = 0.45f),
                modifier = Modifier.clickable {
                    scanCopyOnly = !scanCopyOnly
                    settings.scanCopyOnly = scanCopyOnly
                    context.toast(if (scanCopyOnly) "复制连扫：开（不选方向）" else "复制连扫：关")
                }) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.ContentCopy, "扫描后复制车架号",
                        tint = if (scanCopyOnly) Color(0xFFA5D6A7) else Color.White.copy(alpha = 0.7f),
                        modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("复制", color = if (scanCopyOnly) Color.White else Color.White.copy(alpha = 0.7f),
                        fontSize = 13.sp, fontWeight = if (scanCopyOnly) FontWeight.Bold else FontWeight.Normal)
                }
            }
            IconButton(onClick = {
                flashMode = when (flashMode) { "自动" -> "开"; "开" -> "关"; else -> "自动" }
                settings.flashMode = flashMode; context.toast("闪光灯：$flashMode")
            }) {
                Icon(when (flashMode) { "开" -> Icons.Filled.FlashOn; "关" -> Icons.Filled.FlashOff; else -> Icons.Filled.FlashAuto },
                    "闪光灯", tint = if (flashMode == "自动") Color.White else Color.Yellow)
            }
            IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, "设置", tint = Color.White) }
        }

        Column(Modifier.align(Alignment.TopCenter).padding(top = 110.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("将车架号放入框内", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text("支持二维码 / 条形码 / 钢印识别", color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp)
        }

        successText?.let {
            Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFF1B5E20),
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp)) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("已复制到剪贴板", color = Color(0xFFC8E6C9), fontSize = 13.sp)
                    Text(it, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        if (capturing) {
            Surface(shape = RoundedCornerShape(12.dp), color = Color.Black.copy(alpha = 0.6f),
                modifier = Modifier.align(Alignment.Center)) {
                Text("正在拍照...", color = Color.White, modifier = Modifier.padding(16.dp))
            }
        }

        // 底部控制
        Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (manualFocus) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 32.dp)) {
                    Text("近", color = Color.White)
                    Slider(value = focusPosition, onValueChange = {
                        focusPosition = it; holder.setManualFocus(true, it)
                    }, modifier = Modifier.weight(1f))
                    Text("远", color = Color.White)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = if (manualFocus) 0.6f else 0.3f),
                    modifier = Modifier.clickable {
                        manualFocus = !manualFocus
                        holder.setManualFocus(manualFocus, focusPosition)
                    }) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (manualFocus) Icons.Filled.TouchApp else Icons.Filled.CenterFocusStrong, null,
                            tint = if (manualFocus) Color.Yellow else Color.White, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(if (manualFocus) "手动" else "自动", color = if (manualFocus) Color.Yellow else Color.White,
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.3f)) {
                    Text(String.format(Locale.US, "%.1fx", zoom), color = Color.White,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
            // 焦段按钮（按设备最大变焦生成）
            val stops = listOf(0.5f, 1f, 2f, 5f).filter {
                when {
                    it == 0.5f -> minZoomState <= 0.55f // 设备没有超广角就不显示 0.5x
                    it == 1f -> true
                    else -> it <= maxZoomState + 0.01f
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (stop in stops) {
                    val active = kotlin.math.abs(zoom - stop) < 0.15f
                    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.35f),
                        modifier = Modifier.size(44.dp).clickable { zoom = stop; holder.setZoom(stop) }) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(if (stop == 0.5f) "0.5x" else "${stop.toInt()}x",
                                color = if (active) Color.Yellow else Color.White, fontSize = 13.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(36.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.4f),
                        modifier = Modifier.size(56.dp).clickable { galleryLauncher.launch("image/*") }) {
                        Box(contentAlignment = Alignment.Center) { Icon(Icons.Filled.PhotoLibrary, "相册", tint = Color.White) }
                    }
                    Text("相册", color = Color.White, fontSize = 12.sp)
                }
                Surface(shape = CircleShape, color = Color.White,
                    modifier = Modifier.size(72.dp).clickable {
                        if (pendingRecordId != null || showDirectionPicker || previewPhoto != null || capturing) {
                            context.toast("正在处理上一条，请先完成确认")
                        } else {
                            scanningPaused = true
                            capturePhoto(null, manual = true) { reason ->
                                context.toast(reason); scanningPaused = false
                            }
                        }
                    }) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.PhotoCamera, "拍照", tint = Color.Black, modifier = Modifier.size(32.dp))
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.4f),
                        modifier = Modifier.size(56.dp).clickable {
                            torchOn = !torchOn; holder.setTorch(torchOn)
                        }) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(if (torchOn) Icons.Filled.FlashlightOn else Icons.Filled.FlashlightOff, "手电筒",
                                tint = if (torchOn) Color.Yellow else Color.White)
                        }
                    }
                    Text("手电筒", color = Color.White, fontSize = 12.sp)
                }
            }
            TextButton(onClick = onOpenHistory) { Text("历史记录", color = Color.White.copy(alpha = 0.85f)) }
            // 诊断行：实际预览/分析分辨率、镜头、对焦状态，截图即可定位模糊原因
            Surface(shape = RoundedCornerShape(8.dp), color = Color.Black.copy(alpha = 0.45f)) {
                Text(holder.diag, color = Color.White.copy(alpha = 0.85f), fontSize = 10.sp,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
    }

    // 方向选择
    if (showDirectionPicker) {
        AlertDialog(onDismissRequest = { cancelDirection() },
            title = { Text("选择方向") },
            text = {
                Column {
                    pendingPhoto?.let {
                        Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().height(160.dp), contentScale = ContentScale.Crop)
                        Spacer(Modifier.height(8.dp))
                    }
                    Text(pendingText ?: "", fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(12.dp))
                    for (dir in DIRECTIONS) {
                        Button(onClick = { confirmDirection(dir) }, modifier = Modifier.fillMaxWidth()) { Text(dir) }
                        Spacer(Modifier.height(6.dp))
                    }
                    TextButton(onClick = { confirmDirection(null) }, modifier = Modifier.fillMaxWidth()) {
                        Text("跳过，不记录方向")
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { cancelDirection() }) { Text("取消") } })
    }

    // 照片预览
    previewPhoto?.let { photo ->
        AlertDialog(onDismissRequest = { previewPhoto = null; scanningPaused = false },
            title = { Text("照片预览") },
            text = {
                Column {
                    Image(photo.asImageBitmap(), null, Modifier.fillMaxWidth().height(380.dp), contentScale = ContentScale.Fit)
                    previewContent?.let { Text(it, modifier = Modifier.padding(top = 8.dp)) }
                }
            },
            confirmButton = {
                Button(onClick = {
                    // 手动拍照且开关开：先确认剪贴板车架号
                    if (isManualPhoto && settings.manualPhotoVIN) {
                        val clip = context.clipboardText()?.let { Vin.vinInText(it) }
                        if (clip != null && Vin.incompleteReason(clip) == null) {
                            showVinConfirm = clip; return@Button
                        }
                    }
                    savePreview(context, scope, photo, settings, locationHelper, previewContent)
                    previewPhoto = null; scanningPaused = false
                }) { Text("保存照片") }
            },
            dismissButton = {
                TextButton(onClick = { previewPhoto = null; scanningPaused = false }) { Text("重新扫描") }
            })
    }

    // 确认车架号（红色加粗，与 iOS 自定义卡一致）
    showVinConfirm?.let { vin ->
        AlertDialog(onDismissRequest = { showVinConfirm = null },
            title = { Text("确认车架号") },
            text = {
                Column {
                    Text("剪贴板里的车架号：")
                    Text(vin, color = Color.Red, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                    Text("确认后水印里加上这个车架号再保存。")
                }
            },
            confirmButton = {
                Button(onClick = {
                    showVinConfirm = null
                    val raw = previewRawPhoto
                    val finalPhoto = if (raw != null)
                        PhotoUtil.watermarked(raw, vin, previewDirection, settings, watermarkLocation())
                    else previewPhoto
                    if (finalPhoto != null) savePreview(context, scope, finalPhoto, settings, locationHelper, vin)
                    previewPhoto = null; scanningPaused = false
                }) { Text("确认添加") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showVinConfirm = null
                    previewPhoto?.let { savePreview(context, scope, it, settings, locationHelper, previewContent) }
                    previewPhoto = null; scanningPaused = false
                }) { Text("不添加") }
            })
    }
}

fun savePreview(context: Context, scope: kotlinx.coroutines.CoroutineScope, photo: Bitmap,
                settings: Settings, locationHelper: LocationHelper, content: String?) {
    scope.launch(Dispatchers.IO) {
        val diagnostic = "车架号识别 Android · ${photo.width}x${photo.height}" + (content?.let { " · $it" } ?: "")
        val result = PhotoUtil.saveToGallery(context, photo, settings.photoQuality, locationHelper.currentLocation, diagnostic)
        withContext(Dispatchers.Main) {
            context.toast(when (result) {
                1 -> "照片已保存到相册"
                2 -> "没有相册写权限，照片已存到应用目录 Pictures/车架号识别"
                else -> "照片保存失败"
            })
        }
    }
}

fun imageProxyToBitmap(image: ImageProxy): Bitmap? = try {
    val buffer = image.planes[0].buffer
    val bytes = ByteArray(buffer.remaining()); buffer.get(bytes)
    var bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    val rotation = image.imageInfo.rotationDegrees
    if (bitmap != null && rotation != 0) {
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
    bitmap
} catch (e: Exception) { null }

/**
 * YUV_420_888 帧转 Bitmap（仅条码未命中、需要 OCR 时才做）。
 * 必须按 rowStride/pixelStride 逐像素搬运：很多机型行尾有填充、UV 交织（pixelStride=2），
 * 直接拼 buffer 会让画面错位/花屏，钢印 OCR 在这些机型上永远认不出。
 */
fun yuvProxyToBitmap(image: ImageProxy): Bitmap? {
    // OCR 只需要亮度：直接用 Y 平面生成灰度图，跳过 NV21->JPEG90->解码，
    // 避免 JPEG 压缩糊掉钢印细笔画，也更快。仍严格按 rowStride/pixelStride 搬运防花屏。
    val width = image.width; val height = image.height
    val yPlane = image.planes[0]
    val yBuffer = yPlane.buffer.duplicate()
    val pixels = IntArray(width * height)
    val row = ByteArray(yPlane.rowStride)
    for (y in 0 until height) {
        yBuffer.position(y * yPlane.rowStride)
        yBuffer.get(row, 0, minOf(yPlane.rowStride, yBuffer.remaining()))
        val base = y * width
        if (yPlane.pixelStride == 1) {
            for (x in 0 until width) {
                val g = row[x].toInt() and 0xFF
                pixels[base + x] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
            }
        } else {
            for (x in 0 until width) {
                val g = row[x * yPlane.pixelStride].toInt() and 0xFF
                pixels[base + x] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
            }
        }
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}

fun scaleBitmap(bitmap: Bitmap, maxDimension: Int): Bitmap {
    val longest = max(bitmap.width, bitmap.height)
    if (longest <= maxDimension) return bitmap
    val scale = maxDimension.toFloat() / longest
    return Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
}

fun rotateBitmap(bitmap: Bitmap, degrees: Float): Bitmap {
    if (degrees == 0f) return bitmap
    val matrix = Matrix().apply { postRotate(degrees) }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

/** 相册图采样解码：先读尺寸再按倍率缩小，避免 12MP 原图整张进内存；并按 EXIF 方向摆正 */
fun decodeSampled(context: Context, uri: Uri, maxDimension: Int): Bitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDimension) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val decoded = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    if (decoded == null) null else {
        // 相册照片常带 EXIF 方向（竖拍照片像素是横的），不摆正条码/钢印方向全错
        val orientation = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                androidx.exifinterface.media.ExifInterface(input)
                    .getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                        androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL)
            } ?: androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) { androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL }
        val matrix = Matrix()
        when (orientation) {
            androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
        }
        if (matrix.isIdentity) decoded
        else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    }
} catch (e: Exception) { null }

/** 去色 + 拉对比：把钢印低对比笔画拉出来（与 iOS boosted 一致） */
fun boostedBitmap(src: Bitmap): Bitmap {
    val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(out)
    val paint = android.graphics.Paint().apply {
        colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply {
            setSaturation(0f)
            postConcat(android.graphics.ColorMatrix(floatArrayOf(
                2.1f, 0f, 0f, 0f, -140f,
                0f, 2.1f, 0f, 0f, -140f,
                0f, 0f, 2.1f, 0f, -140f,
                0f, 0f, 0f, 1f, 0f)))
        })
    }
    canvas.drawBitmap(src, 0f, 0f, paint)
    return out
}

/** 一段 ML Kit 文字里找 VIN：逐行、逐词、整段拼接都试（反光切段时拼接才找得到） */
fun bestVinInText(text: com.google.mlkit.vision.text.Text): Vin.Match? {
    var best: Vin.Match? = null
    fun consider(t: String) {
        Vin.bestMatch(t)?.let { if (best == null || it.score > best!!.score) best = it }
    }
    val joined = StringBuilder()
    for (block in text.textBlocks) for (line in block.lines) {
        consider(line.text); joined.append(line.text)
        for (element in line.elements) consider(element.text)
    }
    consider(joined.toString())
    consider(text.text)
    return best
}

/** 相册图识别：条码优先，其次 OCR 原图+增强图多方向（0/90/270/180）找 VIN */
fun recognizeInBitmap(bitmap: Bitmap, acceptBarcode: (String) -> Boolean = { true },
                      callback: (String?, String?) -> Unit) {
    MlKit.barcodeScanner.process(InputImage.fromBitmap(bitmap, 0))
        .addOnSuccessListener { barcodes ->
            val best = barcodes.filter { !it.rawValue.isNullOrEmpty() && acceptBarcode(it.rawValue!!) }
                .sortedWith(compareByDescending<Barcode> { isOneDimensional(it.format) }
                    .thenByDescending { (it.boundingBox?.width() ?: 0) * (it.boundingBox?.height() ?: 0) })
                .firstOrNull()
            if (best != null) { callback(best.rawValue, barcodeName(best.format)); return@addOnSuccessListener }
            ocrVinInBitmap(bitmap, callback)
        }
        .addOnFailureListener { ocrVinInBitmap(bitmap, callback) }
}

fun ocrVinInBitmap(bitmap: Bitmap, callback: (String?, String?) -> Unit) {
    val rotations = listOf(0f, 90f, 270f, 180f)
    val variants = listOf(bitmap, boostedBitmap(bitmap))
    var best: Vin.Match? = null
    // 原图四方向先跑；已拿到校验位正确的高分（≥16）就不再跑增强图
    fun next(variant: Int, index: Int) {
        if (variant >= variants.size) {
            val b = best
            if (b != null && b.score >= 10) callback(b.vin, "车架号·钢印OCR") else callback(null, null)
            return
        }
        if (index >= rotations.size) {
            if (best != null && best!!.score >= 16) next(variants.size, 0) else next(variant + 1, 0)
            return
        }
        val rotated = rotateBitmap(variants[variant], rotations[index])
        MlKit.textRecognizer.process(InputImage.fromBitmap(rotated, 0))
            .addOnSuccessListener { text ->
                bestVinInText(text)?.let { if (best == null || it.score > best!!.score) best = it }
                next(variant, index + 1)
            }
            .addOnFailureListener { next(variant, index + 1) }
    }
    next(0, 0)
}

@Composable
fun ScanOverlay(glassTransparency: Float, flash: Boolean, running: Boolean = true) {
    var scanY by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        var dir = 1f
        while (true) {
            scanY += dir * 0.012f
            if (scanY >= 1f) { scanY = 1f; dir = -1f }
            if (scanY <= 0f) { scanY = 0f; dir = 1f }
            delay(33)
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        val frameW = size.width * 0.86f
        val frameH = size.height * 0.34f
        val left = (size.width - frameW) / 2
        val top = size.height * 0.30f
        val alpha = (1f - glassTransparency).coerceIn(0f, 1f) * 0.55f
        val glass = Color.Black.copy(alpha = alpha)
        // 框外玻璃（四块）
        drawRect(glass, Offset(0f, 0f), Size(size.width, top))
        drawRect(glass, Offset(0f, top + frameH), Size(size.width, size.height - top - frameH))
        drawRect(glass, Offset(0f, top), Size(left, frameH))
        drawRect(glass, Offset(left + frameW, top), Size(size.width - left - frameW, frameH))
        // 取景框四角
        val cornerColor = if (flash) Color.Green else Color.White
        val len = 56f; val stroke = 7f
        val corners = listOf(
            Offset(left, top) to listOf(Offset(left + len, top), Offset(left, top + len)),
            Offset(left + frameW, top) to listOf(Offset(left + frameW - len, top), Offset(left + frameW, top + len)),
            Offset(left, top + frameH) to listOf(Offset(left + len, top + frameH), Offset(left, top + frameH - len)),
            Offset(left + frameW, top + frameH) to listOf(Offset(left + frameW - len, top + frameH), Offset(left + frameW, top + frameH - len))
        )
        for ((origin, ends) in corners) for (end in ends) drawLine(cornerColor, origin, end, stroke)
        // 扫描线
        val y = top + frameH * scanY
        drawLine(Color(0xFF69F0AE), Offset(left + 12, y), Offset(left + frameW - 12, y), 4f)
    }
}

@Composable
fun CameraPreview(holder: CameraHolder, settings: Settings, paused: Boolean,
                  onBarcode: (String, Int) -> Unit, onVinOcr: (String) -> Unit,
                  onZoomChanged: (Float) -> Unit,
                  onZoomRangeChanged: (Float, Float) -> Unit = { _, _ -> },
                  onCameraState: (Boolean, String?) -> Unit = { _, _ -> }) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val pausedState = rememberUpdatedState(paused)
    val barcodeCallback = rememberUpdatedState(onBarcode)
    val vinCallback = rememberUpdatedState(onVinOcr)
    val zoomChanged = rememberUpdatedState(onZoomChanged)
    val zoomRangeChanged = rememberUpdatedState(onZoomRangeChanged)
    val cameraState = rememberUpdatedState(onCameraState)
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    AndroidView(factory = { ctx ->
        val generation = ++holder.bindGeneration
        val previewView = PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
        }
        holder.previewView = previewView
        previewView.previewStreamState.observe(lifecycleOwner) { state ->
            if (generation == holder.bindGeneration &&
                state == PreviewView.StreamState.STREAMING) cameraState.value(true, null)
        }
        val providerFuture = ProcessCameraProvider.getInstance(ctx)
        providerFuture.addListener({
            // 绑定竞态防护：离开页面/重试后旧的异步回调不再绑定，避免黑屏或抢相机
            if (generation != holder.bindGeneration) return@addListener
            val provider = try { providerFuture.get() } catch (e: Exception) {
                cameraState.value(false, "相机启动失败：${e.message ?: "未知错误"}")
                return@addListener
            }
            // 1.3.2：诊断截图预览实际只有 1024x768。两个原因叠加：
            // ① 4:3 预览在竖长屏 FILL_CENTER 裁切后只剩约 461px 宽再拉满 1080 屏宽，放大 2.3 倍必糊；
            //    改 16:9（旋转后 9:16 接近屏比），1920x1080 裁切后约 864px、2560x1440 接近 1:1。
            // ② CameraX 默认 PREFER_CAPTURE_RATE 会压预览分辨率，且分析流占流组合带宽会连带降预览；
            //    设 PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE，绑定后若预览仍 <1920 宽，
            //    自动降分析流到 1280x720 重绑一次换预览清晰（见下方梯队）。
            fun resolutionSelector(w: Int, h: Int) =
                androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        androidx.camera.core.resolutionselector.AspectRatioStrategy
                            .RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setAllowedResolutionMode(
                        androidx.camera.core.resolutionselector.ResolutionSelector
                            .PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                    .setResolutionStrategy(
                        androidx.camera.core.resolutionselector.ResolutionStrategy(
                            android.util.Size(w, h),
                            androidx.camera.core.resolutionselector.ResolutionStrategy
                                .FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
            fun makePreview(w: Int, h: Int): Preview {
                val previewBuilder = Preview.Builder()
                    .setResolutionSelector(resolutionSelector(w, h))
                    .setTargetRotation(previewView.display?.rotation ?: 0)
                try {
                    // 会话级就定连续对焦，避免默认单次 AF 触发后锁死（已锁定 0.05m）
                    Camera2Interop.Extender(previewBuilder)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                } catch (e: Exception) { }
            // 读回实际 AF 状态/对焦距离进诊断行：糊是对焦问题还是分辨率问题，截图可判
            var lastAfUpdate = 0L
            try {
                Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(session: CameraCaptureSession,
                            request: CaptureRequest, result: TotalCaptureResult) {
                            val now = System.currentTimeMillis()
                            if (now - lastAfUpdate < 800) return
                            lastAfUpdate = now
                            val af = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                                CaptureResult.CONTROL_AF_STATE_INACTIVE -> "未启动"
                                CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "对焦中"
                                CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "已对焦"
                                CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "对不上焦"
                                CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "对焦中"
                                CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "已锁定"
                                CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "锁定失败"
                                else -> "?"
                            }
                            val diopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                            val dist = if (diopters > 0.05f)
                                String.format(Locale.US, " %.2fm", 1f / diopters) else ""
                            // 连续对焦下不应出现“已锁定”：出现说明 AF 被单次触发锁死
                            // （诊断截图 AF:已锁定 0.05m），非手动对焦时自动解锁恢复连续对焦
                            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                            if (!holder.manualFocusActive &&
                                (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                                 afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) &&
                                now - holder.lastAfUnlock > 2500) {
                                holder.lastAfUnlock = now
                                mainHandler.post { holder.applyContinuousAf() }
                            }
                            val text = af + dist
                            if (text != holder.afText) {
                                holder.afText = text
                                mainHandler.post { holder.refreshDiag() }
                            }
                        }
                    })
            } catch (e: Exception) { }
                return previewBuilder.build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }
            }
            fun makeAnalysis(w: Int, h: Int): ImageAnalysis =
                ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(resolutionSelector(w, h))
                    .setTargetRotation(previewView.display?.rotation ?: 0)
                    .build()
            var preview = makePreview(2560, 1440)
            var analysis = makeAnalysis(1920, 1080)
            holder.analysis = analysis; holder.previewUseCase = preview; holder.provider = provider
            var busy = false
            var lastRun = 0L
            var pendingVin: String? = null
            var pendingCount = 0
            var pendingSince = 0L
            val executor = Executors.newSingleThreadExecutor()
            holder.analyzerExecutor = executor
            val analyzer = object : ImageAnalysis.Analyzer {
                override fun analyze(proxy: ImageProxy) {
                val now = System.currentTimeMillis()
                if (pausedState.value) { pendingVin = null; pendingCount = 0; pendingSince = 0L; proxy.close(); return }
                if (busy || now - lastRun < 120) { proxy.close(); return }
                lastRun = now; busy = true
                val rotation = proxy.imageInfo.rotationDegrees
                val sizeText = "${proxy.width}x${proxy.height}"
                if (sizeText != holder.analysisSizeText) {
                    holder.analysisSizeText = sizeText
                    mainHandler.post { holder.refreshDiag() }
                }
                val mediaImage = proxy.image
                if (mediaImage == null) { busy = false; proxy.close(); return }
                // 条码直接吃相机帧（零拷贝），不再每帧整幅转 Bitmap
                val input = InputImage.fromMediaImage(mediaImage, rotation)
                // 取景框映射校准：预览是 FILL_CENTER 裁切显示，框在屏幕上的位置
                // （7%~93% 宽、30%~64% 高）要按裁切比例换算回分析帧坐标，不能直接套帧百分比
                val rotW = if (rotation == 90 || rotation == 270) proxy.height else proxy.width
                val rotH = if (rotation == 90 || rotation == 270) proxy.width else proxy.height
                val viewW = holder.viewWidth; val viewH = holder.viewHeight
                val frameRect: android.graphics.RectF = if (viewW > 0 && viewH > 0) {
                    val scale = maxOf(viewW.toFloat() / rotW, viewH.toFloat() / rotH)
                    val offsetX = (viewW - rotW * scale) / 2f
                    val offsetY = (viewH - rotH * scale) / 2f
                    android.graphics.RectF(
                        (viewW * 0.07f - offsetX) / scale,
                        (viewH * 0.30f - offsetY) / scale,
                        (viewW * 0.93f - offsetX) / scale,
                        (viewH * 0.64f - offsetY) / scale)
                } else android.graphics.RectF(rotW * 0.07f, rotH * 0.30f, rotW * 0.93f, rotH * 0.64f)
                fun inFrame(barcode: Barcode): Boolean {
                    val box = barcode.boundingBox ?: return true
                    val cx = box.exactCenterX(); val cy = box.exactCenterY()
                    // 框边缘放宽 15%：映射/裁切有偏差时中心刚出框的码不误杀
                    val mx = frameRect.width() * 0.15f; val my = frameRect.height() * 0.15f
                    if (cx in (frameRect.left - mx)..(frameRect.right + mx) &&
                        cy in (frameRect.top - my)..(frameRect.bottom + my)) return true
                    // 校验位正确的 L 车架号条码无论在画面哪里都接受，避免取景框过滤误杀
                    val vin = barcode.rawValue?.let { Vin.vinInText(it) }
                    return vin != null && Vin.isValidLStartVin(vin)
                }
                MlKit.barcodeScanner.process(input)
                    .addOnSuccessListener { barcodes ->
                        // 识别范围关（仅 L 车架号）时，非 L 条码不算命中，继续走钢印 OCR，不挡钢印
                        val best = barcodes.filter { barcode ->
                                val value = barcode.rawValue
                                !value.isNullOrEmpty() && inFrame(barcode) &&
                                    (settings.recognizeAnyCode ||
                                        Vin.vinInText(value)?.let { Vin.isValidLStartVin(it) } == true ||
                                        Vin.vinInText(value)?.startsWith("L") == true)
                            }
                            .sortedWith(compareByDescending<Barcode> { isOneDimensional(it.format) }
                                .thenByDescending { (it.boundingBox?.width() ?: 0) * (it.boundingBox?.height() ?: 0) })
                            .firstOrNull()
                        if (best != null) {
                            pendingVin = null; pendingCount = 0; pendingSince = 0L // 条码优先
                            busy = false; proxy.close()
                            mainHandler.post { barcodeCallback.value(best.rawValue!!, best.format) }
                        } else {
                            // 条码没认到才转 Bitmap 裁取景框跑 OCR（钢印通道）
                            val bitmap = try { yuvProxyToBitmap(proxy) } catch (e: Exception) { null }
                            proxy.close()
                            if (bitmap == null) { busy = false; return@addOnSuccessListener }
                            val rotated = rotateBitmap(bitmap, rotation.toFloat())
                            // 裁框四周留边：VIN 贴框边时不切掉首尾字符
                            val marginX = frameRect.width() * 0.04f
                            val marginY = frameRect.height() * 0.08f
                            val cropX = (frameRect.left - marginX).toInt().coerceIn(0, rotated.width - 1)
                            val cropY = (frameRect.top - marginY).toInt().coerceIn(0, rotated.height - 1)
                            val cropW = (frameRect.width() + marginX * 2).toInt().coerceIn(1, rotated.width - cropX)
                            val cropH = (frameRect.height() + marginY * 2).toInt().coerceIn(1, rotated.height - cropY)
                            val cropped = Bitmap.createBitmap(rotated, cropX, cropY, cropW, cropH)
                            // 放大到约 1600px 宽喂 OCR：ML Kit 对小字召回明显更好（上限 2.5 倍防糊/慢）
                            val frame = if (cropped.width < 1600) {
                                val scale = minOf(1600f / cropped.width, 2.5f)
                                Bitmap.createScaledBitmap(cropped,
                                    (cropped.width * scale).toInt(), (cropped.height * scale).toInt(), true)
                            } else cropped
                            var bestMatch: Vin.Match? = null
                            // 先原图横向、再增强图横向（钢印低对比靠它）；仍无候选才试竖向，
                            // 不再每帧无条件跑 3 个方向拖慢连扫、让两帧确认更难凑齐
                            val steps = mutableListOf<Pair<Bitmap, Float>>(frame to 0f)
                            var boosted: Bitmap? = null
                            fun next(i: Int) {
                                if (i >= steps.size) {
                                    busy = false
                                    val match = bestMatch
                                    mainHandler.post {
                                        // 只认校验位正确的候选；单帧无结果不清待确认，
                                        // 2.5 秒内再认到同一号即确认（防误读底线不变）
                                        if (match != null && Vin.isValidCheckDigit(match.vin)) {
                                            val t = System.currentTimeMillis()
                                            if (pendingVin == match.vin && t - pendingSince <= 2500) pendingCount++
                                            else { pendingVin = match.vin; pendingCount = 1; pendingSince = t }
                                            if (pendingCount >= 2) {
                                                pendingVin = null; pendingCount = 0; pendingSince = 0L
                                                vinCallback.value(match.vin)
                                            }
                                        } else if (System.currentTimeMillis() - pendingSince > 2500) {
                                            pendingVin = null; pendingCount = 0; pendingSince = 0L
                                        }
                                    }
                                    return
                                }
                                val (bmp, deg) = steps[i]
                                val img = InputImage.fromBitmap(rotateBitmap(bmp, deg), 0)
                                MlKit.textRecognizer.process(img)
                                    .addOnSuccessListener { text ->
                                        bestVinInText(text)?.let {
                                            if (bestMatch == null || it.score > bestMatch!!.score) bestMatch = it
                                        }
                                        when {
                                            bestMatch != null && bestMatch!!.score >= 16 -> next(steps.size)
                                            i == 0 -> {
                                                if (boosted == null) boosted = boostedBitmap(frame)
                                                steps.add(boosted!! to 0f); next(i + 1)
                                            }
                                            i == 1 && bestMatch == null -> {
                                                steps.add(frame to 90f); steps.add(frame to 270f); next(i + 1)
                                            }
                                            else -> next(i + 1)
                                        }
                                    }
                                    .addOnFailureListener { next(i + 1) }
                            }
                            next(0)
                        }
                    }
                    .addOnFailureListener { busy = false; proxy.close() }
                }
            }
            analysis.setAnalyzer(executor, analyzer)
            try {
                provider.unbindAll()
                // 选主摄：优先逻辑多摄（可切焦段、1x=主摄），其次大底+有连续 AF 的物理主摄。
                // 旧逻辑只看焦距，物理长焦（焦距 6-9mm）也会得高分被选中，长焦最近对焦距离大，
                // 近距离标签必糊；无 AF 的超广角/微距同理。现把逻辑多摄、连续 AF、
                // 可对焦（最小对焦距离>0）、传感器面积都计入评分。
                val selector = CameraSelector.Builder()
                    .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                    .addCameraFilter { infos ->
                        // 按等效焦距选主摄：物理焦距受传感器尺寸影响，3.3mm 在小底上
                        // 等效约 24mm 就是主摄、在大底上等效 16mm 才是超广角，不能只看物理值。
                        // 等效 = 物理焦距 × 43.27 / 传感器对角线。主摄等效 20-32mm 最优，
                        // 超广角 <16mm、长焦 >45mm 重扣；3.3mm 物理焦距本身也降权。
                        val lensDesc = mutableListOf<String>()
                        val scored = infos.map { info ->
                            var score = 0
                            try {
                                val ch = Camera2CameraInfo.from(info)
                                val caps = ch.getCameraCharacteristic(
                                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                                val logical = caps?.contains(CameraCharacteristics
                                    .REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
                                if (logical) score += 50
                                val focals = ch.getCameraCharacteristic(
                                    CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                                val f = focals?.minOrNull() ?: 0f
                                val sensor = ch.getCameraCharacteristic(
                                    CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                                val diagMm = if (sensor != null)
                                    kotlin.math.sqrt(sensor.width * sensor.width +
                                        sensor.height * sensor.height) else 0f
                                val equiv = if (f > 0f && diagMm > 0f) f * 43.27f / diagMm else 0f
                                score += when {
                                    equiv in 20f..32f -> 30
                                    equiv in 16f..20f -> 10
                                    equiv in 32f..45f -> -10
                                    equiv > 45f -> -40
                                    equiv > 0f -> -40
                                    f in 4.5f..8f -> 20
                                    f in 3.5f..4.5f -> 0
                                    f > 0f -> -30
                                    else -> 0
                                }
                                if (f in 0.1f..3.5f) score -= 15 // 3.3mm 这类短焦明确降权
                                val afModes = ch.getCameraCharacteristic(
                                    CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                                val hasAf = afModes?.contains(CaptureRequest
                                    .CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
                                if (hasAf) score += 15 else score -= 15
                                val minFocus = ch.getCameraCharacteristic(
                                    CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                                if (minFocus > 0f) {
                                    score += 10
                                    // 最近对焦超过 0.3m 的镜头近拍标签必糊（长焦常见）
                                    if (1f / minFocus > 0.3f) score -= 25
                                } else score -= 20 // 定焦镜头近摄必糊
                                if (sensor != null)
                                    score += minOf((sensor.width * sensor.height * 2).toInt(), 12)
                                lensDesc.add("[${ch.cameraId}:" +
                                    String.format(Locale.US, "%.1f", f) + "mm/eq" +
                                    String.format(Locale.US, "%.0f", equiv) +
                                    (if (logical) " 逻辑" else " 物理") +
                                    (if (hasAf) " AF" else " 无AF") + " 分$score]")
                            } catch (e: Exception) { }
                            info to score
                        }
                        holder.diagLenses = lensDesc.joinToString(" ")
                        val best = scored.maxByOrNull { it.second }
                        if (best != null && best.second > 0) listOf(best.first) else infos
                    }
                    .build()
                holder.selector = selector
                holder.lifecycleOwner = lifecycleOwner
                fun bindAttempt(pw: Int, ph: Int, aw: Int, ah: Int): Camera {
                    provider.unbindAll()
                    preview = makePreview(pw, ph)
                    analysis = makeAnalysis(aw, ah)
                    analysis.setAnalyzer(executor, analyzer)
                    holder.analysis = analysis; holder.previewUseCase = preview
                    val cam = provider.bindToLifecycle(lifecycleOwner, selector,
                        preview, analysis)
                    holder.camera = cam
                    return cam
                }
                var camera = bindAttempt(2560, 1440, 1920, 1080)
                // 预览被流组合降到 1920 宽以下：降分析流换预览，重绑一次
                val negotiatedW = try {
                    preview.resolutionInfo?.resolution?.width ?: 0
                } catch (e: Exception) { 0 }
                if (negotiatedW in 1 until 1920) {
                    try { camera = bindAttempt(1920, 1080, 1280, 720) }
                    catch (e: Exception) {
                        try { camera = bindAttempt(2560, 1440, 1920, 1080) }
                        catch (e2: Exception) { }
                    }
                }
                // 绑定后明确 1x + 连续对焦；不再做一次中心 AF/AE 测光——
                // 测光点落在玻璃反光/背景时会把焦点锁到远处，autoCancel 后也未必恢复，
                // 连续对焦自己找标签更稳。关视频防抖，避免防抖裁切放大画面。
                try {
                    val zs = camera.cameraInfo.zoomState.value
                    val oneX = if (zs != null) 1f.coerceIn(zs.minZoomRatio, zs.maxZoomRatio) else 1f
                    camera.cameraControl.setZoomRatio(oneX)
                    val opts = CaptureRequestOptions.Builder()
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                            CaptureRequest.CONTROL_AE_MODE_ON)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                        .build()
                    Camera2CameraControl.from(camera.cameraControl).captureRequestOptions = opts
                } catch (e: Exception) { }
                // 诊断行：实际协商的预览分辨率、镜头 id/焦距/逻辑多摄/变焦范围
                try {
                    val info2 = Camera2CameraInfo.from(camera.cameraInfo)
                    val focals = info2.getCameraCharacteristic(
                        CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val caps = info2.getCameraCharacteristic(
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    val logical = caps?.contains(CameraCharacteristics
                        .REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
                    val previewSize = try {
                        preview.resolutionInfo?.resolution?.let { "${it.width}x${it.height}" }
                    } catch (e: Exception) { null } ?: "?"
                    val zs2 = camera.cameraInfo.zoomState.value
                    val zoomText = if (zs2 != null) String.format(Locale.US,
                        "%.1f-%.1fx", zs2.minZoomRatio, zs2.maxZoomRatio) else "?"
                    holder.diagBase = "相机 id=${info2.cameraId} 焦距" +
                        (focals?.joinToString("/") { String.format(Locale.US, "%.1f", it) } ?: "?") +
                        "mm" + (if (logical) " 逻辑多摄" else " 物理镜头") +
                        " 预览$previewSize 变焦$zoomText"
                    holder.refreshDiag()
                } catch (e: Exception) { }
                val zoomState = camera.cameraInfo.zoomState.value
                if (zoomState != null) {
                    holder.minZoom = zoomState.minZoomRatio
                    holder.maxZoom = zoomState.maxZoomRatio
                    zoomRangeChanged.value(zoomState.minZoomRatio, zoomState.maxZoomRatio)
                }
                camera.cameraInfo.zoomState.observe(lifecycleOwner) { state ->
                    if (state != null) {
                        holder.minZoom = state.minZoomRatio; holder.maxZoom = state.maxZoomRatio
                        zoomRangeChanged.value(state.minZoomRatio, state.maxZoomRatio)
                        zoomChanged.value(state.zoomRatio)
                    }
                }
            } catch (e: Exception) {
                cameraState.value(false, "相机启动失败：${e.message ?: "绑定失败"}，点重试")
            }
        }, ContextCompat.getMainExecutor(ctx))
        previewView
    }, onRelease = {
        // 离开扫码页立即解绑相机并停分析线程，不在后台占相机耗电；代次+1 让在途回调失效
        holder.bindGeneration++
        try {
            holder.releaseImageCapture()
            holder.provider?.unbind(holder.previewUseCase, holder.analysis)
        } catch (e: Exception) { }
        holder.analyzerExecutor?.shutdown()
        holder.camera = null; holder.imageCapture = null; holder.previewView = null
    }, modifier = Modifier.fillMaxSize())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SimpleTopBar(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(title = { Text(title) },
        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") } },
        actions = actions)
}

@Composable
fun RecordRow(record: ScanRecord, brand: String?, onCopy: () -> Unit, onDelete: () -> Unit) {
    var showDelete by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clickable { onCopy() }) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(when (record.typeName) {
                "车架号" -> Icons.Filled.Pin; "条形码" -> Icons.Filled.QrCodeScanner; else -> Icons.Filled.QrCode
            }, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(record.content, fontWeight = FontWeight.SemiBold)
                Text(buildString {
                    append(record.formattedTime); append(" · "); append(record.typeName)
                    record.direction?.let { append(" · "); append(it) }
                    brand?.let { append(" · "); append(it) }
                    append(" · "); append(record.source)
                }, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onCopy) { Icon(Icons.Filled.ContentCopy, "复制") }
            IconButton(onClick = { showDelete = true }) { Icon(Icons.Filled.Delete, "删除") }
        }
    }
    if (showDelete) {
        AlertDialog(onDismissRequest = { showDelete = false }, title = { Text("删除记录") },
            text = { Text("确定删除这条记录吗？\n${record.content}") },
            confirmButton = { Button(onClick = { showDelete = false; onDelete() }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { showDelete = false }) { Text("取消") } })
    }
}

@Composable
fun HistoryScreen(records: List<ScanRecord>, brands: Map<String,String>, onBack: () -> Unit,
                  onDelete: (String) -> Unit, onClearAll: () -> Unit, onOpenData: () -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var showClear by remember { mutableStateOf(false) }
    val filtered = remember(query, records.map { it.id to it.direction }) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) records else records.filter {
            it.content.lowercase().contains(q) || it.symbology.lowercase().contains(q) ||
                it.typeName.contains(q) || it.formattedTime.contains(q) ||
                (it.direction?.contains(q) == true)
        }
    }
    Scaffold(topBar = {
        SimpleTopBar("历史记录", onBack) {
            IconButton(onClick = onOpenData) { Icon(Icons.Filled.IosShare, "数据整理与导出") }
            IconButton(onClick = { showClear = true }) { Icon(Icons.Filled.DeleteSweep, "清空所有记录") }
        }
    }) { padding ->
        Column(Modifier.padding(padding)) {
            OutlinedTextField(query, { query = it }, label = { Text("搜索内容 / 时间 / 方向") },
                leadingIcon = { Icon(Icons.Filled.Search, null) },
                modifier = Modifier.fillMaxWidth().padding(12.dp), singleLine = true)
            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(if (records.isEmpty()) "暂无扫描记录" else "没有找到匹配的记录",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn {
                    items(filtered, key = { it.id }) { record ->
                        RecordRow(record, BrandLookup.brandName(record.content, brands),
                            onCopy = { context.copyText(record.content); context.toast("已复制到剪贴板") },
                            onDelete = { onDelete(record.id) })
                    }
                }
            }
        }
    }
    if (showClear) {
        AlertDialog(onDismissRequest = { showClear = false }, title = { Text("清空所有记录") },
            text = { Text("此操作不可撤销，确定要清空所有扫描记录吗？") },
            confirmButton = { Button(onClick = { showClear = false; onClearAll() }) { Text("清空") } },
            dismissButton = { TextButton(onClick = { showClear = false }) { Text("取消") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TodayScreen(records: List<ScanRecord>, brands: Map<String,String>, onBack: () -> Unit, onDelete: (String) -> Unit) {
    val context = LocalContext.current
    val today = remember(records.map { it.id to it.direction }) {
        val start = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        records.filter { it.timestamp >= start }
    }
    fun brandOf(r: ScanRecord) = BrandLookup.brandName(r.content, brands) ?: "未归类"
    val brandCounts = remember(today, brands) {
        today.groupingBy { brandOf(it) }.eachCount().entries.sortedByDescending { it.value }
    }
    var selectedBrand by remember { mutableStateOf("全部") }
    LaunchedEffect(brandCounts) {
        if (selectedBrand != "全部" && brandCounts.none { it.key == selectedBrand }) selectedBrand = "全部"
    }
    val filtered = if (selectedBrand == "全部") today else today.filter { brandOf(it) == selectedBrand }
    val todayTitle = SimpleDateFormat("M月d日", Locale.CHINA).format(Date())
    Scaffold(topBar = { SimpleTopBar("今日已扫 · $todayTitle", onBack) }) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            item {
                Card(Modifier.fillMaxWidth().padding(12.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Row { Text("今日总计"); Spacer(Modifier.weight(1f))
                            Text("${filtered.size} 条", fontWeight = FontWeight.Bold) }
                        Spacer(Modifier.height(8.dp))
                        for (dir in DIRECTIONS) {
                            Row { Text(dir); Spacer(Modifier.weight(1f))
                                Text("${filtered.count { it.direction == dir }} 条") }
                        }
                        Row { Text("未选方向"); Spacer(Modifier.weight(1f))
                            Text("${filtered.count { it.direction == null }} 条") }
                    }
                }
                // 品牌筛选
                Row(Modifier.padding(horizontal = 12.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = selectedBrand == "全部", onClick = { selectedBrand = "全部" },
                        label = { Text("全部（${today.size} 条）") })
                }
                Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((brand, count) in brandCounts.take(4)) {
                        FilterChip(selected = selectedBrand == brand, onClick = { selectedBrand = brand },
                            label = { Text("$brand（$count 条）") })
                    }
                }
                if (brandCounts.size > 4) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((brand, count) in brandCounts.drop(4).take(4)) {
                            FilterChip(selected = selectedBrand == brand, onClick = { selectedBrand = brand },
                                label = { Text("$brand（$count 条）") })
                        }
                    }
                }
                if (filtered.isEmpty()) {
                    Text("该品牌今天还没有扫描记录", Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(filtered, key = { it.id }) { record ->
                RecordRow(record, BrandLookup.brandName(record.content, brands),
                    onCopy = { context.copyText(record.content); context.toast("已复制到剪贴板") },
                    onDelete = { onDelete(record.id) })
            }
        }
    }
}


/** 签名字体标识 -> Compose 预览字体（实际绘制按标识映射安卓字体族） */
fun signatureFontFamily(identifier: String): FontFamily =
    when (SignatureFonts.familyOf(identifier)) {
        "serif" -> FontFamily.Serif
        "cursive" -> FontFamily.Cursive
        "monospace" -> FontFamily.Monospace
        else -> FontFamily.SansSerif
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(settings: Settings, recordCount: Int, onBack: () -> Unit, onOpenHistory: () -> Unit,
                   onOpenData: () -> Unit, onOpenLocationPicker: () -> Unit, locationHelper: LocationHelper) {
    val context = LocalContext.current
    var tab by remember { mutableStateOf("扫码") }
    // 本地状态驱动界面、写穿到设置存储：不再整页 key 重建，拖滑杆不断、输入不丢
    var recognizeAny by remember { mutableStateOf(settings.recognizeAnyCode) }
    var copyOnly by remember { mutableStateOf(settings.scanCopyOnly) }
    var glassTransparency by remember { mutableFloatStateOf(settings.scanGlassTransparency) }
    var photoQuality by remember { mutableStateOf(settings.photoQuality) }
    var flashModeSetting by remember { mutableStateOf(settings.flashMode) }
    var autoSave by remember { mutableStateOf(settings.autoSavePhoto) }
    var manualVin by remember { mutableStateOf(settings.manualPhotoVIN) }
    var wmFontSize by remember { mutableStateOf(settings.watermarkFontSize) }
    var wmFontScale by remember { mutableFloatStateOf(settings.watermarkFontScale) }
    var wmColor by remember { mutableStateOf(settings.watermarkColor) }
    var wmCustomHex by remember { mutableStateOf(settings.watermarkCustomColorHex) }
    var showLocation by remember { mutableStateOf(settings.showLocationInWatermark) }
    var signatureTextState by remember { mutableStateOf(settings.signatureText) }
    var signatureFontState by remember { mutableStateOf(settings.signatureFont) }
    Scaffold(topBar = { SimpleTopBar("设置", onBack) }) { padding ->
        Column(Modifier.padding(padding)) {
            TabRow(selectedTabIndex = listOf("扫码","拍照","水印","数据","关于").indexOf(tab)) {
                for (t in listOf("扫码","拍照","水印","数据","关于")) {
                    Tab(selected = tab == t, onClick = { tab = t }, text = { Text(t) })
                }
            }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                when (tab) {
                        "扫码" -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("识别任何二维码 / 条形码", fontWeight = FontWeight.SemiBold)
                                    Text("关闭后只识别以 L 开头的 17 位车架号，其他码静默忽略，不弹结果、不自动拍照。",
                                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(recognizeAny, { recognizeAny = it; settings.recognizeAnyCode = it })
                            }
                            Spacer(Modifier.height(16.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("扫描后复制车架号", fontWeight = FontWeight.SemiBold)
                                    Text("开：识别成功复制车架号、自动保存记录（不记方向），不弹方向选择，直接连扫下一辆；自动拍照开着时照片直接存相册不弹预览",
                                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(copyOnly, { copyOnly = it; settings.scanCopyOnly = it })
                            }
                            Spacer(Modifier.height(20.dp))
                            Text("框外玻璃透明度  ${(glassTransparency * 100).toInt()}%", fontWeight = FontWeight.SemiBold)
                            Slider(glassTransparency, { glassTransparency = it; settings.scanGlassTransparency = it },
                                valueRange = 0f..1f, steps = 19)
                            Row { Text("浓（默认）", fontSize = 12.sp); Spacer(Modifier.weight(1f)); Text("完全透明", fontSize = 12.sp) }
                            Text("只影响取景框外那层玻璃的浓淡；取景框内始终清晰，识别范围不受影响。",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        "拍照" -> {
                            Text("照片清晰度", fontWeight = FontWeight.SemiBold)
                            for (q in listOf("低","中","高","最高")) {
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth().clickable { photoQuality = q; settings.photoQuality = q }) {
                                    RadioButton(photoQuality == q, { photoQuality = q; settings.photoQuality = q })
                                    Text("$q" + when (q) {
                                        "低" -> "（最长边1280像素）"; "中" -> "（最长边1920像素）"
                                        "高" -> "（最长边3000像素，开启锐化）"; else -> "（原始相机像素，封顶4032，开启锐化）"
                                    })
                                }
                            }
                            Text("照片清晰度越高，单张体积越大；清晰度不影响扫码速度。",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(16.dp))
                            Text("闪光灯", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (m in listOf("自动","开","关")) {
                                    FilterChip(selected = flashModeSetting == m,
                                        onClick = { flashModeSetting = m; settings.flashMode = m }, label = { Text(m) })
                                }
                            }
                            Text("拍照时的闪光灯模式；没有闪光灯的机型上不生效。",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(16.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("扫码后自动拍照预览", fontWeight = FontWeight.SemiBold)
                                    Text("开：扫到后拍照、选方向、预览保存；关：只选方向", fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(autoSave, { autoSave = it; settings.autoSavePhoto = it })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("拍照添加车架号", fontWeight = FontWeight.SemiBold)
                                    Text("从剪贴板取车架号，确认后加进水印", fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(manualVin, { manualVin = it; settings.manualPhotoVIN = it })
                            }
                        }
                        "水印" -> {
                            // 水印预览
                            Box(Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF37474F))) {
                                Surface(color = Color.Black.copy(alpha = 0.45f), shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.align(Alignment.BottomStart).padding(12.dp)) {
                                    Column(Modifier.padding(10.dp)) {
                                        val c = Color(PhotoUtil.watermarkColor(settings))
                                        val scale = wmFontScale
                                        val (timeSize, contentSize) = when (wmFontSize) {
                                            "小" -> 13f to 10f; "大" -> 20f to 16f; else -> 16f to 13f
                                        }
                                        Text("2026-11-22 10:30:00", color = c, fontSize = (timeSize * scale).sp, fontWeight = FontWeight.Bold)
                                        Text("LSJEM4095TK077874", color = c, fontSize = (contentSize * scale).sp)
                                    }
                                }
                                // 右下角：手机型号 + 签名文字，与照片实际排版一致
                                Surface(color = Color.Black.copy(alpha = 0.45f), shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)) {
                                    Column(Modifier.padding(10.dp), horizontalAlignment = Alignment.End) {
                                        val c = Color(PhotoUtil.watermarkColor(settings))
                                        val scale = wmFontScale
                                        val contentSize = when (wmFontSize) {
                                            "小" -> 10f; "大" -> 16f; else -> 13f
                                        }
                                        if (PhotoUtil.deviceModel.isNotEmpty())
                                            Text("型号：${PhotoUtil.deviceModel}", color = c,
                                                fontSize = (contentSize * scale).sp)
                                        if (signatureTextState.isNotBlank())
                                            Text(signatureTextState.trim(), color = c,
                                                fontSize = (contentSize * 1.6f * scale).sp,
                                                fontFamily = signatureFontFamily(signatureFontState))
                                    }
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                            Text("水印文字大小", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (s in listOf("小","中","大")) {
                                    FilterChip(selected = wmFontSize == s,
                                        onClick = { wmFontSize = s; settings.watermarkFontSize = s }, label = { Text(s) })
                                }
                            }
                            Text("字号倍率  ×${String.format(Locale.US, "%.2f", wmFontScale)}")
                            Slider(wmFontScale, { wmFontScale = it; settings.watermarkFontScale = it },
                                valueRange = 0.6f..2.0f, steps = 27)
                            Row { Text("更小", fontSize = 12.sp); Spacer(Modifier.weight(1f))
                                Text("默认 ×1.00", fontSize = 12.sp); Spacer(Modifier.weight(1f)); Text("更大", fontSize = 12.sp) }
                            TextButton(onClick = {
                                wmFontSize = "中"; wmFontScale = 1f
                                settings.watermarkFontSize = "中"; settings.watermarkFontScale = 1f
                            }) { Text("恢复默认（中号 · ×1.00）") }
                            Text("在所选档位基础上整体缩放，水印背景框会跟着文字一起放大或缩小。",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(16.dp))
                            Text("预设颜色", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (name in listOf("白色","黑色","黄色","红色","绿色")) {
                                    FilterChip(selected = wmColor == name && wmCustomHex == null,
                                        onClick = { wmColor = name; wmCustomHex = null; settings.watermarkColor = name; settings.watermarkCustomColorHex = null },
                                        label = { Text(name) })
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Text("自定义颜色（十六进制，如 E53935）", fontWeight = FontWeight.SemiBold)
                            var hexInput by remember { mutableStateOf(wmCustomHex ?: "") }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(hexInput, { hexInput = it.uppercase().filter { c -> c.isDigit() || c in 'A'..'F' }.take(6) },
                                    label = { Text("RRGGBB") }, modifier = Modifier.weight(1f), singleLine = true)
                                Spacer(Modifier.width(8.dp))
                                Button(onClick = {
                                    if (hexInput.length == 6) { wmCustomHex = hexInput; settings.watermarkCustomColorHex = hexInput; context.toast("水印颜色已更新") }
                                    else context.toast("请输入 6 位十六进制颜色")
                                }) { Text("应用") }
                            }
                            if (wmCustomHex != null) {
                                TextButton(onClick = { wmCustomHex = null; settings.watermarkCustomColorHex = null }) { Text("恢复为预设颜色") }
                            }
                            Text("选好任意颜色后水印立即生效；点按上方任一预设即可恢复。",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(16.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("水印显示位置", fontWeight = FontWeight.SemiBold)
                                    Text(settings.customLocationText.ifEmpty {
                                        locationHelper.currentAddress ?: "自动定位"
                                    }, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(showLocation, { showLocation = it; settings.showLocationInWatermark = it })
                            }
                            Button(onClick = onOpenLocationPicker, modifier = Modifier.fillMaxWidth()) { Text("选择位置") }
                            Text("水印在保存照片时绘制，不影响原始识别结果。",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(16.dp))
                            Text("签名", fontWeight = FontWeight.SemiBold)
                            var sigInput by remember { mutableStateOf(signatureTextState) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(sigInput, { sigInput = it.take(20) },
                                    label = { Text("签名文字（姓名）") },
                                    modifier = Modifier.weight(1f), singleLine = true)
                                Spacer(Modifier.width(8.dp))
                                Button(onClick = {
                                    signatureTextState = sigInput.trim(); settings.signatureText = sigInput.trim()
                                    context.toast(if (sigInput.isBlank()) "签名已关闭" else "签名已保存")
                                }) { Text("保存") }
                            }
                            if (signatureTextState.isNotBlank()) {
                                TextButton(onClick = {
                                    signatureTextState = ""; settings.signatureText = ""; sigInput = ""
                                    context.toast("签名已清除")
                                }) { Text("清除签名") }
                            }
                            Text("签名字体", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.horizontalScroll(rememberScrollState())) {
                                for (option in PhotoUtil.signatureFonts) {
                                    FilterChip(selected = signatureFontState == option.identifier,
                                        onClick = { signatureFontState = option.identifier; settings.signatureFont = option.identifier },
                                        label = { Text(option.displayName, fontFamily = signatureFontFamily(option.identifier)) })
                                }
                            }
                            if (signatureTextState.isNotBlank()) {
                                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black.copy(alpha = 0.45f)).padding(10.dp)) {
                                    Text(signatureTextState.trim(),
                                        color = Color(PhotoUtil.watermarkColor(settings)),
                                        fontSize = 26.sp,
                                        fontFamily = signatureFontFamily(signatureFontState),
                                        modifier = Modifier.align(Alignment.CenterEnd))
                                }
                                Spacer(Modifier.height(8.dp))
                            }
                            Text("签名文字和手机型号显示在照片右下角，颜色跟随水印文字颜色；签名留空则右下角只显示型号。中文签名在不同机型上字体差别可能不大，手写体/宋体在部分机型有效。签名随加密备份一起保存。",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        "数据" -> {
                            ListItem(headlineContent = { Text("历史记录") },
                                supportingContent = { Text("共 $recordCount 条") },
                                leadingContent = { Icon(Icons.Filled.History, null) },
                                modifier = Modifier.clickable { onOpenHistory() })
                            ListItem(headlineContent = { Text("数据整理与导出") },
                                supportingContent = { Text("按时间/方向筛选，导出 TXT / CSV / JSON，备份恢复") },
                                leadingContent = { Icon(Icons.Filled.IosShare, null) },
                                modifier = Modifier.clickable { onOpenData() })
                        }
                        "关于" -> {
                            Text("车架号识别", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                            Text("安卓版 1.3.2 正式版", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(16.dp))
                            Text("功能", fontWeight = FontWeight.SemiBold)
                            for (line in listOf(
                                "扫码识别：二维码、条形码、车架号钢印三通道识别",
                                "出入台账：入库、出库、移库、电检、维护方向管理",
                                "拍照水印：照片自动叠加时间、车架号、位置、手机型号与签名水印",
                                "历史记录：搜索、筛选，导出 TXT / CSV / JSON",
                                "备份恢复：加密备份文件，与 iOS 版互通",
                                "品牌前缀：按车架号前缀对照品牌"
                            )) Text("• $line", Modifier.padding(vertical = 2.dp))
                            Spacer(Modifier.height(16.dp))
                            Text("关于", fontWeight = FontWeight.SemiBold)
                            Text("本机型号：${PhotoUtil.deviceModel}")
                            Text("作者：史冬亮")
                            Text("邮箱：36882323@qq.com")
                        }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DataScreen(records: List<ScanRecord>, brands: Map<String,String>, store: RecordStore, settings: Settings,
               onBack: () -> Unit, onBrandsChanged: (Map<String,String>) -> Unit,
               onImported: (List<ScanRecord>, Map<String,String>) -> Triple<Int,Int,Int>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var range by remember { mutableStateOf("今天") }
    var directionFilter by remember { mutableStateOf("全部") }
    var format by remember { mutableStateOf("TXT（纯文本）") }
    var includeBrand by remember { mutableStateOf(true) }
    var includeDirection by remember { mutableStateOf(true) }
    var includeTime by remember { mutableStateOf(true) }
    var selectedDayText by remember { mutableStateOf(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())) }
    var newPrefix by remember { mutableStateOf("") }
    var newBrand by remember { mutableStateOf("") }
    var showSetPassword by remember { mutableStateOf(false) }
    var pendingImportData by remember { mutableStateOf<ByteArray?>(null) }
    var passwordInput by remember { mutableStateOf("") }
    var passwordConfirm by remember { mutableStateOf("") }
    var importPassword by remember { mutableStateOf("") }

    val exportRecords = remember(records.map { it.id to it.direction }, query, range, directionFilter, selectedDayText) {
        val now = Calendar.getInstance()
        val todayStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val (start, end) = when (range) {
            "今天" -> todayStart to Long.MAX_VALUE
            "近 7 天" -> (todayStart - 6L * 86400000) to Long.MAX_VALUE
            "近 30 天" -> (todayStart - 29L * 86400000) to Long.MAX_VALUE
            "指定某一天" -> {
                val parsed = try { SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(selectedDayText)?.time } catch (e: Exception) { null }
                if (parsed == null) 0L to Long.MAX_VALUE else parsed to (parsed + 86400000)
            }
            else -> 0L to Long.MAX_VALUE
        }
        records.filter { r ->
            r.timestamp in start until end &&
            (directionFilter == "全部" || r.direction == directionFilter.removePrefix("仅")) &&
            (query.isBlank() || r.content.contains(query, ignoreCase = true))
        }
    }

    fun exportRow(r: ScanRecord): List<String> {
        val row = mutableListOf(r.content)
        if (includeBrand) row.add(BrandLookup.brandName(r.content, brands) ?: "")
        if (includeDirection) row.add(r.direction ?: "")
        if (includeTime) row.add(r.formattedTime)
        return row
    }
    fun headers(): List<String> {
        val h = mutableListOf("车架号")
        if (includeBrand) h.add("品牌")
        if (includeDirection) h.add("方向")
        if (includeTime) h.add("扫描时间")
        return h
    }
    fun exportText(): String = when {
        format.startsWith("CSV") -> {
            fun esc(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
            (listOf(headers().joinToString(",") { esc(it) }) +
                exportRecords.map { exportRow(it).joinToString(",") { f -> esc(f) } }).joinToString("\n")
        }
        format.startsWith("JSON") -> {
            val arr = org.json.JSONArray()
            for (r in exportRecords) {
                val o = org.json.JSONObject(); val row = exportRow(r); val h = headers()
                for (i in h.indices) o.put(h[i], row[i])
                arr.put(o)
            }
            arr.toString(2)
        }
        else -> exportRecords.joinToString("\n") { exportRow(it).joinToString("  ") }
    }
    fun shareFile(fileName: String, bytes: ByteArray, mime: String) {
        try {
            val dir = File(context.cacheDir, "shared").apply { mkdirs() }
            val file = File(dir, fileName); file.writeBytes(bytes)
            val uri = FileProvider.getUriForFile(context, "com.shidongliang.qrscanner.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime; putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "导出"))
        } catch (e: Exception) { context.toast("导出失败：${e.message}") }
    }
    fun doExportBackup() {
        val password = BackupPasswordStore.load(context)
        if (password == null) { showSetPassword = true; return }
        scope.launch(Dispatchers.IO) {
            val json = BackupJson.make(records.toList(), brands, settings.exportForBackup())
            val encrypted = BackupCrypto.encrypt(json, password)
            withContext(Dispatchers.Main) {
                if (encrypted == null) context.toast("备份加密失败")
                else {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                    shareFile("QRScanner-备份-$stamp.qrbackup", encrypted, "application/octet-stream")
                }
            }
        }
    }
    fun importJson(data: ByteArray, passwordNote: String = "") {
        val snapshot = BackupJson.parse(data)
        if (snapshot == null) { context.toast("备份文件无法识别"); return }
        val settingsApplied = if (snapshot.settings.isNotEmpty())
            settings.applyFromBackup(snapshot.settings) else 0
        val (added, brandAdded, total) = onImported(snapshot.records, snapshot.brands)
        context.toast("导入完成：新增 $added 条（共 $total 条），品牌补 $brandAdded 个" +
            (if (settingsApplied > 0) "，设置已恢复" else "") + passwordNote)
    }
    fun handleImportBytes(data: ByteArray) {
        if (BackupCrypto.isEncrypted(data)) {
            val saved = BackupPasswordStore.load(context)
            if (saved != null) {
                scope.launch(Dispatchers.IO) {
                    val json = BackupCrypto.decrypt(data, saved)
                    withContext(Dispatchers.Main) {
                        if (json == null) { pendingImportData = data; context.toast("本机密码打不开，请输入备份密码") }
                        else importJson(json)
                    }
                }
            } else pendingImportData = data
        } else importJson(data)
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val data = try { context.contentResolver.openInputStream(uri)?.readBytes() } catch (e: Exception) { null }
            withContext(Dispatchers.Main) {
                if (data == null) context.toast("文件读取失败") else handleImportBytes(data)
            }
        }
    }

    Scaffold(topBar = { SimpleTopBar("数据整理与导出", onBack) }) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text("搜索", fontWeight = FontWeight.SemiBold)
            OutlinedTextField(query, { query = it }, label = { Text("按车架号搜索") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Spacer(Modifier.height(16.dp))
            Text("时间范围", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (r in listOf("今天","近 7 天","近 30 天","全部")) {
                    FilterChip(selected = range == r, onClick = { range = r }, label = { Text(r) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(selected = range == "指定某一天", onClick = { range = "指定某一天" },
                    label = { Text("指定某一天") })
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(selectedDayText, { selectedDayText = it }, label = { Text("yyyy-MM-dd") },
                    modifier = Modifier.weight(1f), singleLine = true)
            }
            Spacer(Modifier.height(16.dp))
            Text("入库 / 出库 / 移库 / 电检 / 维护", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (d in listOf("全部","仅入库","仅出库","仅移库")) {
                    FilterChip(selected = directionFilter == d, onClick = { directionFilter = d }, label = { Text(d) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (d in listOf("仅电检","仅维护")) {
                    FilterChip(selected = directionFilter == d, onClick = { directionFilter = d }, label = { Text(d) })
                }
            }
            Text("入库、出库、移库、电检、维护分开记录，可分别导出，也可以一次导出全部。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Text("品牌前缀（可手动添加）", fontWeight = FontWeight.SemiBold)
            Text("填车架号前 3~5 位 + 品牌名（长前缀优先匹配）。手动添加的优先于内置表。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            for ((prefix, name) in brands.entries.sortedBy { it.key }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("$prefix  $name", Modifier.weight(1f))
                    IconButton(onClick = { onBrandsChanged(brands - prefix) }) { Icon(Icons.Filled.Delete, "删除") }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(newPrefix, { newPrefix = it.uppercase().filter { c -> c.isLetterOrDigit() }.take(5) },
                    label = { Text("前缀") }, modifier = Modifier.weight(1f), singleLine = true)
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(newBrand, { newBrand = it }, label = { Text("品牌名") },
                    modifier = Modifier.weight(1f), singleLine = true)
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    if (newPrefix.length in 3..5 && newBrand.isNotBlank()) {
                        onBrandsChanged(brands + (newPrefix to newBrand.trim()))
                        newPrefix = ""; newBrand = ""
                    } else context.toast("前缀填 3~5 位，品牌名不能为空")
                }) { Text("添加") }
            }
            Spacer(Modifier.height(16.dp))
            Text("导出内容项目", fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("品牌", Modifier.weight(1f)); Switch(includeBrand, { includeBrand = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("入库/出库/移库/电检/维护", Modifier.weight(1f)); Switch(includeDirection, { includeDirection = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("扫描时间", Modifier.weight(1f)); Switch(includeTime, { includeTime = it })
            }
            Text("扫码内容始终导出，上面勾选的是附加项目。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Text("文件格式", fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (f in listOf("TXT（纯文本）","CSV（Excel 可打开）","JSON（结构化）")) {
                    FilterChip(selected = format == f, onClick = { format = f }, label = { Text(f) })
                }
            }
            Spacer(Modifier.height(16.dp))
            Text("数据概览", fontWeight = FontWeight.SemiBold)
            Row { Text("可导出"); Spacer(Modifier.weight(1f)); Text("${exportRecords.size} 条") }
            for (dir in DIRECTIONS) {
                Row { Text(dir); Spacer(Modifier.weight(1f))
                    Text("${exportRecords.count { it.direction == dir }} 条") }
            }
            val brandCounts = exportRecords.mapNotNull { BrandLookup.brandName(it.content, brands) }
                .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
            for ((brand, count) in brandCounts) {
                Row { Text(brand); Spacer(Modifier.weight(1f)); Text("$count 条") }
            }
            Spacer(Modifier.height(16.dp))
            Text("内容预览", fontWeight = FontWeight.SemiBold)
            Text("预览只显示开头部分，复制时是完整数据。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Card(Modifier.fillMaxWidth()) {
                Text(if (exportRecords.isEmpty()) "当前筛选条件下暂无可导出的记录"
                    else exportText().lines().take(20).joinToString("\n"),
                    Modifier.padding(12.dp), fontSize = 12.sp)
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    context.copyText(exportText()); context.toast("已复制 ${exportRecords.size} 条记录到剪贴板")
                }, modifier = Modifier.weight(1f)) { Text("复制到剪贴板") }
                Button(onClick = {
                    val ext = when { format.startsWith("CSV") -> "csv"; format.startsWith("JSON") -> "json"; else -> "txt" }
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                    shareFile("车架号导出-$stamp.$ext", exportText().toByteArray(Charsets.UTF_8), "text/plain")
                }, modifier = Modifier.weight(1f)) { Text("导出文件") }
            }
            Spacer(Modifier.height(24.dp))
            Text("备份文件", fontWeight = FontWeight.SemiBold)
            Text("备份文件已加密，没有密码打不开，与 iOS 版 .qrbackup 互通。换机 / 重装后用「导入备份文件」恢复，第一次导入要输入备份密码。旧的明文 JSON 备份照常能导入。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { doExportBackup() }, modifier = Modifier.weight(1f)) { Text("导出备份文件") }
                Button(onClick = { importLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("导入备份文件") }
            }
            TextButton(onClick = { showSetPassword = true }) { Text("设置 / 修改备份密码") }
        }
    }

    if (showSetPassword) {
        AlertDialog(onDismissRequest = { showSetPassword = false }, title = { Text("备份密码") },
            text = {
                Column {
                    Text("备份文件将用这个密码加密，没有密码打不开。请记好密码，忘了就恢复不了。")
                    OutlinedTextField(passwordInput, { passwordInput = it }, label = { Text("密码") },
                        visualTransformation = PasswordVisualTransformation(), singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(passwordConfirm, { passwordConfirm = it }, label = { Text("再输入一次") },
                        visualTransformation = PasswordVisualTransformation(), singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(onClick = {
                    when {
                        passwordInput.isEmpty() -> context.toast("密码不能为空")
                        passwordInput != passwordConfirm -> context.toast("两次输入的密码不一致")
                        else -> {
                            if (BackupPasswordStore.save(context, passwordInput)) {
                                showSetPassword = false; passwordInput = ""; passwordConfirm = ""
                                context.toast("备份密码已保存")
                            } else context.toast("密码保存失败")
                        }
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showSetPassword = false }) { Text("取消") } })
    }

    pendingImportData?.let { data ->
        AlertDialog(onDismissRequest = { pendingImportData = null }, title = { Text("输入备份密码") },
            text = {
                Column {
                    Text("这个备份文件已加密，请输入导出时设置的备份密码。")
                    OutlinedTextField(importPassword, { importPassword = it }, label = { Text("密码") },
                        visualTransformation = PasswordVisualTransformation(), singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(onClick = {
                    scope.launch(Dispatchers.IO) {
                        val json = BackupCrypto.decrypt(data, importPassword)
                        withContext(Dispatchers.Main) {
                            if (json == null) context.toast("密码不正确")
                            else {
                                val localPassword = BackupPasswordStore.load(context)
                                val note = when {
                                    localPassword == null -> {
                                        BackupPasswordStore.save(context, importPassword)
                                        "，备份密码已保存到本机"
                                    }
                                    localPassword != importPassword ->
                                        "，本机备份密码保持不变（导出仍用本机密码）"
                                    else -> ""
                                }
                                pendingImportData = null; importPassword = ""
                                importJson(json, note)
                            }
                        }
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { pendingImportData = null }) { Text("取消") } })
    }
}

@Composable
fun LocationPickerScreen(settings: Settings, locationHelper: LocationHelper, onBack: () -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<Triple<String,String,Double>>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var showFavoritesOnly by remember { mutableStateOf(false) }
    var manualText by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { locationHelper.onUpdate = { tick++ }; locationHelper.start() }
    DisposableEffect(Unit) { onDispose { locationHelper.onUpdate = null } }

    fun placeId(name: String, line: String) = "$name|$line"
    Scaffold(topBar = { SimpleTopBar("选择地点", onBack) }) { padding ->
        Column(Modifier.padding(padding).padding(16.dp)) {
            key(tick) {
                Text("当前定位区域", fontWeight = FontWeight.SemiBold)
                Text(locationHelper.currentArea ?: locationHelper.currentAddress ?: "定位中…")
                locationHelper.accuracy?.let { Text("精度 ±${it.toInt()} 米", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (settings.customLocationText.isNotEmpty()) {
                    Text("已锁定：${settings.customLocationText}", color = MaterialTheme.colorScheme.primary)
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(query, { query = it }, label = { Text("搜索地点") },
                    modifier = Modifier.weight(1f), singleLine = true)
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    if (query.isBlank()) return@Button
                    searching = true
                    locationHelper.searchPlaces(query) { found ->
                        searching = false; results = found
                        if (found.isEmpty()) context.toast("没有搜到这个地点")
                    }
                }) { Text("搜索") }
            }
            if (searching) { Spacer(Modifier.height(8.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) }
            Spacer(Modifier.height(12.dp))
            val favorites = settings.favoritePlaces
            val display = if (showFavoritesOnly)
                favorites.map { val p = it.split("|", limit = 2); Triple(p[0], p.getOrElse(1) { "" }, 0.0) }
            else results
            LazyColumn(Modifier.weight(1f)) {
                if (display.isEmpty()) {
                    item {
                        Text(if (showFavoritesOnly) "暂无常去地点，点地点旁的星标收藏"
                            else "搜索附近地点，或在下方手动输入地点名",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                items(display) { (name, line, dist) ->
                    val id = placeId(name, line)
                    val isFav = favorites.contains(id)
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable {
                            settings.customLocationText = name; tick++; context.toast("水印位置已设为：$name")
                        }.padding(vertical = 8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(name, fontWeight = FontWeight.SemiBold)
                            if (line.isNotEmpty()) Text(line, fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (dist > 0) Text(if (dist < 1000) "${dist.toInt()} 米" else String.format(Locale.US, "%.1f 公里", dist / 1000),
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = {
                            settings.favoritePlaces = if (isFav) favorites - id else listOf(id) + favorites
                            tick++
                        }) {
                            Icon(if (isFav) Icons.Filled.Star else Icons.Filled.StarBorder, "常去地点",
                                tint = if (isFav) Color(0xFFFFC107) else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = {
                            settings.customLocationText = name; tick++; context.toast("水印位置已设为：$name")
                        }) { Text("使用") }
                    }
                    HorizontalDivider()
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(manualText, { manualText = it }, label = { Text("手动输入地点名") },
                    modifier = Modifier.weight(1f), singleLine = true)
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    if (manualText.isNotBlank()) {
                        settings.customLocationText = manualText.trim(); tick++
                        context.toast("水印位置已设为：${manualText.trim()}")
                    }
                }) { Text("使用") }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val locked = settings.customLocationText.isNotEmpty()
                Button(onClick = {
                    if (locked) { settings.customLocationText = ""; context.toast("已解除锁定，使用自动定位") }
                    else locationHelper.currentAddress?.let {
                        settings.customLocationText = it; context.toast("已锁定当前位置")
                    } ?: context.toast("还没定位到地址")
                    tick++
                }, modifier = Modifier.weight(1f)) {
                    Icon(if (locked) Icons.Filled.Lock else Icons.Filled.LockOpen, null)
                    Spacer(Modifier.width(4.dp)); Text(if (locked) "已锁定" else "锁定")
                }
                Button(onClick = { locationHelper.refresh(); context.toast("正在重新定位…") },
                    modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.Refresh, null); Spacer(Modifier.width(4.dp)); Text("刷新")
                }
                Button(onClick = { showFavoritesOnly = !showFavoritesOnly }, modifier = Modifier.weight(1f)) {
                    Icon(if (showFavoritesOnly) Icons.Filled.Star else Icons.Filled.StarBorder, null)
                    Spacer(Modifier.width(4.dp)); Text("常去地点")
                }
            }
        }
    }
}
