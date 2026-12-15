package ru.family.videonatv

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService

class VoiceInput(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var busy = false
    @Volatile private var closed = false
    private var generation = 0

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var speech: SpeechService? = null
    private var timeout: Runnable? = null

    private fun parse(json: String?, key: String): String {
        return try {
            val o = JSONObject(json ?: return "")
            o.optString(key, "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    fun start(
        onStarted: () -> Unit,
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (busy || closed) return
        busy = true
        val myGen = ++generation
        kotlin.concurrent.thread(name = "VoskLoad") {
            try {
                val loaded: Model
                val existing = model
                if (existing != null) {
                    loaded = existing
                } else {
                    val fresh = Model(StorageService.sync(appContext, "model-ru", "model"))
                    if (closed || !busy || myGen != generation) {
                        fresh.close()
                        return@thread
                    }
                    model = fresh
                    loaded = fresh
                }
                if (closed || !busy || myGen != generation) return@thread
                main.post {
                    if (closed || !busy || myGen != generation) return@post
                    startRecognition(loaded, onStarted, onPartial, onResult, onError)
                }
            } catch (e: Exception) {
                busy = false
                main.post {
                    if (!closed) onError("Не удалось загрузить голосовой ввод: ${e.message ?: "ошибка"}")
                }
            }
        }
    }

    private fun clearTimeout() {
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
    }

    private fun releaseSpeech() {
        clearTimeout()
        try { speech?.stop() } catch (_: Exception) {}
        try { speech?.shutdown() } catch (_: Exception) {}
        speech = null
        try { recognizer?.close() } catch (_: Exception) {}
        recognizer = null
        busy = false
    }

    private fun startRecognition(
        m: Model,
        onStarted: () -> Unit,
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        var finished = false
        fun finishResult(text: String) {
            if (finished) return
            finished = true
            releaseSpeech()
            onResult(text)
        }
        fun finishError(msg: String) {
            if (finished) return
            finished = true
            releaseSpeech()
            onError(msg)
        }
        try {
            val rec = Recognizer(m, 16000f)
            recognizer = rec
            val ss = SpeechService(rec, 16000f)
            speech = ss
            val listener = object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    val t = parse(hypothesis, "partial")
                    if (t.isNotBlank() && !finished) onPartial(t)
                }

                override fun onResult(hypothesis: String?) {
                    val t = parse(hypothesis, "text")
                    if (t.isNotBlank()) finishResult(t)
                }

                override fun onFinalResult(hypothesis: String?) {
                    val t = parse(hypothesis, "text")
                    if (t.isNotBlank()) finishResult(t)
                    else finishError("Ничего не расслышал. Попробуйте ещё раз.")
                }

                override fun onError(e: Exception?) {
                    finishError("Ошибка микрофона: ${e?.message ?: "не удалось записать"}")
                }

                override fun onTimeout() {
                    finishError("Ничего не расслышал. Попробуйте ещё раз.")
                }
            }
            if (!ss.startListening(listener)) {
                finished = true
                releaseSpeech()
                onError("Не удалось открыть микрофон.")
                return
            }
            onStarted()
            val to = Runnable {
                if (!finished && busy) finishError("Ничего не расслышал. Попробуйте ещё раз.")
            }
            timeout = to
            main.postDelayed(to, 9000)
        } catch (e: Exception) {
            finishError("Не удалось запустить голосовой ввод: ${e.message ?: "ошибка"}")
        }
    }

    fun stop() {
        main.post {
            generation++
            clearTimeout()
            if (busy) releaseSpeech()
        }
    }

    fun shutdown() {
        closed = true
        busy = false
        generation++
        main.removeCallbacksAndMessages(null)
        clearTimeout()
        try { speech?.stop() } catch (_: Exception) {}
        try { speech?.shutdown() } catch (_: Exception) {}
        speech = null
        try { recognizer?.close() } catch (_: Exception) {}
        recognizer = null
        try { model?.close() } catch (_: Exception) {}
        model = null
    }
}
