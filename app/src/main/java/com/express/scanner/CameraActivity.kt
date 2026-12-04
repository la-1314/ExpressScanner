package com.express.scanner

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Size
import android.view.MotionEvent
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.express.scanner.databinding.ActivityCameraBinding
import com.express.scanner.model.Waybill
import com.express.scanner.util.WaybillStore
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 摄像头实时扫描 + 画面标注。
 *
 * 持续识别画面中所有条形码，命中待找运单的条码在画面中实时高亮（绿色框 + 运单号气泡）。
 * 找到的运单自动标记为「已扫描」，回到主界面可看到进度。
 *
 * 识别画质档位：摄像头停留时间长时可用高档位（分析慢但帧更清晰）。
 * 关键约束：每帧分析完成后必须 close(ImageProxy)，否则 CameraX 不再送新帧。
 */
class CameraActivity : AppCompatActivity() {

    /** 识别画质档位：分辨率越高小条码越易识别，但每帧分析更慢（丢帧更多） */
    private data class ResolutionLevel(val label: String, val width: Int, val height: Int)

    private val resolutionLevels = listOf(
        ResolutionLevel("720P", 1280, 720),
        ResolutionLevel("1080P", 1920, 1080),
        ResolutionLevel("4K", 3840, 2160)
    )

    private lateinit var binding: ActivityCameraBinding
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private var imageAnalysis: ImageAnalysis? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    /** 当前画质档位索引（SharedPreferences 持久化，默认 1080P） */
    private var levelIndex = 1

    /**
     * 帧间追踪的条码。
     * 手持移动时 ML Kit 会间歇性漏检，若每帧直接清空高亮框就会闪烁；
     * 这里让条目在未检测到后仍保持一小段时间，并对框位置做平滑，避免跳动。
     */
    private class Tracked(val rawValue: String) {
        var box: RectF = RectF()
        var waybill: Waybill? = null
        var lastSeen: Long = 0L
    }

    private val tracked = LinkedHashMap<String, Tracked>()
    /** 未检测到时仍保持高亮的时长（毫秒） */
    private val holdMs = 450L
    /** 框位置平滑系数（0~1，越小越平滑、越滞后） */
    private val smoothAlpha = 0.5f
    /** 是否已提示过实际分析分辨率（每次切换档位后重置） */
    private var reportedAnalysisSize = false

    // 全格式识别：覆盖快递面单所有码制（CODE_128 / PDF417 / QR / EAN_13 / UPC_A / ITF 等）
    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS)
            .build()
    )

    /** 形似运单号的条码：2~4 字母 + 8~15 数字，或纯数字 10~15 位 */
    private val waybillShape = Regex("^[A-Z]{2,4}\\d{8,15}$|^\\d{10,15}$")

    /** 已触发过震动的运单号，避免同一运单反复震动 */
    private val vibrated = mutableSetOf<String>()
    /** 闪光灯开关状态 */
    private var torchOn = false
    private var lastToast: String? = null
    private var lastUnmatchedToastAt = 0L
    private var startedAt = 0L
    private var lastSeenAnyBarcode = 0L
    private var warnedNoBarcode = false

    @Volatile
    private var destroyed = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, R.string.permission_camera_denied, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnFlash.setOnClickListener { toggleTorch() }
        binding.btnResolution.setOnClickListener { cycleResolutionLevel() }

        // 恢复上次选择的画质档位
        levelIndex = getSharedPreferences("camera_settings", MODE_PRIVATE)
            .getInt("analysis_resolution_index", 1)
            .coerceIn(0, resolutionLevels.size - 1)
        binding.btnResolution.text = resolutionLevels[levelIndex].label

        // 点击预览触发对焦（面单条码小、距离近，自动对焦常对到背景上）
        binding.preview.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN) focusAt(ev.x, ev.y)
            v.performClick()
            true
        }

        startedAt = System.currentTimeMillis()
        updateProgress()
        showDiag(emptyList())

        binding.preview.post { startCamera() }
    }

    private fun updateProgress() {
        val total = WaybillStore.totalCount()
        val done = WaybillStore.list.count { it.scanned }
        binding.tvProgress.text = if (total - done <= 0) {
            getString(R.string.scan_done_all)
        } else {
            "剩余 ${total - done} / $total · 已找到 $done"
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            cameraProvider = providerFuture.get()
            bindUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        provider.unbindAll()

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(binding.preview.surfaceProvider)
        }
        // 按档位设定分析帧分辨率：远距离小条码需要更多像素才能被解出
        // KEEP_ONLY_LATEST：分析慢时丢弃旧帧，宁可少分析几帧也要保证每帧清晰
        // 设备不支持该档位时回退到最接近的可用分辨率（实际值见首帧提示）
        val level = resolutionLevels[levelIndex]
        reportedAnalysisSize = false
        imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(level.width, level.height),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(analysisExecutor, ::analyzeImage) }

        try {
            camera = provider.bindToLifecycle(
                this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageAnalysis
            )
            // 重绑后闪光灯会复位，需要恢复
            if (torchOn) camera?.cameraControl?.enableTorch(true)
        } catch (e: Exception) {
            Toast.makeText(this, "摄像头启动失败: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    /** 切换识别画质档位：720P → 1080P → 4K 循环，立即重绑摄像头生效 */
    private fun cycleResolutionLevel() {
        levelIndex = (levelIndex + 1) % resolutionLevels.size
        getSharedPreferences("camera_settings", MODE_PRIVATE)
            .edit().putInt("analysis_resolution_index", levelIndex).apply()
        val level = resolutionLevels[levelIndex]
        binding.btnResolution.text = level.label
        Toast.makeText(this, "识别画质：${level.label}", Toast.LENGTH_SHORT).show()
        bindUseCases()
    }

    /** 若实际分析分辨率与所选档位不符（设备不支持），提示一次以便判断效果 */
    private fun reportActualAnalysisSize(actualW: Int, actualH: Int) {
        val level = resolutionLevels[levelIndex]
        val matches = (actualW == level.width && actualH == level.height) ||
            (actualW == level.height && actualH == level.width)
        if (matches) return
        runOnUiThread {
            if (destroyed) return@runOnUiThread
            Toast.makeText(
                this,
                "设备未支持 ${level.label}，实际分析 ${actualW}×${actualH}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** 框位置线性插值，平滑帧间抖动 */
    private fun lerp(a: RectF, b: RectF, t: Float): RectF = RectF(
        a.left + (b.left - a.left) * t,
        a.top + (b.top - a.top) * t,
        a.right + (b.right - a.right) * t,
        a.bottom + (b.bottom - a.bottom) * t
    )

    private fun rectOf(f: RectF): Rect =
        Rect(f.left.toInt(), f.top.toInt(), f.right.toInt(), f.bottom.toInt())

    /** 点击屏幕对焦到指定点 */
    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val point = binding.preview.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    /** 切换闪光灯开关（暗光环境辅助识别） */
    private fun toggleTorch() {
        val cam = camera ?: return
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
        binding.btnFlash.setImageResource(
            if (torchOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off
        )
    }

    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    private fun analyzeImage(proxy: ImageProxy) {
        if (destroyed) {
            proxy.close()
            return
        }
        val mediaImage = proxy.image
        if (mediaImage == null) {
            proxy.close()
            return
        }
        // 首帧：若设备未支持所选档位，提示实际分析分辨率
        if (!reportedAnalysisSize) {
            reportedAnalysisSize = true
            reportActualAnalysisSize(proxy.width, proxy.height)
        }

        val rotation = proxy.imageInfo.rotationDegrees
        // 尺寸必须在 close 之前取出：90/270 时宽高互换
        val swap = rotation == 90 || rotation == 270
        val imgW = if (swap) proxy.height else proxy.width
        val imgH = if (swap) proxy.width else proxy.height

        val image = InputImage.fromMediaImage(mediaImage, rotation)
        try {
            scanner.process(image)
                .addOnSuccessListener { barcodes -> renderTargets(barcodes, imgW, imgH) }
                .addOnFailureListener { e ->
                    runOnUiThread {
                        if (!destroyed) showToast("识别引擎错误: ${e.message}")
                    }
                }
                .addOnCompleteListener {
                    // 关键：帧处理完必须归还 ImageProxy，否则 CameraX 停止送新帧
                    proxy.close()
                }
        } catch (t: Throwable) {
            // Activity 销毁后 scanner 可能已 close，避免分析线程抛异常崩溃
            proxy.close()
        }
    }

    /** 把识别到的条码转换成 OverlayView 的 Target 并刷新（图像尺寸已按旋转处理） */
    private fun renderTargets(barcodes: List<Barcode>, imgW: Int, imgH: Int) {
        val now = System.currentTimeMillis()

        // 更新帧间追踪条目：位置平滑 + 记录最近一次检测时间
        for (b in barcodes) {
            val raw = b.rawValue ?: continue
            val box = b.boundingBox ?: continue
            val t = tracked.getOrPut(raw) { Tracked(raw) }
            val next = RectF(box)
            t.box = if (t.lastSeen == 0L) next else lerp(t.box, next, smoothAlpha)
            t.waybill = WaybillStore.findByRaw(raw)
            t.lastSeen = now
        }
        // 超时未再检测到的条目才移除（避免手持移动时高亮框闪烁）
        tracked.filterValues { now - it.lastSeen > holdMs }.keys.forEach { tracked.remove(it) }

        var needUpdateProgress = false
        val newlyFound = mutableSetOf<String>()
        // 识别到但不在列表里的运单号（仅形似运单号的才提示，忽略货架上其他包裹的随机码）
        val unmatched = linkedSetOf<String>()
        for (b in barcodes) {
            val raw = b.rawValue ?: continue
            val w = WaybillStore.findByRaw(raw)
            if (w == null) {
                if (looksLikeWaybill(raw)) unmatched.add(raw)
                continue
            }
            if (!w.scanned) {
                WaybillStore.markScanned(w.number)
                needUpdateProgress = true
                if (vibrated.add(w.number)) newlyFound.add(w.number)
            }
        }

        val targets = tracked.values.map {
            OverlayView.Target(rectOf(it.box), it.rawValue, it.waybill)
        }

        runOnUiThread {
            if (destroyed) return@runOnUiThread
            binding.overlay.setImageSize(imgW, imgH)
            binding.overlay.setTargets(targets)
            if (needUpdateProgress) updateProgress()
            showDiag(targets)

            when {
                newlyFound.isNotEmpty() -> {
                    vibrate()
                    showToast(getString(R.string.scan_found) + "：" + newlyFound.first())
                }
                unmatched.isNotEmpty() -> {
                    val msg = "识别到疑似运单号但不在列表: " + unmatched.joinToString(" | ")
                    if (now - lastUnmatchedToastAt > 3000 && msg != lastToast) {
                        lastUnmatchedToastAt = now
                        showToast(msg)
                    }
                }
                else -> {
                    // 连续 8 秒读不到任何条码 → 提示一次
                    val gap = now - maxOf(startedAt, lastSeenAnyBarcode)
                    if (!warnedNoBarcode && gap > 8000) {
                        warnedNoBarcode = true
                        showToast("未识别到条码：请靠近并对准条形码后点击屏幕对焦")
                    }
                }
            }
            if (barcodes.isNotEmpty()) {
                lastSeenAnyBarcode = now
                warnedNoBarcode = false
            }
        }
    }

    private fun looksLikeWaybill(raw: String): Boolean =
        waybillShape.matches(raw.trim().uppercase())

    /** 底部提示：只在列表为空时显示引导，其余时间保持简洁 */
    private fun showDiag(targets: List<OverlayView.Target>) {
        val total = WaybillStore.totalCount()
        if (total == 0) {
            binding.tvHint.text = "运单列表为空：请先回到主界面粘贴文字并点「提取运单号」"
            return
        }
        val done = WaybillStore.list.count { it.scanned }
        if (done >= total) {
            binding.tvHint.text = getString(R.string.scan_done_all)
        } else {
            binding.tvHint.text = "移动摄像头扫视货架，匹配的运单会高亮标注"
        }
    }

    /** 节流 Toast：内容相同则不再弹出 */
    private fun showToast(msg: String) {
        if (msg == lastToast) return
        lastToast = msg
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun vibrate() {
        val vibrator = getSystemService(Vibrator::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(
                VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(150)
        }
    }

    override fun onDestroy() {
        destroyed = true
        super.onDestroy()
        binding.overlay.clearTargets()
        scanner.close()
        analysisExecutor.shutdown()
    }
}
