package ru.family.videonatv

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.Locale
import kotlin.math.roundToInt

private var darkPalette by mutableStateOf(false)
private val BgColor: Color get() = if (darkPalette) Color(0xFF0B0F1A) else Color(0xFFF7F8FC)
private val CardBg: Color get() = if (darkPalette) Color(0xFF1A2030) else Color.White
private val FieldBg: Color get() = if (darkPalette) Color(0xFF232B3D) else Color(0xFFF9FAFB)
private val ErrorBg: Color get() = if (darkPalette) Color(0xFF3A1D22) else Color(0xFFFFECEC)
private val Primary: Color get() = if (darkPalette) Color(0xFF7FA5FF) else Color(0xFF1F5EFF)
private val PrimarySoft: Color get() = if (darkPalette) Color(0xFF3A4F85) else Color(0xFFAFC4FF)
private val Success: Color get() = if (darkPalette) Color(0xFF4CCB7A) else Color(0xFF18873C)
private val Warn: Color get() = if (darkPalette) Color(0xFFE0A040) else Color(0xFFB86B00)
private val Err: Color get() = if (darkPalette) Color(0xFFFF7B7B) else Color(0xFFC62828)
private val TextDark: Color get() = if (darkPalette) Color(0xFFE8ECF5) else Color(0xFF172033)
private val TextMuted: Color get() = if (darkPalette) Color(0xFF9AA6BE) else Color(0xFF667085)
private val BorderColor: Color get() = if (darkPalette) Color(0xFF3A4560) else Color(0xFFD0D5DD)

private enum class InputMode { SEARCH, LINK }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tm = getSharedPreferences("tvcast", Context.MODE_PRIVATE).getString("theme_mode", "system") ?: "system"
        darkPalette = when (tm) {
            "dark" -> true
            "light" -> false
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        setContent {
            val scheme = if (darkPalette) darkColorScheme(
                primary = Primary, background = BgColor, surface = CardBg, onSurface = TextDark, error = Err
            ) else lightColorScheme(
                primary = Primary, background = BgColor, surface = CardBg, onSurface = TextDark, error = Err
            )
            MaterialTheme(colorScheme = scheme) {
                MainScreen()
            }
        }
    }
}

private fun readClipboard(ctx: Context): String {
    return try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        clip.getItemAt(0).coerceToText(ctx)?.toString()?.trim().orEmpty()
    } catch (_: Exception) {
        ""
    }
}

private fun formatTime(sec: Int): String {
    if (sec <= 0) return ""
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
}

@Composable
private fun MainScreen() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("tvcast", Context.MODE_PRIVATE) }
    val state by CastState.state.collectAsState()
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    var link by rememberSaveable { mutableStateOf(prefs.getString("last_link", "") ?: "") }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<VkSearchResult>>(emptyList()) }
    var searchBusy by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf("") }
    var searchDone by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf("") }
    var currentTv by remember { mutableStateOf<TvDevice?>(null) }
    var showPinDialog by remember { mutableStateOf(false) }
    var pinValue by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf("") }
    var pairingBusy by remember { mutableStateOf(false) }
    val hasIr = remember { IrRemote.hasEmitter(ctx) }
    var voiceListening by remember { mutableStateOf(false) }
    var voiceLoading by remember { mutableStateOf(false) }
    var voiceHint by remember { mutableStateOf("") }
    var voiceError by remember { mutableStateOf("") }
    val voiceRef = remember { mutableStateOf<VoiceInput?>(null) }
    var recent by remember { mutableStateOf<List<HistoryStore.Item>>(emptyList()) }
    var favorites by remember { mutableStateOf<List<HistoryStore.Item>>(emptyList()) }
    var favCurrent by remember { mutableStateOf(false) }
    var themeMode by remember { mutableStateOf(prefs.getString("theme_mode", "system") ?: "system") }
    var showOnboarding by remember { mutableStateOf(!prefs.getBoolean("onboarding_done", false)) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var diagText by remember { mutableStateOf("") }
    var pcDevice by remember { mutableStateOf<PcDevice?>(null) }
    var pcInfo by remember { mutableStateOf<PcRemoteInfo?>(null) }
    var ttsEngine by remember { mutableStateOf<TextToSpeech?>(null) }
    DisposableEffect(Unit) {
        var t: TextToSpeech? = null
        t = TextToSpeech(ctx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                runCatching { t?.language = Locale("ru", "RU") }
            }
        }
        ttsEngine = t
        onDispose {
            runCatching { t?.stop() }
            runCatching { t?.shutdown() }
            ttsEngine = null
        }
    }
    fun speak(text: String) {
        runCatching { ttsEngine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "limpaq") }
    }
    fun applyTheme(mode: String) {
        themeMode = mode
        prefs.edit().putString("theme_mode", mode).apply()
        darkPalette = when (mode) {
            "dark" -> true
            "light" -> false
            else -> (ctx.applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }
    LaunchedEffect(state.title, state.playback) {
        recent = HistoryStore.loadRecent(ctx)
        favorites = HistoryStore.loadFavorites(ctx)
        val id = prefs.getString("last_video_id", "") ?: ""
        favCurrent = HistoryStore.isFavorite(ctx, id)
    }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            resumed = event == Lifecycle.Event.ON_RESUME
            if (event == Lifecycle.Event.ON_STOP) {
                voiceRef.value?.shutdown()
                voiceRef.value = null
                voiceListening = false
                voiceLoading = false
                voiceHint = ""
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (CastState.state.value.playback == PlaybackStatus.IDLE && CastState.state.value.title.isBlank()) {
            val lt = prefs.getString("last_title", "") ?: ""
            val lp = prefs.getString("last_pos", "") ?: ""
            val ld = prefs.getString("last_dur", "") ?: ""
            if (lt.isNotBlank()) {
                CastState.update {
                    it.copy(
                        title = lt, position = lp, duration = ld,
                        playback = PlaybackStatus.STOPPED, info = "Последний просмотр"
                    )
                }
            }
        }
        var fails = 0
        var lastFullScan = 0L
        while (true) {
            if (!resumed) {
                delay(1000)
                continue
            }
            val known = currentTv
            if (known != null) {
                val vol = withContext(Dispatchers.IO) {
                    runCatching { TvController.getVolume(known.renderingUrl) }.getOrNull()
                }
                if (vol != null) {
                    val mute = withContext(Dispatchers.IO) {
                        runCatching { TvController.getMute(known.renderingUrl) }.getOrNull()
                    }
                    CastState.update {
                        it.copy(
                            tvStatus = TvStatus.FOUND, tvName = known.name, tvIp = known.ip,
                            volume = vol, muted = mute ?: it.muted
                        )
                    }
                    delay(20000)
                    continue
                } else {
                    currentTv = null
                }
            }
            val now = System.currentTimeMillis()
            val allowScan = now - lastFullScan > 60_000L
            if (allowScan) lastFullScan = now
            val tv = withContext(Dispatchers.IO) {
                runCatching { TvController.discover(ctx, 1500, allowScan = allowScan) }.getOrNull()
            }
            currentTv = tv
            if (tv != null) {
                fails = 0
                prefs.edit().putString("last_tv_ip", tv.ip).putString("last_tv_name", tv.name).apply()
                val vol = withContext(Dispatchers.IO) {
                    runCatching { TvController.getVolume(tv.renderingUrl) }.getOrNull()
                }
                val mute = withContext(Dispatchers.IO) {
                    runCatching { TvController.getMute(tv.renderingUrl) }.getOrNull()
                }
                CastState.update {
                    it.copy(
                        tvStatus = TvStatus.FOUND, tvName = tv.name, tvIp = tv.ip,
                        volume = vol, muted = mute ?: it.muted
                    )
                }
                delay(20000)
            } else {
                fails++
                CastState.update { it.copy(tvStatus = TvStatus.NOT_FOUND, volume = null) }
                val backoff = minOf(8000L * (1L shl (fails - 1).coerceAtMost(3)), 60000L)
                delay(backoff)
            }
        }
    }

    LaunchedEffect(Unit) {
        var lastScan = 0L
        while (true) {
            if (!resumed) {
                delay(1000)
                continue
            }
            val dev = pcDevice
            if (dev != null) {
                val info = withContext(Dispatchers.IO) {
                    runCatching { PcRemote.getState(dev) }.getOrNull()
                }
                if (info != null) {
                    pcInfo = info
                    delay(1200)
                    continue
                } else {
                    pcInfo = null
                    pcDevice = null
                }
            }
            val now = System.currentTimeMillis()
            if (now - lastScan >= 3500L) {
                lastScan = now
                val found = withContext(Dispatchers.IO) {
                    runCatching { PcRemote.discover(ctx, 1400) }.getOrNull()
                }
                if (found != null) {
                    pcDevice = found
                    val info = withContext(Dispatchers.IO) {
                        runCatching { PcRemote.getState(found) }.getOrNull()
                    }
                    if (info != null) pcInfo = info
                }
            }
            delay(1500)
        }
    }

    fun pcCommand(action: String, value: Any? = null) {
        val dev = pcDevice ?: return
        scope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching { PcRemote.command(dev, action, value) }.getOrNull()
            }
            if (info != null) pcInfo = info
        }
    }

    fun pasteFromClipboard() {
        val txt = readClipboard(ctx)
        if (txt.isBlank()) {
            Toast.makeText(ctx, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
        } else {
            link = txt
            localError = ""
            CastState.update { it.copy(error = "") }
        }
    }

    fun startCast(target: String) {
        val cleaned = target.trim()
        if (VkResolver.extractVideoId(cleaned) == null) {
            localError = "Это не похоже на ссылку на видео ВКонтакте. Скопируйте ссылку на видео и нажмите «Вставить»."
            return
        }
        localError = ""
        searchError = ""
        CastState.update {
            it.copy(
                link = cleaned, busy = true, playback = PlaybackStatus.PREPARING,
                error = "", info = "Готовлю видео…", title = "", position = "", duration = ""
            )
        }
        try {
            val i = Intent(ctx, CastService::class.java)
                .setAction(CastService.ACTION_PLAY)
                .putExtra(CastService.EXTRA_LINK, cleaned)
            ContextCompat.startForegroundService(ctx, i)
        } catch (e: Exception) {
            CastState.update {
                it.copy(
                    busy = false, playback = PlaybackStatus.IDLE,
                    error = "Не удалось запустить трансляцию: ${e.message ?: "ошибка"}"
                )
            }
        }
    }

    fun runSearch(autoStart: Boolean = false) {
        val q = query.trim()
        if (q.isBlank()) {
            searchError = "Введите название фильма."
            return
        }
        keyboard?.hide()
        searchBusy = true
        searchError = ""
        searchDone = false
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { VkSearch.search(q) }
            }
            searchBusy = false
            searchDone = true
            res.onSuccess { list ->
                results = list
                if (list.isEmpty()) {
                    searchError = "Ничего не найдено. Попробуйте написать название по-другому."
                } else if (autoStart) {
                    val pick = list.firstOrNull { it.durationSeconds >= 300 && it.width >= it.height }
                        ?: list.firstOrNull { it.width >= it.height }
                        ?: list.firstOrNull()
                    if (pick != null) startCast(pick.videoId)
                }
            }.onFailure { e ->
                results = emptyList()
                searchError = if (e is UserException) (e.message ?: "Ошибка поиска")
                else "Не удалось выполнить поиск: ${e.message ?: "ошибка"}"
            }
        }
    }

    fun sendAction(action: String) {
        try {
            ctx.startService(Intent(ctx, CastService::class.java).setAction(action))
        } catch (_: Exception) {
        }
    }

    fun sendSeek(seconds: Int) {
        try {
            ctx.startService(
                Intent(ctx, CastService::class.java)
                    .setAction(CastService.ACTION_SEEK)
                    .putExtra(CastService.EXTRA_SEEK_POS, seconds.coerceAtLeast(0))
            )
            val dur = TvController.timeToSeconds(CastState.state.value.duration)
            val t = if (dur > 2) seconds.coerceIn(0, dur - 2) else seconds.coerceAtLeast(0)
            val tStr = String.format("%d:%02d:%02d", t / 3600, (t % 3600) / 60, t % 60)
            CastState.update { it.copy(position = tStr) }
        } catch (_: Exception) {
        }
    }

    fun showPinFor(tv: TvDevice) {
        if (CastState.state.value.remoteBusy) return
        scope.launch {
            CastState.update { it.copy(remoteBusy = true, error = "") }
            withContext(Dispatchers.IO) { runCatching { SamsungRemote.showPinPage(tv.ip) } }
            CastState.update { it.copy(remoteBusy = false) }
            pinValue = ""
            pinError = ""
            pairingBusy = false
            showPinDialog = true
        }
    }

    fun requestPowerOff(tv: TvDevice, token: String) {
        scope.launch {
            CastState.update { it.copy(remoteBusy = true, error = "") }
            val res = withContext(Dispatchers.IO) {
                runCatching { SamsungRemote.sendKey(tv.ip, token, "KEY_POWEROFF") }
            }
            if (res.isSuccess) {
                if (CastState.state.value.playback != PlaybackStatus.IDLE) sendAction(CastService.ACTION_STOP)
                currentTv = null
                CastState.update {
                    it.copy(
                        remoteBusy = false, tvStatus = TvStatus.NOT_FOUND, volume = null,
                        playback = PlaybackStatus.IDLE, title = "", position = "", duration = "",
                        info = "Телевизор выключается…"
                    )
                }
            } else {
                prefs.edit().remove("samsung_token").apply()
                CastState.update { it.copy(remoteBusy = false) }
                showPinFor(tv)
            }
        }
    }

    fun confirmPairing(tv: TvDevice, pin: String) {
        pairingBusy = true
        pinError = ""
        scope.launch {
            val tokenRes = withContext(Dispatchers.IO) {
                runCatching { SamsungRemote.pair(tv.ip, pin) }
            }
            if (tokenRes.isSuccess) {
                val token = tokenRes.getOrThrow()
                prefs.edit().putString("samsung_token", token).apply()
                val offRes = withContext(Dispatchers.IO) {
                    runCatching { SamsungRemote.sendKey(tv.ip, token, "KEY_POWEROFF") }
                }
                if (offRes.isSuccess) {
                    if (CastState.state.value.playback != PlaybackStatus.IDLE) sendAction(CastService.ACTION_STOP)
                    currentTv = null
                    showPinDialog = false
                    pairingBusy = false
                    CastState.update {
                        it.copy(
                            tvStatus = TvStatus.NOT_FOUND, volume = null, playback = PlaybackStatus.IDLE,
                            title = "", position = "", duration = "", error = "", info = "Телевизор выключается…"
                        )
                    }
                } else {
                    pairingBusy = false
                    pinError = "Подключились, но выключить не удалось. Нажмите «Подключить» ещё раз."
                }
            } else {
                pairingBusy = false
                val e = tokenRes.exceptionOrNull()
                pinError = (e as? UserException)?.message ?: "Не удалось подключиться: ${e?.message ?: "ошибка"}"
            }
        }
    }

    fun powerAction() {
        if (CastState.state.value.remoteBusy) return
        if (IrRemote.hasEmitter(ctx)) {
            scope.launch {
                CastState.update { it.copy(remoteBusy = true, error = "", info = "") }
                val res = withContext(Dispatchers.IO) { runCatching { IrRemote.togglePower(ctx) } }
                if (res.isSuccess) {
                    CastState.update {
                        it.copy(remoteBusy = false, info = "ИК-сигнал отправлен. Направьте телефон на телевизор.")
                    }
                } else {
                    val e = res.exceptionOrNull()
                    CastState.update {
                        it.copy(
                            remoteBusy = false, info = "",
                            error = (e as? UserException)?.message
                                ?: "Не удалось отправить ИК-сигнал: ${e?.message ?: "ошибка"}"
                        )
                    }
                }
            }
            return
        }
        // Fallback for phones without an IR emitter: Samsung Wi-Fi remote / Wake-on-LAN
        val tv = currentTv
        if (tv != null) {
            val token = prefs.getString("samsung_token", "") ?: ""
            if (token.isBlank()) showPinFor(tv) else requestPowerOff(tv, token)
        } else {
            val ip = prefs.getString("last_tv_ip", "") ?: ""
            val mac = SamsungRemote.findMac(ip, ctx)
            scope.launch {
                CastState.update { it.copy(remoteBusy = true, error = "", info = "Отправляю сигнал включения…") }
                withContext(Dispatchers.IO) { runCatching { SamsungRemote.wakeOnLan(ip, mac) } }
                delay(1200)
                CastState.update {
                    it.copy(
                        remoteBusy = false,
                        info = "Сигнал включения отправлен. Если телевизор не включился — включите его пультом."
                    )
                }
            }
        }
    }

    fun changeVolume(v: Int) {
        val tv = currentTv
        if (tv == null || tv.renderingUrl.isBlank()) {
            CastState.update { it.copy(error = "Телевизор не найден — громкость недоступна.") }
            return
        }
        val nv = v.coerceIn(0, 100)
        CastState.update { it.copy(volume = nv, error = "") }
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching { TvController.setVolume(tv.renderingUrl, nv) }.exceptionOrNull()
            }
            if (err != null) CastState.update { it.copy(error = "Не удалось изменить громкость.") }
        }
    }

    fun toggleMute() {
        val tv = currentTv
        if (tv == null || tv.renderingUrl.isBlank()) {
            CastState.update { it.copy(error = "Телевизор не найден — звук недоступен.") }
            return
        }
        val nm = !CastState.state.value.muted
        CastState.update { it.copy(muted = nm, error = "") }
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching { TvController.setMute(tv.renderingUrl, nm) }.exceptionOrNull()
            }
            if (err != null) CastState.update { it.copy(error = "Не удалось переключить звук.") }
        }
    }

    fun resumeLast() {
        val st = CastState.state.value
        if (!st.serviceRunning) {
            val lastId = prefs.getString("last_video_id", "") ?: ""
            if (lastId.isNotBlank()) startCast(lastId)
            else CastState.update { it.copy(error = "Нет последнего фильма для продолжения.") }
        } else {
            sendAction(CastService.ACTION_RESUME)
        }
    }

    fun handleVoiceText(raw: String) {
        voiceError = ""
        val t = raw.lowercase().replace('ё', 'е')
            .replace(Regex("[^а-яa-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (t.isBlank()) {
            voiceError = "Ничего не расслышал. Попробуйте ещё раз."
            speak("Не расслышал")
            return
        }
        val st = CastState.state.value
        val num = Regex("(\\d{1,3})").find(t)?.groupValues?.get(1)?.toIntOrNull()
        when {
            t.contains("выключи телевизор") || t.contains("выключи тв") ||
                t.contains("включи телевизор") || t.contains("включи тв") -> {
                powerAction()
                speak("Переключаю телевизор")
                return
            }
            t.contains("выключи звук") || t.contains("без звука") || t.contains("заглуши") ||
                (t.contains("выключи") && t.contains("звук")) -> {
                if (!st.muted) toggleMute()
                speak("Звук выключен")
                return
            }
            t.contains("включи звук") || t.contains("верни звук") || t.contains("со звуком") -> {
                if (st.muted) toggleMute()
                speak("Звук включен")
                return
            }
            t.contains("громче") || t.contains("прибавь звук") || t.contains("сделай громче") -> {
                val step = num ?: 5
                changeVolume((st.volume ?: 20) + step)
                speak("Громче")
                return
            }
            t.contains("тише") || t.contains("убавь звук") || t.contains("сделай тише") -> {
                val step = num ?: 5
                changeVolume((st.volume ?: 20) - step)
                speak("Тише")
                return
            }
            (t.contains("громкость") || t.startsWith("звук")) && num != null -> {
                changeVolume(num)
                speak("Громкость $num")
                return
            }
            t.contains("то же самое") || t.contains("продолжи фильм") || t.contains("включи последний") || t.contains("последний фильм") -> {
                resumeLast()
                speak("Продолжаю")
                return
            }
            t == "пауза" || t.contains("на паузу") -> {
                if (st.playback == PlaybackStatus.PLAYING) sendAction(CastService.ACTION_PAUSE)
                speak("Пауза")
                return
            }
            t == "продолжи" || t == "продолжить" || t.contains("возобнови") -> {
                if (st.playback == PlaybackStatus.PAUSED || st.playback == PlaybackStatus.STOPPED) resumeLast()
                speak("Продолжаю")
                return
            }
            t == "стоп" || t == "останови" || t == "остановить" || t.contains("останови показ") -> {
                sendAction(CastService.ACTION_STOP)
                speak("Остановлено")
                return
            }
        }
        var title = t
        for (p in listOf("включи", "включить", "поставь", "поставить", "найди", "найти",
            "покажи", "показать", "запусти", "запустить", "вруби", "врубить")) {
            if (title.startsWith("$p ")) { title = title.removePrefix("$p ").trim(); break }
        }
        if (title.startsWith("пожалуйста ")) title = title.removePrefix("пожалуйста ").trim()
        if (title.startsWith("фильм ")) title = title.removePrefix("фильм ").trim()
        if (title.startsWith("кино ")) title = title.removePrefix("кино ").trim()
        for (suf in listOf(" на телевизоре", " на тв", " на телике", " пожалуйста")) {
            if (title.endsWith(suf)) title = title.removeSuffix(suf).trim()
        }
        if (title.isBlank()) {
            voiceError = "Не понял название фильма. Скажите, например: «Включи Социальную сеть»."
            speak("Не понял название фильма")
            return
        }
        // простая нормализация винительного падежа прилагательных: «социальную сеть» -> «социальная сеть»
        title = title.split(" ").joinToString(" ") { w ->
            when {
                w.endsWith("ую") && w.length > 4 -> w.dropLast(2) + "ая"
                w.endsWith("юю") && w.length > 4 -> w.dropLast(2) + "яя"
                else -> w
            }
        }
        query = title
        searchError = ""
        CastState.update { it.copy(error = "") }
        speak("Ищу $title")
        runSearch(autoStart = true)
    }

    fun startVoice() {
        if (voiceLoading || voiceListening) {
            voiceRef.value?.stop()
            voiceListening = false
            voiceLoading = false
            voiceHint = ""
            return
        }
        voiceError = ""
        voiceHint = ""
        voiceLoading = true
        val engine = voiceRef.value ?: VoiceInput(ctx).also { voiceRef.value = it }
        engine.start(
            onStarted = {
                voiceLoading = false
                voiceListening = true
                voiceHint = "Слушаю…"
            },
            onPartial = { p -> voiceHint = "Слушаю: $p" },
            onResult = { text ->
                voiceLoading = false
                voiceListening = false
                voiceHint = ""
                handleVoiceText(text)
            },
            onError = { msg ->
                voiceLoading = false
                voiceListening = false
                voiceHint = ""
                voiceError = msg
            }
        )
    }

    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startVoice() else voiceError = "Нужно разрешение на микрофон."
    }

    val active = state.playback == PlaybackStatus.PLAYING ||
        state.playback == PlaybackStatus.PAUSED ||
        state.playback == PlaybackStatus.STOPPED
    val error = searchError.ifBlank { state.error.ifBlank { localError.ifBlank { voiceError } } }

    Box(modifier = Modifier.fillMaxSize()) {
        LimpaqBackground(modifier = Modifier.fillMaxSize())
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TvStatusCard(state, onRetry = {
                scope.launch {
                    CastState.update { it.copy(tvStatus = TvStatus.SEARCHING, info = "Ищу телевизор…") }
                    val tv = withContext(Dispatchers.IO) { runCatching { TvController.discover(ctx, 2500, allowScan = true) }.getOrNull() }
                    currentTv = tv
                    if (tv != null) {
                        prefs.edit().putString("last_tv_ip", tv.ip).putString("last_tv_name", tv.name).apply()
                        val vol = withContext(Dispatchers.IO) { runCatching { TvController.getVolume(tv.renderingUrl) }.getOrNull() }
                        val mute = withContext(Dispatchers.IO) { runCatching { TvController.getMute(tv.renderingUrl) }.getOrNull() }
                        CastState.update { it.copy(tvStatus = TvStatus.FOUND, tvName = tv.name, tvIp = tv.ip, volume = vol, muted = mute ?: it.muted, info = "") }
                    } else {
                        CastState.update { it.copy(tvStatus = TvStatus.NOT_FOUND, volume = null, info = "") }
                    }
                }
            })

            RemoteCard(
                state = state,
                hasIr = hasIr,
                themeLabel = when (themeMode) { "light" -> "Тема: светлая"; "dark" -> "Тема: тёмная"; else -> "Тема: авто" },
                onThemeClick = {
                    val next = when (themeMode) { "system" -> "light"; "light" -> "dark"; else -> "system" }
                    applyTheme(next)
                },
                onDiagnostics = {
                    val pkg = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
                    val tvInfo = currentTv?.let { "${it.name} (${it.ip})" } ?: "не найден"
                    diagText = buildString {
                        appendLine("Tasqua $pkg")
                        appendLine("ТВ: $tvInfo")
                        appendLine("Состояние: ${CastState.state.value.playback}, ${CastState.state.value.position}/${CastState.state.value.duration}")
                        appendLine("Громкость: ${CastState.state.value.volume}, mute=${CastState.state.value.muted}")
                        appendLine("Последнее: ${prefs.getString("last_title", "")} (${prefs.getString("last_video_id", "")}) @ ${prefs.getString("last_pos", "")}")
                        appendLine("— Журнал —")
                        append(Diagnostics.dump())
                    }
                    showDiagnostics = true
                },
                onPower = { powerAction() },
                onMute = { toggleMute() },
                onVolumeSet = { v -> changeVolume(v) }
            )

            if (state.busy && state.info.isNotBlank()) {
                Text(
                    state.info,
                    color = TextMuted,
                    fontSize = 15.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (active) {
                PlaybackCard(
                    state = state,
                    isFavorite = favCurrent,
                    onToggleFavorite = {
                        val id = prefs.getString("last_video_id", "") ?: ""
                        if (id.isNotBlank()) {
                            val nowFav = HistoryStore.toggleFavorite(ctx, id, CastState.state.value.title)
                            favCurrent = nowFav
                            favorites = HistoryStore.loadFavorites(ctx)
                            speak(if (nowFav) "Добавлено в избранное" else "Удалено из избранного")
                        }
                    },
                    onPause = { sendAction(CastService.ACTION_PAUSE) },
                    onResume = { resumeLast() },
                    onStop = { sendAction(CastService.ACTION_STOP) },
                    onSeek = { seconds -> sendSeek(seconds) }
                )
            }

            val pc = pcInfo
            if (pc != null && pc.title.isNotBlank() &&
                (pc.state == "PLAYING" || pc.state == "PAUSED_PLAYBACK" || pc.state == "TRANSITIONING")
            ) {
                PcPlaybackCard(
                    info = pc,
                    onTogglePause = { pcCommand("toggle_pause") },
                    onSeek = { seconds -> pcCommand("seek", seconds) },
                    onStop = { pcCommand("stop") }
                )
            }

            if (true) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = CardBg),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Название фильма", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = TextDark)
                        OutlinedTextField(
                            value = query,
                            onValueChange = {
                                query = it
                                searchError = ""
                                voiceError = ""
                                if (state.error.isNotBlank()) CastState.update { s -> s.copy(error = "") }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("Например: Социальная сеть", color = TextMuted, fontSize = 16.sp) },
                            textStyle = TextStyle(fontSize = 16.sp, color = TextDark),
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { runSearch() }),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Primary,
                                unfocusedBorderColor = BorderColor,
                                focusedContainerColor = FieldBg,
                                unfocusedContainerColor = FieldBg
                            )
                        )
                        val canSearch = !searchBusy && !state.busy
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(60.dp)
                                    .alpha(if (canSearch) 1f else 0.6f)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(
                                        Brush.horizontalGradient(
                                            listOf(Color(0xFF1F5EFF), Color(0xFF6B4BFF))
                                        )
                                    )
                                    .clickable(enabled = canSearch) { runSearch() },
                                contentAlignment = Alignment.Center
                            ) {
                                if (searchBusy) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp, modifier = Modifier.size(22.dp))
                                        Spacer(Modifier.width(12.dp))
                                        Text("Ищу…", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                    }
                                } else {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Canvas(modifier = Modifier.size(21.dp)) {
                                            val sw = 2.4.dp.toPx()
                                            drawCircle(
                                                color = Color.White,
                                                radius = size.minDimension * 0.31f,
                                                center = Offset(size.width * 0.43f, size.height * 0.43f),
                                                style = Stroke(width = sw)
                                            )
                                            drawLine(
                                                color = Color.White,
                                                start = Offset(size.width * 0.66f, size.height * 0.66f),
                                                end = Offset(size.width * 0.88f, size.height * 0.88f),
                                                strokeWidth = sw,
                                                cap = StrokeCap.Round
                                            )
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Text("Найти фильм", fontSize = 19.sp, fontWeight = FontWeight.ExtraBold, color = Color.White, maxLines = 1)
                                    }
                                }
                            }
                            val micBusy = voiceLoading || voiceListening
                            Box(
                                modifier = Modifier
                                    .size(60.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .then(
                                        if (voiceListening) Modifier.background(Color(0xFFE04545))
                                        else Modifier.background(Brush.horizontalGradient(listOf(Color(0xFF00A88F), Color(0xFF0077C8))))
                                    )
                                    .clickable(enabled = !searchBusy && !state.busy) {
                                        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                                            PackageManager.PERMISSION_GRANTED
                                        ) startVoice()
                                        else micPerm.launch(Manifest.permission.RECORD_AUDIO)
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                if (voiceLoading) {
                                    CircularProgressIndicator(color = Color.White, strokeWidth = 2.5.dp, modifier = Modifier.size(22.dp))
                                } else {
                                    Canvas(modifier = Modifier.size(26.dp)) {
                                        val w = size.width
                                        val h = size.height
                                        val sw = 2.4.dp.toPx()
                                        // microphone body
                                        drawRoundRect(
                                            color = Color.White,
                                            topLeft = Offset(w * 0.36f, h * 0.08f),
                                            size = androidx.compose.ui.geometry.Size(w * 0.28f, h * 0.48f),
                                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.14f),
                                            style = Stroke(width = sw)
                                        )
                                        // arc
                                        drawArc(
                                            color = Color.White,
                                            startAngle = 0f,
                                            sweepAngle = 180f,
                                            useCenter = false,
                                            topLeft = Offset(w * 0.24f, h * 0.26f),
                                            size = androidx.compose.ui.geometry.Size(w * 0.52f, h * 0.48f),
                                            style = Stroke(width = sw, cap = StrokeCap.Round)
                                        )
                                        // stand
                                        drawLine(Color.White, Offset(w * 0.5f, h * 0.74f), Offset(w * 0.5f, h * 0.92f), strokeWidth = sw, cap = StrokeCap.Round)
                                        drawLine(Color.White, Offset(w * 0.36f, h * 0.92f), Offset(w * 0.64f, h * 0.92f), strokeWidth = sw, cap = StrokeCap.Round)
                                    }
                                }
                            }
                        }
                        if (voiceLoading || voiceListening || voiceHint.isNotBlank()) {
                            Text(
                                if (voiceLoading) "Загружаю голосовой ввод…"
                                else if (voiceListening) (voiceHint.ifBlank { "Слушаю…" })
                                else voiceHint,
                                fontSize = 14.sp, color = if (voiceListening) Primary else TextMuted,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                if (recent.isNotEmpty() || favorites.isNotEmpty()) {
                    if (recent.isNotEmpty()) {
                        Text("Недавние", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = TextMuted)
                        recent.take(4).forEach { item ->
                            HistoryRow(item.title) { startCast(item.id) }
                        }
                    }
                    if (favorites.isNotEmpty()) {
                        Text("Избранное", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = TextMuted)
                        favorites.take(4).forEach { item ->
                            HistoryRow("★ " + item.title) { startCast(item.id) }
                        }
                    }
                }

                if (error.isNotBlank()) {
                    ErrorBox(error)
                }

                if (results.isNotEmpty() && !searchBusy) {
                    Text(
                        "Найдено: ${results.size}. Нажмите на фильм, чтобы включить его на телевизоре.",
                        color = TextMuted, fontSize = 14.sp, lineHeight = 19.sp
                    )
                    results.take(16).forEach { r ->
                        SearchResultCard(result = r, enabled = !state.busy) {
                            startCast(r.videoId)
                        }
                    }
                } else if (searchDone && results.isEmpty() && searchError.isBlank()) {
                    ErrorBox("Ничего не найдено. Попробуйте изменить название.")
                }
            }

            if (!state.busy && state.info.isNotBlank() && state.playback == PlaybackStatus.IDLE) {
                Text(
                    state.info,
                    color = TextMuted,
                    fontSize = 15.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(20.dp))
        }
    }

    if (showPinDialog) {
        val tv = currentTv
        AlertDialog(
            onDismissRequest = {
                if (!pairingBusy) {
                    showPinDialog = false
                    tv?.let { t ->
                        scope.launch { withContext(Dispatchers.IO) { runCatching { SamsungRemote.closePinPage(t.ip) } } }
                    }
                }
            },
            title = { Text("Подключение к телевизору", fontSize = 20.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "На экране телевизора показан PIN из 4 цифр. Введите его здесь — это нужно один раз для кнопки питания.",
                        fontSize = 15.sp, lineHeight = 21.sp
                    )
                    OutlinedTextField(
                        value = pinValue,
                        onValueChange = { pinValue = it.filter { c -> c.isDigit() }.take(4); pinError = "" },
                        singleLine = true,
                        label = { Text("PIN") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (pinError.isNotBlank()) {
                        Text(pinError, color = Err, fontSize = 14.sp, lineHeight = 19.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { if (tv != null && pinValue.length == 4) confirmPairing(tv, pinValue) },
                    enabled = tv != null && pinValue.length == 4 && !pairingBusy
                ) {
                    Text(if (pairingBusy) "Подключаю…" else "Подключить", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        if (!pairingBusy) {
                            showPinDialog = false
                            tv?.let { t ->
                                scope.launch { withContext(Dispatchers.IO) { runCatching { SamsungRemote.closePinPage(t.ip) } } }
                            }
                        }
                    },
                    enabled = !pairingBusy
                ) {
                    Text("Отмена", fontSize = 16.sp)
                }
            }
        )
    }

    if (showOnboarding) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Добро пожаловать в Tasqua", fontSize = 20.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("1. Подключите телефон и телевизор к одной Wi-Fi сети (или к хотспоту телефона).", fontSize = 15.sp, lineHeight = 21.sp)
                    Text("2. Введите название фильма или нажмите кнопку с микрофоном и скажите: «Включи Социальная сеть».", fontSize = 15.sp, lineHeight = 21.sp)
                    Text("3. Приложение само найдёт фильм и включит его на телевизоре. Громкость и питание — в пульте сверху.", fontSize = 15.sp, lineHeight = 21.sp)
                    Text("Если на телевизоре появится окно подтверждения — нажмите ОК на пульте (или приложение отправит ИК-сигнал, если в телефоне есть ИК-передатчик).", fontSize = 14.sp, lineHeight = 20.sp, color = TextMuted)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    prefs.edit().putBoolean("onboarding_done", true).apply()
                    showOnboarding = false
                }) { Text("Понятно", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
            }
        )
    }

    if (showDiagnostics) {
        AlertDialog(
            onDismissRequest = { showDiagnostics = false },
            title = { Text("Диагностика", fontSize = 20.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(diagText, fontSize = 12.5.sp, lineHeight = 17.sp, color = TextDark)
            },
            confirmButton = {
                TextButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Tasqua diagnostics", diagText))
                    Toast.makeText(ctx, "Скопировано", Toast.LENGTH_SHORT).show()
                }) { Text("Скопировать", fontSize = 16.sp) }
            },
            dismissButton = {
                TextButton(onClick = { showDiagnostics = false }) { Text("Закрыть", fontSize = 16.sp) }
            }
        )
    }
}

@Composable
private fun HistoryRow(title: String, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("▶", fontSize = 13.sp, color = Primary)
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = TextDark, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RemoteCard(
    state: CastUiState,
    hasIr: Boolean,
    themeLabel: String,
    onThemeClick: () -> Unit,
    onDiagnostics: () -> Unit,
    onPower: () -> Unit,
    onMute: () -> Unit,
    onVolumeSet: (Int) -> Unit
) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val vol = state.volume
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Пульт телевизора", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = TextDark, modifier = Modifier.weight(1f))
                TextButton(onClick = onThemeClick, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text(themeLabel, fontSize = 12.sp, color = Primary, maxLines = 1)
                }
                TextButton(onClick = onDiagnostics, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text("Диагностика", fontSize = 12.sp, color = TextMuted, maxLines = 1)
                }
            }
            Text(
                if (hasIr) "Питание — по ИК (направьте телефон на ТВ), громкость — по Wi-Fi."
                else "ИК нет — питание по Wi-Fi (выключение с PIN, включение по Wake-on-LAN).",
                fontSize = 13.sp, lineHeight = 18.sp, color = TextMuted
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val tvFound = state.tvStatus == TvStatus.FOUND ||
                    state.playback == PlaybackStatus.PLAYING || state.playback == PlaybackStatus.PAUSED
                Button(
                    onClick = onPower,
                    enabled = !state.remoteBusy,
                    modifier = Modifier.weight(1f).height(56.dp),
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2B3445),
                        contentColor = Color.White,
                        disabledContainerColor = Color(0xFF8A94A6),
                        disabledContentColor = Color.White
                    )
                ) {
                    Text(
                        if (state.remoteBusy) "Подождите…" else if (hasIr) "Вкл / Выкл"
                        else if (tvFound) "Выключить ТВ" else "Включить ТВ",
                        fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false
                    )
                }
                OutlinedButton(
                    onClick = onMute,
                    enabled = vol != null,
                    modifier = Modifier.weight(1f).height(56.dp),
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) {
                    Text(
                        if (state.muted) "Включить звук" else "Без звука",
                        fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = TextDark, maxLines = 1
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Громкость",
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = TextMuted,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    if (state.muted) "выкл" else (vol?.toString() ?: "--"),
                    fontSize = 19.sp, fontWeight = FontWeight.Bold, color = TextDark
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { if (vol != null) onVolumeSet(vol - 1) },
                    enabled = vol != null,
                    modifier = Modifier.width(52.dp).height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text("−", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextDark)
                }
                if (vol != null) {
                    Slider(
                        value = dragging ?: vol.toFloat(),
                        onValueChange = { dragging = it },
                        onValueChangeFinished = {
                            val target = (dragging ?: vol.toFloat()).roundToInt()
                            dragging = null
                            onVolumeSet(target)
                        },
                        valueRange = 0f..100f,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = Primary,
                            activeTrackColor = Primary,
                            inactiveTrackColor = PrimarySoft
                        )
                    )
                } else {
                    Box(
                        modifier = Modifier.weight(1f).height(48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Телевизор не найден", fontSize = 13.sp, color = TextMuted)
                    }
                }
                OutlinedButton(
                    onClick = { if (vol != null) onVolumeSet(vol + 1) },
                    enabled = vol != null,
                    modifier = Modifier.width(52.dp).height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text("+", fontSize = 23.sp, fontWeight = FontWeight.Bold, color = TextDark)
                }
            }
        }
    }
}

@Composable
private fun ModeButton(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    if (selected) {
        Button(
            onClick = onClick,
            modifier = modifier.height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Primary, contentColor = Color.White),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)
        ) {
            Text(text, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            modifier = modifier.height(50.dp),
            shape = RoundedCornerShape(14.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)
        ) {
            Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = TextDark, maxLines = 1)
        }
    }
}

@Composable
private fun ErrorBox(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = ErrorBg)
    ) {
        Text(
            text,
            color = Err,
            fontSize = 16.sp,
            lineHeight = 22.sp,
            modifier = Modifier.padding(14.dp)
        )
    }
}

@Composable
private fun NetworkThumb(url: String) {
    val ctx = LocalContext.current
    var bmp by remember(url) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url) {
        if (url.isNotBlank()) {
            bmp = withContext(Dispatchers.IO) {
                runCatching { ThumbCache.load(ctx, url) }.getOrNull()
            }
        }
    }
    Box(
        modifier = Modifier
            .width(112.dp)
            .height(70.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF1B2438)),
        contentAlignment = Alignment.Center
    ) {
        val b = bmp
        if (b != null) {
            Image(
                bitmap = b.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text("▶", color = Color.White, fontSize = 22.sp)
        }
    }
}

@Composable
private fun SearchResultCard(result: VkSearchResult, enabled: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NetworkThumb(result.thumbUrl)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    result.title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextDark,
                    lineHeight = 21.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val meta = buildList {
                    val t = formatTime(result.durationSeconds)
                    if (t.isNotBlank()) add(t)
                    if (result.quality.isNotBlank()) add(result.quality)
                }.joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(meta, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = Primary)
                }
                if (result.owner.isNotBlank()) {
                    Text(
                        result.owner,
                        fontSize = 13.sp,
                        color = TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun LimpaqBackground(modifier: Modifier = Modifier) {
    val dark = darkPalette
    val base = if (dark) Color(0xFF0B0614) else Color(0xFFF7F8FC)
    val blobs = if (dark) listOf(
        Triple(Color(0xFF7B61FF), Offset(0.22f, 0.18f), 0.90f),
        Triple(Color(0xFF4285F4), Offset(0.82f, 0.30f), 0.78f),
        Triple(Color(0xFF00C6FF), Offset(0.25f, 0.72f), 0.70f),
        Triple(Color(0xFFD96570), Offset(0.85f, 0.82f), 0.62f)
    ) else listOf(
        Triple(Color(0xFF7B61FF), Offset(0.20f, 0.16f), 0.85f),
        Triple(Color(0xFF4285F4), Offset(0.84f, 0.28f), 0.75f),
        Triple(Color(0xFF00C6FF), Offset(0.22f, 0.74f), 0.65f),
        Triple(Color(0xFFAFC3FF), Offset(0.85f, 0.84f), 0.72f)
    )
    Canvas(modifier) {
        drawRect(base)
        blobs.forEach { (color, rel, rad) ->
            val center = Offset(size.width * rel.x, size.height * rel.y)
            val radius = size.minDimension * rad
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        color.copy(alpha = if (dark) 0.42f else 0.22f),
                        color.copy(alpha = if (dark) 0.16f else 0.08f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = radius
                ),
                radius = radius,
                center = center
            )
        }
    }
}

@Composable
private fun TvStatusCard(state: CastUiState, onRetry: () -> Unit) {
    val found = state.tvStatus == TvStatus.FOUND ||
        state.playback == PlaybackStatus.PLAYING || state.playback == PlaybackStatus.PAUSED
    val dot: Color
    val title: String
    val sub: String
    when {
        found -> {
            dot = Success
            title = "ТВ: ${state.tvName.replace("[TV]", "").replace("Samsung", "Samsung").trim().ifBlank { "найден" }}"
            sub = "подключён по Wi-Fi"
        }
        state.tvStatus == TvStatus.SEARCHING || state.busy -> {
            dot = Warn
            title = "Ищу телевизор…"
            sub = "телефон и ТВ должны быть на одном Wi-Fi"
        }
        else -> {
            dot = Err
            title = "ТВ не найден"
            sub = "проверьте Wi-Fi на телевизоре"
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.size(11.dp)) {
                Surface(modifier = Modifier.fillMaxSize(), shape = CircleShape, color = dot) {}
            }
            Spacer(Modifier.width(9.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = TextDark,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    sub, fontSize = 12.sp, color = TextMuted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            if (!found) {
                TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                    Text("Найти", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Primary)
                }
            }
        }
    }
}

@Composable
private fun PlaybackCard(
    state: CastUiState,
    isFavorite: Boolean,
    onToggleFavorite: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onSeek: (Int) -> Unit
) {
    var seekDrag by remember { mutableStateOf<Float?>(null) }
    val posSec = TvController.timeToSeconds(state.position)
    val durSec = TvController.timeToSeconds(state.duration)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    state.title.ifBlank { "Видео" },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextDark,
                    lineHeight = 22.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onToggleFavorite, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Text(if (isFavorite) "★" else "☆", fontSize = 23.sp, color = if (isFavorite) Warn else TextMuted)
                }
            }
            val statusText: String
            val statusColor: Color
            when (state.playback) {
                PlaybackStatus.PLAYING -> {
                    statusText = "Идёт показ на телевизоре"
                    statusColor = Success
                }
                PlaybackStatus.PAUSED -> {
                    statusText = "Пауза"
                    statusColor = Warn
                }
                else -> {
                    statusText = "Нажмите «Продолжить», чтобы смотреть дальше"
                    statusColor = Warn
                }
            }
            if (state.reconnecting) {
                Text(state.info.ifBlank { "Связь пропала — переподключаюсь…" }, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Warn)
            } else {
                Text(statusText, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = statusColor)
            }
            if (state.position.isNotBlank() && state.position != "?") {
                val shownSec = (seekDrag ?: posSec.toFloat()).roundToInt()
                val shownStr = String.format("%d:%02d:%02d", shownSec / 3600, (shownSec % 3600) / 60, shownSec % 60)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (state.duration.isNotBlank() && state.duration != "?") "$shownStr / ${state.duration}"
                        else shownStr,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextDark,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { onSeek((posSec - 10).coerceAtLeast(0)) },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                    ) { Text("−10 с", fontSize = 13.sp, color = Primary, maxLines = 1) }
                    TextButton(
                        onClick = { onSeek(if (durSec > 2) (posSec + 10).coerceAtMost(durSec - 2) else posSec + 10) },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                    ) { Text("+10 с", fontSize = 13.sp, color = Primary, maxLines = 1) }
                }
                if (durSec > 2) {
                    Slider(
                        value = (seekDrag ?: posSec.toFloat()).coerceIn(0f, durSec.toFloat()),
                        onValueChange = { seekDrag = it },
                        onValueChangeFinished = {
                            val target = (seekDrag ?: posSec.toFloat()).roundToInt()
                            seekDrag = null
                            onSeek(target)
                        },
                        valueRange = 0f..durSec.toFloat(),
                        modifier = Modifier.fillMaxWidth().height(30.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = Primary,
                            activeTrackColor = Primary,
                            inactiveTrackColor = PrimarySoft
                        )
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.playback == PlaybackStatus.PLAYING) {
                    Button(
                        onClick = onPause,
                        modifier = Modifier.weight(1f).height(54.dp),
                        shape = RoundedCornerShape(15.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Primary, contentColor = Color.White)
                    ) {
                        Text("Пауза", fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                } else {
                    Button(
                        onClick = onResume,
                        modifier = Modifier.weight(1f).height(54.dp),
                        shape = RoundedCornerShape(15.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Primary, contentColor = Color.White)
                    ) {
                        Text("Продолжить", fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
                OutlinedButton(
                    onClick = onStop,
                    modifier = Modifier.weight(1f).height(54.dp),
                    shape = RoundedCornerShape(15.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) {
                    Text("Остановить", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Err, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun PcPlaybackCard(
    info: PcRemoteInfo,
    onTogglePause: () -> Unit,
    onSeek: (Int) -> Unit,
    onStop: () -> Unit
) {
    var seekDrag by remember { mutableStateOf<Float?>(null) }
    val posSec = info.positionSec
    val durSec = info.duration
    val playing = info.state == "PLAYING"
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Tasqua PC",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = Primary,
                    modifier = Modifier.weight(1f)
                )
                if (info.tvName.isNotBlank()) {
                    Text(info.tvName, fontSize = 12.sp, color = TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(
                info.title,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = TextDark,
                lineHeight = 22.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            val statusText = when (info.state) {
                "PLAYING" -> "Идёт показ с компьютера"
                "PAUSED_PLAYBACK" -> "Пауза"
                "TRANSITIONING" -> "Загрузка…"
                else -> info.state
            }
            Text(
                statusText,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (playing) Success else Warn
            )
            val trackLine = buildString {
                if (info.audioLabel.isNotBlank()) append("Озвучка: ").append(info.audioLabel)
                if (info.subtitleIndex > 0 && info.subtitleLabel.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append("Субтитры: ").append(info.subtitleLabel)
                } else if (isNotEmpty()) {
                    append(" · без субтитров")
                }
            }
            if (trackLine.isNotBlank()) {
                Text(trackLine, fontSize = 12.5.sp, color = TextMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val shownSec = (seekDrag ?: posSec.toFloat()).roundToInt().coerceAtLeast(0)
            val shownStr = String.format(Locale.US, "%d:%02d:%02d", shownSec / 3600, (shownSec % 3600) / 60, shownSec % 60)
            val durStr = String.format(Locale.US, "%d:%02d:%02d", durSec / 3600, (durSec % 3600) / 60, durSec % 60)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (durSec > 0) "$shownStr / $durStr" else shownStr,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextDark,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { onSeek((posSec - 10).coerceAtLeast(0)) },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                ) { Text("−10 с", fontSize = 13.sp, color = Primary, maxLines = 1) }
                TextButton(
                    onClick = { onSeek((posSec + 10).coerceAtMost(maxOf(0, durSec - 2))) },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                ) { Text("+10 с", fontSize = 13.sp, color = Primary, maxLines = 1) }
            }
            if (durSec > 2) {
                Slider(
                    value = (seekDrag ?: posSec.toFloat()).coerceIn(0f, durSec.toFloat()),
                    onValueChange = { seekDrag = it },
                    onValueChangeFinished = {
                        val target = (seekDrag ?: posSec.toFloat()).roundToInt()
                        seekDrag = null
                        onSeek(target)
                    },
                    valueRange = 0f..durSec.toFloat(),
                    modifier = Modifier.fillMaxWidth().height(30.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = Primary,
                        activeTrackColor = Primary,
                        inactiveTrackColor = PrimarySoft
                    )
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onTogglePause,
                    modifier = Modifier.weight(1f).height(52.dp),
                    shape = RoundedCornerShape(15.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Primary, contentColor = Color.White)
                ) {
                    Text(if (playing) "Пауза" else "Продолжить", fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
                OutlinedButton(
                    onClick = onStop,
                    modifier = Modifier.height(52.dp),
                    shape = RoundedCornerShape(15.dp),
                    contentPadding = PaddingValues(horizontal = 18.dp)
                ) {
                    Text("Стоп", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Err, maxLines = 1)
                }
            }
        }
    }
}
