package com.srimon.aiassistant

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.ai.client.generativeai.GenerativeModel
import com.google.ai.client.generativeai.type.content
import com.srimon.aiassistant.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var imageCapture: ImageCapture? = null

    private var idleAnimator: ObjectAnimator? = null
    private var talkAnimator: ObjectAnimator? = null

    private var isStepByStepMode = false
    private var stepQueue: MutableList<String> = mutableListOf()
    private var lastFullResponse = ""
    private var lastUserPrompt = ""

    private val followUpHandler = Handler(Looper.getMainLooper())
    private val followUpRunnable = Runnable {
        if (isStepByStepMode && stepQueue.isNotEmpty()) {
            speakText("আগের ধাপটি কি হয়ে গেছে? পরের ধাপে যাবো?")
        }
    }

    private val generativeModel by lazy {
        GenerativeModel(
            modelName = "gemini-2.5-flash",
            apiKey = BuildConfig.GEMINI_API_KEY
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        checkPermissions()
        setupCharacterAnimations()
        setupTTS()
        setupSpeechRecognizer()
        startBackCamera()

        binding.btnMic.setOnClickListener {
            followUpHandler.removeCallbacks(followUpRunnable)
            startListening()
        }

        binding.btnCamera.setOnClickListener {
            followUpHandler.removeCallbacks(followUpRunnable)
            captureAndAnalyzeImage()
        }

        binding.btnMenu.setOnClickListener { view ->
            showSettingsMenu(view)
        }
    }

    private fun checkPermissions() {
        val permissions = arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        )
        val needed = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
        }
    }

    // ৪টি অ্যানিমেশন স্টেট: Idle, Talking, TurnBack, TurnFront
    private fun setupCharacterAnimations() {
        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 1.03f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 1.04f)
        idleAnimator = ObjectAnimator.ofPropertyValuesHolder(binding.ivCharacter, scaleX, scaleY).apply {
            duration = 1600
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            start()
        }

        talkAnimator = ObjectAnimator.ofFloat(binding.ivCharacter, View.TRANSLATION_Y, 0f, -14f).apply {
            duration = 280
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
        }
    }

    private fun setCharacterState(state: String) {
        runOnUiThread {
            when (state) {
                "Idle" -> {
                    talkAnimator?.cancel()
                    binding.ivCharacter.translationY = 0f
                    binding.ivCharacter.alpha = 1.0f
                    binding.tvThinkingCloud.visibility = View.GONE
                    if (idleAnimator?.isRunning != true) idleAnimator?.start()
                }
                "Talking" -> {
                    binding.tvThinkingCloud.visibility = View.GONE
                    if (talkAnimator?.isRunning != true) talkAnimator?.start()
                }
                "TurnBack" -> {
                    talkAnimator?.cancel()
                    binding.ivCharacter.animate().scaleX(-0.92f).alpha(0.75f).setDuration(350).start()
                    binding.tvThinkingCloud.text = "💭 ভাবছি..."
                    binding.tvThinkingCloud.visibility = View.VISIBLE
                }
                "TurnFront" -> {
                    binding.ivCharacter.animate().scaleX(1.0f).alpha(1.0f).setDuration(350).start()
                }
            }
        }
    }

    private fun setupTTS() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val bnResult = tts?.setLanguage(Locale("bn", "IN"))
                if (bnResult == TextToSpeech.LANG_MISSING_DATA || bnResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.language = Locale.US
                }
                tts?.setPitch(1.12f)
                tts?.setSpeechRate(1.0f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        setCharacterState("Talking")
                    }

                    override fun onDone(utteranceId: String?) {
                        setCharacterState("Idle")
                        if (isStepByStepMode && stepQueue.isNotEmpty() && utteranceId == "STEP_MSG") {
                            runOnUiThread {
                                followUpHandler.postDelayed(followUpRunnable, 8000)
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        setCharacterState("Idle")
                    }
                })
            }
        }
    }

    private fun speakText(text: String, utteranceId: String = "NORMAL_MSG") {
        runOnUiThread {
            binding.tvStatus.text = text
            val params = Bundle()
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        }
    }

    private fun setupSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                binding.tvStatus.text = "🎙️ বলো, আমি শুনছি..."
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                binding.tvStatus.text = "⏳ প্রসেস হচ্ছে..."
            }
            override fun onError(error: Int) {
                binding.tvStatus.text = "আবার মাইক চেপে বলো।"
                setCharacterState("Idle")
            }
            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spokenText = matches?.firstOrNull() ?: return
                handleUserCommand(spokenText)
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
    }

    private fun startListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            checkPermissions()
            return
        }
        tts?.stop()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        speechRecognizer?.startListening(intent)
    }

    private fun handleUserCommand(query: String) {
        val lower = query.lowercase()
        lastUserPrompt = query

        // গান প্লে করার কমান্ড চেক
        if (lower.contains("গান") || lower.contains("play") || lower.contains("song") || lower.contains("বাজাও")) {
            val songQuery = query.replace("গান", "").replace("বাজাও", "").replace("play", "", true).trim()
            playMusicSearch(songQuery.ifEmpty { "trending songs" })
            return
        }

        // ইমেইলে পাঠানোর কমান্ড চেক
        if (lower.contains("ইমেইল") || lower.contains("email") || lower.contains("মেইল")) {
            promptAndSendEmail(lastFullResponse.ifEmpty { query })
            return
        }

        // স্টেপ-বাই-স্টেপ পরবর্তী ধাপ কমান্ড
        if (isStepByStepMode && stepQueue.isNotEmpty() &&
            (lower.contains("হ্যাঁ") || lower.contains("হয়েছে") || lower.contains("next") || lower.contains("পরের") || lower.contains("yes"))
        ) {
            val nextStep = stepQueue.removeAt(0)
            speakText(nextStep, "STEP_MSG")
            return
        }

        askGemini(query, null)
    }

    private fun playMusicSearch(songName: String) {
        speakText("ঠিক আছে, $songName চালু করছি।")
        val encoded = URLEncoder.encode(songName, "UTF-8")
        val ytIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded"))
        startActivity(ytIntent)
    }

    // শুধুমাত্র ব্যাক ক্যামেরা ও অটো-ফ্ল্যাশ
    private fun startBackCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.hiddenPreviewView.surfaceProvider)
            }
            imageCapture = ImageCapture.Builder()
                .setFlashMode(ImageCapture.FLASH_MODE_AUTO)
                .build()

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun captureAndAnalyzeImage() {
        val capture = imageCapture ?: run {
            startBackCamera()
            Toast.makeText(this, "ক্যামেরা প্রস্তুত হচ্ছে, আবার চাপুন", Toast.LENGTH_SHORT).show()
            return
        }

        setCharacterState("TurnBack")
        binding.tvStatus.text = "📸 ব্যাক ক্যামেরা দিয়ে দেখছি..."

        capture.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bitmap = imageProxyToBitmap(image)
                image.close()
                setCharacterState("TurnFront")
                binding.tvThinkingCloud.text = "💭 ছবিটি বিশ্লেষণ করছি..."
                binding.tvThinkingCloud.visibility = View.VISIBLE
                askGemini("এই ছবিতে কী দেখা যাচ্ছে তা বন্ধুসুলভভাবে ছোট করে বুঝিয়ে বলো। কোনো সমস্যা বা লেখা থাকলে সমাধান দাও।", bitmap)
            }

            override fun onError(exception: ImageCaptureException) {
                setCharacterState("TurnFront")
                setCharacterState("Idle")
                speakText("দুঃখিত, ছবিটি স্পষ্ট আসেনি। আবার চেষ্টা করো।")
            }
        })
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun askGemini(prompt: String, image: Bitmap?) {
        setCharacterState("TurnBack")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val systemHint = if (isStepByStepMode) {
                    "তুমি একজন বন্ধুসুলভ মেয়ে AI অ্যাসিস্ট্যান্ট। ইউজার যে ভাষায় প্রশ্ন করবে সেই ভাষায় উত্তর দাও। উত্তরটি ধাপে ধাপে (Step 1, Step 2...) ছোট ছোট লাইনে দাও।"
                } else {
                    "তুমি একজন বন্ধুসুলভ মেয়ে AI অ্যাসিস্ট্যান্ট। ইউজার যে ভাষায় প্রশ্ন করবে সেই ভাষায় সংক্ষেপে ও স্পষ্টভাবে উত্তর দাও।"
                }

                val response = if (image != null) {
                    generativeModel.generateContent(content {
                        image(image)
                        text("$systemHint\nপ্রশ্ন: $prompt")
                    })
                } else {
                    generativeModel.generateContent("$systemHint\nপ্রশ্ন: $prompt")
                }

                val reply = response.text?.replace("*", "")?.trim()
                    ?: "দুঃখিত, আমি উত্তরটি বুঝতে পারিনি।"
                lastFullResponse = reply

                withContext(Dispatchers.Main) {
                    setCharacterState("TurnFront")
                    if (isStepByStepMode) {
                        val lines = reply.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                        if (lines.size > 1) {
                            stepQueue = lines.toMutableList()
                            val firstStep = stepQueue.removeAt(0)
                            speakText(firstStep, "STEP_MSG")
                        } else {
                            speakText(reply)
                        }
                    } else {
                        speakText(reply)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    setCharacterState("TurnFront")
                    setCharacterState("Idle")
                    speakText("ইন্টারনেট বা এপিআই সংযোগে সমস্যা হচ্ছে।")
                }
            }
        }
    }

    private fun showSettingsMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, if (isStepByStepMode) "✅ স্টেপ-বাই-স্টেপ মোড: চালু" else "⬜ স্টেপ-বাই-স্টেপ মোড: বন্ধ")
        popup.menu.add(0, 2, 1, "📧 শেষ উত্তরটি ইমেইলে পাঠান")
        popup.menu.add(0, 3, 2, "⚙️ সেভ করা ইমেইল পরিবর্তন")

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    isStepByStepMode = !isStepByStepMode
                    Toast.makeText(
                        this,
                        if (isStepByStepMode) "স্টেপ-বাই-স্টেপ মোড চালু হয়েছে" else "সাধারণ মোড চালু হয়েছে",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                2 -> promptAndSendEmail(lastFullResponse.ifEmpty { "কোনো সাম্প্রতিক উত্তর পাওয়া যায়নি।" })
                3 -> askUserEmailDialog(null)
            }
            true
        }
        popup.show()
    }

    private fun promptAndSendEmail(contentToSend: String) {
        val prefs = getSharedPreferences("ai_prefs", MODE_PRIVATE)
        val savedEmail = prefs.getString("user_email", null)
        if (savedEmail.isNullOrBlank()) {
            askUserEmailDialog(contentToSend)
        } else {
            sendEmailViaScript(savedEmail, contentToSend)
        }
    }

    private fun askUserEmailDialog(contentToSend: String?) {
        val input = EditText(this).apply {
            hint = "আপনার Gmail ঠিকানা লিখুন"
        }
        AlertDialog.Builder(this)
            .setTitle("ইমেইল ঠিকানা সেভ করুন")
            .setView(input)
            .setPositiveButton("সেভ") { _, _ ->
                val email = input.text.toString().trim()
                if (email.contains("@")) {
                    getSharedPreferences("ai_prefs", MODE_PRIVATE).edit().putString("user_email", email).apply()
                    if (contentToSend != null) sendEmailViaScript(email, contentToSend)
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun sendEmailViaScript(email: String, message: String) {
        val scriptUrl = BuildConfig.EMAIL_SCRIPT_URL
        if (scriptUrl.isBlank()) {
            speakText("ইমেইল স্ক্রিপ্ট লিঙ্ক সেট করা নেই।")
            return
        }
        speakText("ইমেইল পাঠাচ্ছি...")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val json = JSONObject().apply {
                    put("email", email)
                    put("subject", "AI Assistant সমাধান: $lastUserPrompt")
                    put("message", message)
                }
                val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder().url(scriptUrl).post(body).build()
                OkHttpClient().newCall(request).execute().use { resp ->
                    withContext(Dispatchers.Main) {
                        if (resp.isSuccessful) speakText("তোমার ইমেইলে উত্তরটি পাঠিয়ে দিয়েছি।")
                        else speakText("ইমেইল পাঠানো যায়নি।")
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    speakText("ইমেইল পাঠাতে নেটওয়ার্ক সমস্যা হয়েছে।")
                }
            }
        }
    }

    override fun onDestroy() {
        followUpHandler.removeCallbacks(followUpRunnable)
        tts?.shutdown()
        speechRecognizer?.destroy()
        super.onDestroy()
    }
}
