package com.form.laserarena

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.Size
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : ComponentActivity(), SensorEventListener {
    private lateinit var webView: WebView
    private lateinit var previewView: PreviewView
    private lateinit var sensorManager: SensorManager
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var rotationSensor: Sensor? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var voiceEnabled = false
    private var cameraPending = false
    private var voicePending = false
    private var lastFrameSentAt = 0L
    private val cameraRequest = 41
    private val audioRequest = 42
    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)

    inner class AndroidBridge {
        @JavascriptInterface fun vibrate(durationMs: Int) {
            runOnUiThread {
                try {
                    val vibrator = getSystemService(android.os.Vibrator::class.java)
                    if (vibrator?.hasVibrator() == true) vibrator.vibrate(
                        android.os.VibrationEffect.createOneShot(durationMs.coerceIn(20, 250).toLong(), android.os.VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                } catch (_: Exception) { }
            }
        }
        @JavascriptInterface fun startCamera() {
            runOnUiThread {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    bindCamera()
                } else {
                    cameraPending = true
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.CAMERA), cameraRequest)
                }
            }
        }
        @JavascriptInterface fun stopCamera() { runOnUiThread { stopNativeCamera() } }
        @JavascriptInterface fun startVoice() {
            runOnUiThread {
                if (!SpeechRecognizer.isRecognitionAvailable(this@MainActivity)) {
                    voiceState(false, "Thiết bị không hỗ trợ nhận diện giọng nói.")
                } else if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    beginVoiceRecognition()
                } else {
                    voicePending = true
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), audioRequest)
                }
            }
        }
        @JavascriptInterface fun stopVoice() { runOnUiThread { stopVoiceRecognition("Đã tắt điều khiển giọng nói.") } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        )
        cameraExecutor = Executors.newSingleThreadExecutor()
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        val root = FrameLayout(this)
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(previewView)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        webView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest) =
                    assetLoader.shouldInterceptRequest(request.url)
            }
            webChromeClient = WebChromeClient()
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(webView)
        setContentView(root)
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    private fun js(script: String) {
        if (::webView.isInitialized) webView.post { webView.evaluateJavascript(script, null) }
    }

    private fun bindCamera() {
        js("window.onNativeCameraState && window.onNativeCameraState('starting','Đang khởi động camera Android…')")
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
                val preview = Preview.Builder().setTargetRotation(rotation).build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(640, 480))
                    .setTargetRotation(rotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(cameraExecutor) { image ->
                    try {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastFrameSentAt >= 160) {
                            lastFrameSentAt = now
                            sendFrameToWeb(image)
                        }
                    } catch (_: Exception) { } finally { image.close() }
                }
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                js("window.onNativeCameraReady && window.onNativeCameraReady(640,480)")
            } catch (e: Exception) {
                js("window.onNativeCameraState && window.onNativeCameraState('error'," + JSONObject.quote("Không khởi động được camera: " + (e.message ?: "lỗi không rõ")) + ")")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun sendFrameToWeb(image: ImageProxy) {
        val bytes = imageToJpeg(image) ?: return
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val rotation = image.imageInfo.rotationDegrees
        js("window.onNativeCameraFrame && window.onNativeCameraFrame('" + encoded + "'," + rotation + ")")
    }

    private fun imageToJpeg(image: ImageProxy): ByteArray? {
        if (image.format != ImageFormat.YUV_420_888) return null
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val nv21 = ByteArray(width * height + width * height / 2)
        var out = 0
        val yBuffer = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        for (row in 0 until height) {
            val rowStart = row * yRowStride
            for (col in 0 until width) nv21[out++] = yBuffer.get(rowStart + col * yPixelStride)
        }
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride
        for (row in 0 until height / 2) {
            for (col in 0 until width / 2) {
                val index = row * uvRowStride + col * uvPixelStride
                nv21[out++] = vBuffer.get(index)
                nv21[out++] = uBuffer.get(index)
            }
        }
        val output = ByteArrayOutputStream()
        return try {
            YuvImage(nv21, ImageFormat.NV21, width, height, null)
                .compressToJpeg(Rect(0, 0, width, height), 58, output)
            output.toByteArray()
        } catch (_: Exception) { null }
    }

    private fun stopNativeCamera() {
        try { cameraProvider?.unbindAll() } catch (_: Exception) { }
        cameraProvider = null
        js("window.onNativeCameraStopped && window.onNativeCameraStopped()")
    }

    private fun voiceState(enabled: Boolean, message: String) {
        js("window.onVoiceState && window.onVoiceState(" + enabled + "," + JSONObject.quote(message) + ")")
    }

    private fun beginVoiceRecognition() {
        stopVoiceRecognition(null)
        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { voiceState(true, "Đang nghe lệnh tiếng Việt…") }
                override fun onBeginningOfSpeech() { }
                override fun onRmsChanged(rmsdB: Float) { }
                override fun onBufferReceived(buffer: ByteArray?) { }
                override fun onEndOfSpeech() { }
                override fun onError(error: Int) {
                    if (voiceEnabled && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                        webView.postDelayed({ if (voiceEnabled) launchVoiceIntent() }, 350)
                    } else if (voiceEnabled) {
                        stopVoiceRecognition("Không nghe rõ hoặc dịch vụ giọng nói gặp lỗi (" + error + ").")
                    }
                }
                override fun onResults(results: Bundle?) {
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!spoken.isNullOrBlank()) js("window.onVoiceCommand && window.onVoiceCommand(" + JSONObject.quote(spoken) + ")")
                    if (voiceEnabled) webView.postDelayed({ if (voiceEnabled) launchVoiceIntent() }, 250)
                }
                override fun onPartialResults(partialResults: Bundle?) { }
                override fun onEvent(eventType: Int, params: Bundle?) { }
            })
            voiceEnabled = true
            launchVoiceIntent()
        } catch (e: Exception) {
            voiceEnabled = false
            voiceState(false, "Không thể bật giọng nói: " + (e.message ?: "lỗi"))
        }
    }

    private fun launchVoiceIntent() {
        if (!voiceEnabled) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try { speechRecognizer?.startListening(intent) } catch (_: Exception) {
            stopVoiceRecognition("Không thể bắt đầu nghe. Hãy thử lại.")
        }
    }

    private fun stopVoiceRecognition(message: String?) {
        voiceEnabled = false
        try { speechRecognizer?.stopListening(); speechRecognizer?.cancel(); speechRecognizer?.destroy() } catch (_: Exception) { }
        speechRecognizer = null
        if (message != null) voiceState(false, message)
    }

    override fun onResume() {
        super.onResume()
        rotationSensor?.also { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    override fun onPause() {
        sensorManager.unregisterListener(this)
        stopVoiceRecognition(null)
        super.onPause()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR || !::webView.isInitialized) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        val rotation = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) display?.rotation ?: Surface.ROTATION_0 else windowManager.defaultDisplay.rotation
        val ok = when (rotation) {
            Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(rotationMatrix, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remappedMatrix)
            Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(rotationMatrix, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remappedMatrix)
            Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(rotationMatrix, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, remappedMatrix)
            else -> SensorManager.remapCoordinateSystem(rotationMatrix, SensorManager.AXIS_X, SensorManager.AXIS_Y, remappedMatrix)
        }
        if (!ok) return
        val angles = FloatArray(3)
        SensorManager.getOrientation(remappedMatrix, angles)
        val yaw = angles[0].toDouble()
        val pitch = angles[1].toDouble()
        webView.post { webView.evaluateJavascript("window.onNativeOrientation?.(" + yaw + "," + pitch + ")", null) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) { }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == cameraRequest) {
            cameraPending = false
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) bindCamera()
            else js("window.onNativeCameraState && window.onNativeCameraState('error','Bạn chưa cấp quyền Camera.')")
        } else if (requestCode == audioRequest) {
            voicePending = false
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) beginVoiceRecognition()
            else voiceState(false, "Bạn chưa cấp quyền Micro.")
        }
    }

    override fun onDestroy() {
        stopVoiceRecognition(null)
        try { cameraProvider?.unbindAll() } catch (_: Exception) { }
        if (::cameraExecutor.isInitialized) cameraExecutor.shutdown()
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}