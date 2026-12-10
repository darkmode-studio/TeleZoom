package com.darkmodestudio.telezoom.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.darkmodestudio.telezoom.imaging.SuperResEngine
import com.darkmodestudio.telezoom.imaging.YuvFrameData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class ShutterFloor(val label: String, val maxExposureNs: Long?) {
    AUTO("AUTO", null),
    S_125("1/125s", 8_000_000L),
    S_250("1/250s", 4_000_000L),
    S_500("1/500s", 2_000_000L)
}

data class SensorDiagnostics(
    val cameraId: String = "0",
    val hardwareLevel: String = "Unknown",
    val burstSizeLabel: String = "--",
    val maxDigitalZoom: Float = 8f,
    val supportsRaw: Boolean = false,
    val sensorOrientation: Int = 90
)

class Camera2Controller(private val context: Context) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null
    private var textureView: TextureView? = null

    private var activeArraySize: Rect = Rect(0, 0, 4000, 3000)
    private var zoomRange: Range<Float> = Range(1f, 8f)
    private var previewSize: Size = Size(1440, 1080)
    private var burstSize: Size = Size(1600, 1200)
    private var currentZoom: Float = 1f
    private var torchEnabled: Boolean = false
    private var shutterFloor: ShutterFloor = ShutterFloor.S_250

    private val _diagnostics = MutableStateFlow(SensorDiagnostics())
    val diagnostics: StateFlow<SensorDiagnostics> = _diagnostics.asStateFlow()

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    @Volatile private var burstCollector: MutableList<YuvFrameData>? = null
    @Volatile private var burstTargetCount: Int = 0
    @Volatile private var burstDeferred: CompletableDeferred<List<YuvFrameData>>? = null
    @Volatile private var burstProgressCallback: ((Int, Int) -> Unit)? = null

    fun start(view: TextureView) {
        textureView = view
        startBgThread()
        if (view.isAvailable) {
            openCamera(view.width, view.height)
        } else {
            view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    openCamera(width, height)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    configureTransform(width, height)
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
    }

    fun stop() {
        _isReady.value = false
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            imageReader?.close()
            imageReader = null
        } catch (_: Exception) {
        }
        stopBgThread()
    }

    private fun startBgThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("TeleZoomCameraBg").apply { start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    private fun stopBgThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join(500)
        } catch (_: Exception) {
        }
        bgThread = null
        bgHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(viewWidth: Int, viewHeight: Int) {
        try {
            val backId = findBestRearCameraId() ?: return
            val chars = cameraManager.getCameraCharacteristics(backId)
            activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: Rect(0, 0, 4000, 3000)

            val maxZoom = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 8f)
                .coerceAtLeast(4f)
            zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, maxZoom)
            } else {
                Range(1f, maxZoom)
            }

            val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val hwLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL 3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                else -> "LEGACY"
            }

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()

            burstSize = pickOptimalBurstSize(yuvSizes)
            previewSize = pickOptimalPreviewSize(previewSizes, burstSize)

            _diagnostics.value = SensorDiagnostics(
                cameraId = backId,
                hardwareLevel = hwLevel,
                burstSizeLabel = "${burstSize.width}x${burstSize.height}",
                maxDigitalZoom = zoomRange.upper.coerceAtMost(10f),
                supportsRaw = supportsRaw,
                sensorOrientation = orientation
            )

            configureTransform(viewWidth, viewHeight)

            imageReader?.close()
            imageReader = ImageReader.newInstance(
                burstSize.width,
                burstSize.height,
                ImageFormat.YUV_420_888,
                4
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val collector = burstCollector
                        if (collector != null && collector.size < burstTargetCount) {
                            val frame = SuperResEngine.extractYuvFrame(img)
                            collector.add(frame)
                            burstProgressCallback?.invoke(collector.size, burstTargetCount)
                            if (collector.size >= burstTargetCount) {
                                val done = collector.toList()
                                burstCollector = null
                                burstDeferred?.complete(done)
                            }
                        }
                    } finally {
                        img.close()
                    }
                }, bgHandler)
            }

            cameraManager.openCamera(backId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createPreviewSession()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                    _isReady.value = false
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    _isReady.value = false
                }
            }, bgHandler)
        } catch (_: Exception) {
            _isReady.value = false
        }
    }

    private fun findBestRearCameraId(): String? {
        var bestId: String? = null
        var bestPixels = 0L
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val px = if (rect != null) rect.width().toLong() * rect.height().toLong() else 0L
            if (px > bestPixels) {
                bestPixels = px
                bestId = id
            }
        }
        return bestId ?: cameraManager.cameraIdList.firstOrNull()
    }

    private fun pickOptimalBurstSize(sizes: List<Size>): Size {
        val fourByThree = sizes.filter {
            val ratio = it.width.toFloat() / it.height.toFloat()
            abs(ratio - 4f / 3f) < 0.08f && it.width in 1280..2100
        }.sortedByDescending { it.width * it.height }
        if (fourByThree.isNotEmpty()) return fourByThree.first()
        return sizes
            .filter { it.width <= 2100 && it.height <= 1600 }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { abs(it.width - 1600) }
            ?: Size(1600, 1200)
    }

    private fun pickOptimalPreviewSize(sizes: List<Size>, target: Size): Size {
        val targetRatio = target.width.toFloat() / target.height.toFloat()
        return sizes
            .filter { it.width <= 1920 && abs(it.width.toFloat() / it.height.toFloat() - targetRatio) < 0.1f }
            .maxByOrNull { it.width * it.height }
            ?: sizes.firstOrNull { it.width <= 1920 }
            ?: Size(1440, 1080)
    }

    @Suppress("DEPRECATION")
    private fun createPreviewSession() {
        val camera = cameraDevice ?: return
        val tv = textureView ?: return
        val st = tv.surfaceTexture ?: return
        val reader = imageReader ?: return

        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(st)

        try {
            previewBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                applyZoomAndExposure(this, isCapture = false)
            }
            camera.createCaptureSession(
                listOf(previewSurface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        updatePreview()
                        _isReady.value = true
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        _isReady.value = false
                    }
                },
                bgHandler
            )
        } catch (_: Exception) {
            _isReady.value = false
        }
    }

    private fun applyZoomAndExposure(builder: CaptureRequest.Builder, isCapture: Boolean) {
        val clampedZoom = currentZoom.coerceIn(zoomRange.lower, zoomRange.upper.coerceAtMost(10f))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
        } else {
            val cropW = (activeArraySize.width() / clampedZoom).toInt().coerceAtLeast(64)
            val cropH = (activeArraySize.height() / clampedZoom).toInt().coerceAtLeast(64)
            val cx = activeArraySize.centerX()
            val cy = activeArraySize.centerY()
            builder.set(
                CaptureRequest.SCALER_CROP_REGION,
                Rect(cx - cropW / 2, cy - cropH / 2, cx + cropW / 2, cy + cropH / 2)
            )
        }

        builder.set(
            CaptureRequest.FLASH_MODE,
            if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
        )

        if (isCapture) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
        }

        val maxExp = shutterFloor.maxExposureNs
        if (maxExp != null && isCapture) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, -1)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0)
        }
    }

    private fun updatePreview() {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        try {
            applyZoomAndExposure(builder, isCapture = false)
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {
        }
    }

    fun setZoom(zoom: Float) {
        currentZoom = zoom.coerceIn(1f, _diagnostics.value.maxDigitalZoom)
        updatePreview()
    }

    fun setTorch(enabled: Boolean) {
        torchEnabled = enabled
        updatePreview()
    }

    fun setShutterFloor(floor: ShutterFloor) {
        shutterFloor = floor
        updatePreview()
    }

    fun triggerFocus(normX: Float, normY: Float) {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        try {
            val areaW = (activeArraySize.width() * 0.15f).toInt()
            val areaH = (activeArraySize.height() * 0.15f).toInt()
            val sensorX = (normY * activeArraySize.width()).toInt().coerceIn(areaW / 2, activeArraySize.width() - areaW / 2)
            val sensorY = ((1f - normX) * activeArraySize.height()).toInt().coerceIn(areaH / 2, activeArraySize.height() - areaH / 2)
            val rect = Rect(
                max(0, sensorX - areaW / 2),
                max(0, sensorY - areaH / 2),
                min(activeArraySize.width(), sensorX + areaW / 2),
                min(activeArraySize.height(), sensorY + areaH / 2)
            )
            val metering = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), null, bgHandler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {
        }
    }

    suspend fun captureBurstFrames(
        frameCount: Int,
        onFrameCaptured: (Int, Int) -> Unit
    ): List<YuvFrameData> {
        val camera = cameraDevice ?: return emptyList()
        val session = captureSession ?: return emptyList()
        val reader = imageReader ?: return emptyList()

        val deferred = CompletableDeferred<List<YuvFrameData>>()
        burstCollector = mutableListOf()
        burstTargetCount = frameCount
        burstDeferred = deferred
        burstProgressCallback = onFrameCaptured

        try {
            val requests = List(frameCount) {
                camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    applyZoomAndExposure(this, isCapture = true)
                }.build()
            }
            session.captureBurst(requests, null, bgHandler)
        } catch (_: Exception) {
            burstCollector = null
            return emptyList()
        }

        val collected = withTimeoutOrNull(4500L) { deferred.await() }
            ?: burstCollector?.toList().orEmpty()
        burstCollector = null
        burstDeferred = null
        burstProgressCallback = null
        return collected
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        val tv = textureView ?: return
        if (viewWidth == 0 || viewHeight == 0) return
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = max(
            viewHeight.toFloat() / previewSize.width.toFloat(),
            viewWidth.toFloat() / previewSize.height.toFloat()
        )
        matrix.postScale(scale, scale, centerX, centerY)
        tv.post { tv.setTransform(matrix) }
    }
}
