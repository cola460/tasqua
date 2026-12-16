package ru.family.videonatv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class CastService : Service() {
    companion object {
        const val ACTION_PLAY = "ru.family.videonatv.PLAY"
        const val ACTION_PAUSE = "ru.family.videonatv.PAUSE"
        const val ACTION_RESUME = "ru.family.videonatv.RESUME"
        const val ACTION_STOP = "ru.family.videonatv.STOP"
        const val ACTION_SEEK = "ru.family.videonatv.SEEK"
        const val EXTRA_LINK = "link"
        const val EXTRA_SEEK_POS = "seek_pos"

        private const val CHANNEL_ID = "cast_playback"
        private const val NOTIF_ID = 1001
        private const val PROXY_PORT = 8765
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var proxy: ProxyServer? = null
    private var currentTv: TvDevice? = null
    private var currentRemote: RemoteVideo? = null
    private var currentUri: String? = null
    private var totalSize: Long = 0L
    private var currentVideoId: String? = null
    @Volatile private var idleSinceMs: Long = 0L
    @Volatile private var pausedSinceMs: Long = 0L
    @Volatile private var lastSaveAt: Long = 0L
    @Volatile private var userPauseAtMs: Long = 0L
    private var currentPath: String = "/video.mp4"
    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2000, TimeUnit.MILLISECONDS)
            .readTimeout(2000, TimeUnit.MILLISECONDS)
            .callTimeout(3000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
    private var monitorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        when (action) {
            ACTION_PLAY -> {
                val link = intent.getStringExtra(EXTRA_LINK)?.trim().orEmpty()
                ensureForeground("Готовлю видео…")
                if (link.isBlank()) {
                    CastState.update {
                        it.copy(busy = false, playback = PlaybackStatus.IDLE, serviceRunning = false,
                            error = "Вставьте ссылку на видео ВКонтакте.")
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                scope.launch { mutex.withLock { handlePlay(link) } }
            }
            ACTION_PAUSE -> scope.launch { mutex.withLock { handlePause() } }
            ACTION_RESUME -> scope.launch { mutex.withLock { handleResume() } }
            ACTION_STOP -> scope.launch { mutex.withLock { handleStop() } }
            ACTION_SEEK -> {
                val pos = intent.getIntExtra(EXTRA_SEEK_POS, 0)
                scope.launch { mutex.withLock { handleSeek(pos) } }
            }
        }
        return START_NOT_STICKY
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "Показ на телевизоре", NotificationManager.IMPORTANCE_LOW)
        ch.description = "Уведомление о трансляции видео на телевизор"
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun servicePending(action: String, req: Int): PendingIntent {
        val i = Intent(this, CastService::class.java).setAction(action)
        return PendingIntent.getService(
            this, req, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(
        text: String,
        playing: Boolean = false,
        paused: Boolean = false,
        stopped: Boolean = false
    ): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tv)
            .setContentTitle("Tasqua")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (playing) b.addAction(R.drawable.ic_stat_tv, "Пауза", servicePending(ACTION_PAUSE, 1))
        if (paused || stopped) b.addAction(R.drawable.ic_stat_tv, "Продолжить", servicePending(ACTION_RESUME, 2))
        if (playing || paused || stopped) b.addAction(R.drawable.ic_stat_tv, "Стоп", servicePending(ACTION_STOP, 3))
        return b.build()
    }

    private fun ensureForeground(
        text: String,
        playing: Boolean = false,
        paused: Boolean = false,
        stopped: Boolean = false
    ) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(text, playing, paused, stopped), type)
    }

    private suspend fun discoverWithRetry(attempts: Int): TvDevice? {
        for (i in 0 until attempts) {
            val tv = runCatching { TvController.discover(applicationContext, 1800) }.getOrNull()
            if (tv != null) return tv
            delay(500)
        }
        return null
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoNaTV:cast").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)
                }
            }
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "VideoNaTV:wifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun stopPlaybackInternal(sendTvStop: Boolean, cancelMonitor: Boolean = true) {
        if (currentVideoId != null) {
            val cur = CastState.state.value
            saveProgress(cur.position, cur.duration, force = true)
        }
        if (cancelMonitor) {
            monitorJob?.cancel()
            monitorJob = null
        }
        val tv = currentTv
        val ps = proxy
        proxy = null
        try { ps?.stop() } catch (_: Exception) {}
        if (sendTvStop && tv != null) {
            runCatching { TvController.stop(tv.controlUrl) }
        }
        releaseLocks()
        currentRemote = null
        currentUri = null
        totalSize = 0L
    }

    private suspend fun handlePlay(link: String) {
        idleSinceMs = 0L
        pausedSinceMs = 0L
        lastSaveAt = 0L
        CastState.update {
            it.copy(
                busy = true, playback = PlaybackStatus.PREPARING, reconnecting = false, error = "", info = "Готовлю видео…",
                title = "", position = "", duration = "", link = link, serviceRunning = true
            )
        }
        val oldTv = currentTv
        monitorJob?.cancel()
        monitorJob = null
        try { proxy?.stop() } catch (_: Exception) {}
        proxy = null
        if (oldTv != null) runCatching { TvController.stop(oldTv.controlUrl) }
        releaseLocks()
        currentRemote = null
        currentUri = null
        totalSize = 0L
        currentTv = null

        try {
            ensureForeground("Готовлю видео…")
            val remote = VkResolver.resolve(link)
            currentRemote = remote
            val vid = VkResolver.extractVideoId(link) ?: link
            currentVideoId = vid
            prefs().edit().putString("last_video_id", vid).putString("last_title", remote.title).apply()
            HistoryStore.addRecent(applicationContext, vid, remote.title)
            Diagnostics.log("resolved $vid: ${remote.title}")
            CastState.update { it.copy(title = remote.title, info = "Ищу телевизор…") }
            ensureForeground("Подготовка: ${remote.title.take(36)}")
            val tv = discoverWithRetry(4) ?: throw UserException(
                "Телевизор не найден. Проверьте, что он включён и подключён к той же сети Wi-Fi, что и телефон."
            )
            currentTv = tv
            CastState.update {
                it.copy(tvStatus = TvStatus.FOUND, tvName = tv.name, tvIp = tv.ip, info = "Готовлю поток…")
            }
            val token = UUID.randomUUID().toString().replace("-", "").take(10)
            currentPath = "/video_$token.mp4"
            val ps = ProxyServer(remote.url, remote.headers, path = currentPath, allowedIp = tv.ip)
            ps.probe()
            ps.start()
            proxy = ps
            totalSize = ps.totalSize
            val ip = localIpFor(tv.ip)
            val uri = "http://$ip:$PROXY_PORT$currentPath"
            currentUri = uri
            CastState.update { it.copy(info = "Включаю на телевизоре…") }
            var uriDone = false
            val confirmTimer = scope.launch {
                delay(2500)
                if (!uriDone && CastState.state.value.playback == PlaybackStatus.PREPARING) {
                    if (IrRemote.hasEmitter(applicationContext)) {
                        CastState.update { it.copy(info = "Подтверждаю на телевизоре…") }
                        runCatching { IrRemote.pressOk(applicationContext) }
                    } else {
                        CastState.update { it.copy(info = "Если на ТВ появилось окно — нажмите ОК на пульте") }
                    }
                }
            }
            try {
                TvController.setAvTransportUri(tv.controlUrl, uri, remote.title, ps.totalSize)
            } finally {
                uriDone = true
                confirmTimer.cancel()
            }
            val ok = waitForPlayingWithConfirm(tv.controlUrl, 25)
            if (!ok) {
                val st = runCatching { TvController.getState(tv.controlUrl).state }.getOrDefault("?")
                if (st != "PLAYING") throw UserException("Телевизор не начал показ (состояние: $st). Попробуйте ещё раз.")
            }
            acquireLocks()
            val dur = formatDuration(remote.durationSeconds)
            val savedPos = prefs().getString("last_pos", "0:00:00") ?: "0:00:00"
            val savedDur = prefs().getString("last_dur", dur) ?: dur
            val savedVid = prefs().getString("last_video_id", "") ?: ""
            val posSec = TvController.timeToSeconds(savedPos)
            val durSec = TvController.timeToSeconds(savedDur.ifBlank { dur })
            val shouldResume = savedVid == vid && posSec > 5 && (durSec <= 0 || posSec < durSec - 10)
            var shownPos = "0:00:00"
            if (shouldResume) {
                runCatching { TvController.seek(tv.controlUrl, savedPos) }
                Thread.sleep(400)
                shownPos = savedPos
            }
            CastState.update {
                it.copy(
                    busy = false, playback = PlaybackStatus.PLAYING, error = "", info = "",
                    serviceRunning = true, position = shownPos,
                    duration = dur.ifBlank { it.duration }
                )
            }
            ensureForeground("Идёт показ: ${remote.title.take(45)}", playing = true)
            startMonitor()
        } catch (e: Exception) {
            Diagnostics.log("play error: ${e.message}")
            stopPlaybackInternal(sendTvStop = true)
            val msg = if (e is UserException) (e.message ?: "Ошибка")
            else "Не получилось включить видео: ${e.message ?: "неизвестная ошибка"}"
            CastState.update {
                it.copy(
                    busy = false, playback = PlaybackStatus.IDLE, serviceRunning = false,
                    error = msg, info = "", position = "", duration = "", title = ""
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startMonitor() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var lastPosSec = -1
            var unchangedPolls = 0
            var stateFailures = 0
            var prevState = ""
            while (isActive && proxy != null) {
                delay(4000)
                if (proxy == null) break
                try {
                    if (idleSinceMs != 0L && System.currentTimeMillis() - idleSinceMs >= 15 * 60 * 1000L) {
                        terminateIdle()
                        return@launch
                    }
                    val cur = CastState.state.value
                    if (cur.busy) continue
                    val dev = currentTv ?: runCatching {
                        TvController.discover(applicationContext, 1500, allowScan = false)
                    }.getOrNull()?.also { currentTv = it }
                    if (dev == null) {
                        stateFailures++
                        if (stateFailures >= 2 && cur.playback == PlaybackStatus.PLAYING) {
                            val resumePos = pickResumePos(CastState.state.value.position)
                            val ok = reconnectAfterLoss(null, resumePos)
                            if (!isActive || proxy == null) break
                            if (ok) {
                                stateFailures = 0; lastPosSec = -1; unchangedPolls = 0; prevState = ""
                                continue
                            }
                            markReconnectFailed(resumePos)
                            prevState = ""
                        }
                        continue
                    }
                    var tv = dev
                    var st: TvPlayback? = try {
                        TvController.getState(tv.controlUrl)
                    } catch (_: Exception) {
                        null
                    }
                    if (st == null) {
                        stateFailures++
                        if (stateFailures >= 2) {
                            val fresh = runCatching {
                                TvController.discover(applicationContext, 1500, allowScan = false)
                            }.getOrNull()
                            if (fresh != null) {
                                tv = fresh
                                currentTv = fresh
                                st = runCatching { TvController.getState(fresh.controlUrl) }.getOrNull()
                            }
                        }
                        if (st == null) {
                            if (stateFailures >= 2 && CastState.state.value.playback == PlaybackStatus.PLAYING) {
                                val resumePos = pickResumePos(CastState.state.value.position)
                                val ok = reconnectAfterLoss(tv, resumePos)
                                if (!isActive || proxy == null) break
                                if (ok) {
                                    stateFailures = 0; lastPosSec = -1; unchangedPolls = 0; prevState = ""
                                    continue
                                }
                                markReconnectFailed(resumePos)
                                prevState = ""
                            }
                            continue
                        }
                    }
                    stateFailures = 0
                    if (CastState.state.value.busy) continue
                    when (st.state) {
                        "PLAYING" -> {
                            idleSinceMs = 0L
                            pausedSinceMs = 0L
                            if (wakeLock == null) acquireLocks()
                            saveProgress(st.position, st.duration)
                            val valid = validPos(st.position)
                            val posSec = if (valid) TvController.timeToSeconds(st.position) else -1
                            if (valid) {
                                if (posSec == lastPosSec) unchangedPolls++ else {
                                    lastPosSec = posSec
                                    unchangedPolls = 0
                                }
                            } else {
                                unchangedPolls = 0
                            }
                            CastState.update {
                                it.copy(
                                    playback = PlaybackStatus.PLAYING, position = st.position,
                                    duration = if (st.duration != "0:00:00" && st.duration != "?") st.duration else it.duration,
                                    info = ""
                                )
                            }
                            prevState = st.state
                            val networkLost = !isNetworkAvailable()
                            if (unchangedPolls >= 2 || networkLost) {
                                if (networkLost) Diagnostics.log("network lost while playing; reconnect")
                                else Diagnostics.log("playback stalled at ${st.position}; reconnect")
                                val resumePos = pickResumePos(st.position)
                                val ok = reconnectAfterLoss(tv, resumePos)
                                if (!isActive || proxy == null) break
                                if (ok) {
                                    lastPosSec = -1; unchangedPolls = 0; prevState = ""
                                    continue
                                }
                                markReconnectFailed(resumePos)
                                lastPosSec = -1; unchangedPolls = 0; prevState = ""
                            }
                        }
                        "PAUSED_PLAYBACK" -> {
                            val now = System.currentTimeMillis()
                            if (idleSinceMs == 0L) idleSinceMs = now
                            if (pausedSinceMs == 0L) pausedSinceMs = now
                            if (now - pausedSinceMs > 60_000L) releaseLocks()
                            saveProgress(st.position, st.duration, force = true)
                            val unexpectedPause = prevState == "PLAYING" && !isNetworkAvailable() &&
                                now - userPauseAtMs > 8000L
                            CastState.update {
                                it.copy(playback = PlaybackStatus.PAUSED, position = st.position)
                            }
                            prevState = st.state
                            if (unexpectedPause) {
                                val resumePos = pickResumePos(st.position)
                                val ok = reconnectAfterLoss(tv, resumePos)
                                if (!isActive || proxy == null) break
                                if (ok) {
                                    lastPosSec = -1; unchangedPolls = 0; prevState = ""
                                    continue
                                }
                                markReconnectFailed(resumePos)
                                prevState = ""
                            }
                        }
                        "STOPPED", "NO_MEDIA_PRESENT", "NO_MEDIA" -> {
                            if (idleSinceMs == 0L) idleSinceMs = System.currentTimeMillis()
                            lastPosSec = -1
                            unchangedPolls = 0
                            if (isAtEnd(st.position, st.duration)) {
                                stopPlaybackInternal(sendTvStop = false, cancelMonitor = false)
                                monitorJob = null
                                CastState.update {
                                    it.copy(
                                        playback = PlaybackStatus.IDLE, serviceRunning = false, busy = false,
                                        position = "", duration = "", info = "Показ завершён", error = ""
                                    )
                                }
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                stopSelf()
                                break
                            } else if (CastState.state.value.playback != PlaybackStatus.STOPPED) {
                                val resumePos = pickResumePos(st.position)
                                val ok = reconnectAfterLoss(tv, resumePos)
                                if (!isActive || proxy == null) break
                                if (ok) {
                                    prevState = ""
                                    continue
                                }
                                markReconnectFailed(resumePos)
                            }
                            prevState = st.state
                        }
                        else -> prevState = st.state
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun closeForReconnect(reason: String, resumePos: String) {
        Diagnostics.log("reconnect timeout ($reason)")
        val pos = if (validPos(resumePos)) resumePos else CastState.state.value.position.ifBlank { "0:00:00" }
        CastState.update {
            it.copy(
                playback = PlaybackStatus.STOPPED, position = pos,
                reconnecting = false, info = "Показ прервался. Нажмите «Продолжить»."
            )
        }
        ensureForeground("Показ прервался", stopped = true)
    }

    private fun markReconnectFailed(resumePos: String) = closeForReconnect("timeout", resumePos)

    private suspend fun reconnectAfterLoss(initialDev: TvDevice?, initialResumePos: String): Boolean {
        val startNow = System.currentTimeMillis()
        if (idleSinceMs == 0L) idleSinceMs = startNow
        val deadline = minOf(startNow + 10 * 60 * 1000L, idleSinceMs + 15 * 60 * 1000L)
        var resumePos = pickResumePos(initialResumePos)
        var resumeSec = TvController.timeToSeconds(resumePos)
        var dev = initialDev ?: currentTv
        if (dev != null) currentTv = dev
        var lastDiscoveryAt = 0L
        var lastRefreshAt = 0L
        var refreshRetryAt = 0L
        var needRefresh = true
        var showingOffline = false
        var naturalChecked = false
        var attempts = 0

        fun alive(): Boolean = monitorJob?.isActive == true && proxy != null

        val offlineAtStart = !isNetworkAvailable()
        CastState.update {
            it.copy(
                reconnecting = true,
                info = if (offlineAtStart) "Нет интернета — жду сеть…" else "Связь пропала — переподключаюсь…"
            )
        }
        ensureForeground(if (offlineAtStart) "Нет интернета — жду сеть…" else "Переподключение…", stopped = true)

        while (alive() && System.currentTimeMillis() < deadline) {
            if (!isInternetReachable()) {
                if (!showingOffline) {
                    showingOffline = true
                    Diagnostics.log("reconnect: no internet, waiting")
                    CastState.update { it.copy(reconnecting = true, info = "Нет интернета — жду сеть…") }
                    ensureForeground("Нет интернета — жду сеть…", stopped = true)
                }
                val tvNow = dev ?: currentTv
                if (tvNow != null) {
                    val stLocal = runCatching { TvController.getState(tvNow.controlUrl) }.getOrNull()
                    if (stLocal != null && stLocal.state == "PLAYING" && validPos(stLocal.position)) {
                        val pSec = TvController.timeToSeconds(stLocal.position)
                        if (pSec >= resumeSec) {
                            resumePos = stLocal.position
                            resumeSec = pSec
                        }
                        saveProgress(stLocal.position, stLocal.duration)
                        if (CastState.state.value.playback == PlaybackStatus.PLAYING) {
                            CastState.update {
                                it.copy(position = stLocal.position, reconnecting = true, info = "Нет интернета — жду сеть…")
                            }
                        }
                    }
                }
                delay(2500)
                continue
            }
            if (showingOffline) {
                showingOffline = false
                CastState.update { it.copy(reconnecting = true, info = "Связь восстановлена — переподключаюсь…") }
                ensureForeground("Переподключение…", stopped = true)
            }
            if (!alive()) break

            // Short blip: TV may still be playing from its buffer — do not reload unnecessarily.
            if (!naturalChecked) {
                val tvNow = dev ?: currentTv
                if (tvNow != null) {
                    val stNow = runCatching { TvController.getState(tvNow.controlUrl) }.getOrNull()
                    if (stNow != null && stNow.state == "PLAYING" && validPos(stNow.position)) {
                        naturalChecked = true
                        val p1 = TvController.timeToSeconds(stNow.position)
                        delay(1200)
                        if (!alive()) break
                        val st2 = runCatching { TvController.getState(tvNow.controlUrl) }.getOrNull()
                        if (st2 != null && st2.state == "PLAYING" && validPos(st2.position)) {
                            val p2 = TvController.timeToSeconds(st2.position)
                            if (p2 > p1) {
                                val pos = if (p2 >= resumeSec) st2.position else resumePos
                                finishReconnectSuccess(pos)
                                Diagnostics.log("reconnect: TV kept playing, recovered at $pos")
                                return true
                            }
                        }
                    } else if (stNow != null) {
                        naturalChecked = true
                    }
                }
            }
            if (!alive()) break

            val now = System.currentTimeMillis()
            if (dev == null || now - lastDiscoveryAt >= 15000L) {
                lastDiscoveryAt = now
                val found = runCatching {
                    TvController.discover(applicationContext, 1500, allowScan = false)
                }.getOrNull()
                if (found != null) {
                    dev = found
                    currentTv = found
                } else if (dev == null) {
                    delay(2000)
                    continue
                }
            }
            val tv = dev ?: continue

            val nowR = System.currentTimeMillis()
            val shouldRefresh = (!needRefresh && nowR - lastRefreshAt >= 90_000L) ||
                (needRefresh && nowR >= refreshRetryAt)
            if (shouldRefresh) {
                val refreshed = refreshRemoteAndProxy()
                if (refreshed) {
                    needRefresh = false
                    lastRefreshAt = System.currentTimeMillis()
                } else {
                    needRefresh = true
                    refreshRetryAt = System.currentTimeMillis() + 4000L
                    if (!isInternetReachable()) continue
                }
            }
            if (!alive()) break

            val rem = currentRemote
            val ps = proxy
            if (rem == null || ps == null || !ps.isRunning()) {
                delay(2000)
                continue
            }
            val preState = runCatching { TvController.getState(tv.controlUrl) }.getOrNull()
            if (preState == null) {
                lastDiscoveryAt = 0L
                delay(2000)
                continue
            }
            attempts++
            val ip = localIpFor(tv.ip)
            val uri = "http://$ip:$PROXY_PORT$currentPath"
            currentUri = uri
            val seekTarget = if (resumeSec > 0) resumePos else null

            var ok = false
            val needsReload = preState.state == "PLAYING" ||
                preState.state == "NO_MEDIA_PRESENT" || preState.state == "NO_MEDIA"
            if (!needsReload) {
                try {
                    if (seekTarget != null) TvController.seek(tv.controlUrl, seekTarget)
                    TvController.play(tv.controlUrl)
                } catch (_: Exception) {
                }
                ok = awaitPlaying(tv.controlUrl, 6000)
            }
            if (!ok && alive()) {
                try {
                    TvController.setUriOnly(tv.controlUrl, uri, rem.title, totalSize)
                    if (seekTarget != null) runCatching { TvController.seek(tv.controlUrl, seekTarget) }
                    delay(300)
                    TvController.play(tv.controlUrl)
                } catch (_: Exception) {
                }
                ok = awaitPlaying(tv.controlUrl, 12000)
            }
            if (!alive()) break
            if (ok) {
                finishReconnectSuccess(resumePos)
                return true
            }
            Diagnostics.log("reconnect attempt $attempts failed (state=${preState.state})")
            delay(2500)
        }
        return false
    }

    private suspend fun awaitPlaying(ctrl: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var basePos = -1
        var baseAt = 0L
        while (System.currentTimeMillis() < deadline) {
            delay(1000)
            if (monitorJob?.isActive != true || proxy == null) return false
            val st = runCatching { TvController.getState(ctrl) }.getOrNull() ?: continue
            when (st.state) {
                "PLAYING" -> {
                    val p = if (validPos(st.position)) TvController.timeToSeconds(st.position) else -1
                    if (basePos < 0) {
                        basePos = p
                        baseAt = System.currentTimeMillis()
                    } else if (p > basePos) {
                        return true
                    }
                    if (basePos >= 0 && System.currentTimeMillis() - baseAt >= 6000L) return false
                }
                "PAUSED_PLAYBACK" -> runCatching { TvController.play(ctrl) }
                else -> {
                    basePos = -1
                    baseAt = 0L
                }
            }
        }
        return false
    }

    private fun finishReconnectSuccess(resumePos: String) {
        idleSinceMs = 0L
        pausedSinceMs = 0L
        if (wakeLock == null) acquireLocks()
        val pos = if (validPos(resumePos)) resumePos else CastState.state.value.position.ifBlank { "0:00:00" }
        CastState.update {
            it.copy(
                playback = PlaybackStatus.PLAYING, position = pos,
                info = "", error = "", reconnecting = false
            )
        }
        val t = currentRemote?.title ?: CastState.state.value.title
        ensureForeground("Идёт показ: ${t.take(45)}", playing = true)
        Diagnostics.log("reconnected at $pos")
    }

    private fun validPos(s: String?): Boolean {
        if (s.isNullOrBlank() || s == "?") return false
        val t = s.trim()
        return t.contains(":") && t.any { it.isDigit() }
    }

    private fun pickResumePos(primary: String?): String {
        val list = ArrayList<String>()
        if (validPos(primary)) list.add(primary!!)
        val curPos = CastState.state.value.position
        if (validPos(curPos)) list.add(curPos)
        val p = prefs()
        val vid = currentVideoId
        if (vid != null && p.getString("last_video_id", "") == vid) {
            val saved = p.getString("last_pos", null)
            if (validPos(saved)) list.add(saved!!)
        }
        var best = "0:00:00"
        var bestSec = -1
        for (c in list) {
            val sec = TvController.timeToSeconds(c)
            if (sec > bestSec) {
                best = c
                bestSec = sec
            }
        }
        return best
    }

    private suspend fun refreshRemoteAndProxy(): Boolean {
        return try {
            val vid = currentVideoId ?: return false
            val tv = currentTv ?: return false
            Diagnostics.log("refreshing VK url for $vid")
            val rem = VkResolver.resolve(vid)
            if (proxy == null) return false
            val ps = ProxyServer(rem.url, rem.headers, path = currentPath, allowedIp = tv.ip)
            ps.probe()
            if (proxy == null) return false
            val old = proxy
            try { old?.stop() } catch (_: Exception) {}
            var started = false
            var lastErr: Exception? = null
            for (i in 0 until 4) {
                try {
                    ps.start()
                    if (ps.isRunning()) {
                        started = true
                        break
                    }
                } catch (e: Exception) {
                    lastErr = e
                }
                delay(200)
            }
            if (!started) {
                runCatching { old?.start() }
                Diagnostics.log("proxy refresh failed: start: ${lastErr?.message}")
                return false
            }
            if (proxy == null) {
                try { ps.stop() } catch (_: Exception) {}
                return false
            }
            proxy = ps
            currentRemote = rem
            totalSize = ps.totalSize
            Diagnostics.log("proxy refreshed, size=${ps.totalSize}")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Diagnostics.log("proxy refresh failed: ${e.message}")
            false
        }
    }

    private fun terminateIdle() {
        stopPlaybackInternal(sendTvStop = true, cancelMonitor = false)
        monitorJob = null
        CastState.update {
            it.copy(
                playback = PlaybackStatus.STOPPED, serviceRunning = false, busy = false,
                reconnecting = false, error = "", info = "Остановлено после 15 минут простоя. Позиция сохранена."
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun handlePause() {
        try {
            val tv = currentTv ?: discoverWithRetry(2)
                ?: throw UserException("Телевизор не найден.")
            currentTv = tv
            TvController.pause(tv.controlUrl)
            val now = System.currentTimeMillis()
            userPauseAtMs = now
            if (idleSinceMs == 0L) idleSinceMs = now
            pausedSinceMs = now
            CastState.update { it.copy(playback = PlaybackStatus.PAUSED, error = "", info = "") }
            val title = currentRemote?.title ?: CastState.state.value.title
            ensureForeground("Пауза: ${title.take(45)}", paused = true)
        } catch (e: Exception) {
            CastState.update {
                it.copy(error = if (e is UserException) e.message ?: "Ошибка" else "Не удалось поставить на паузу.")
            }
        }
    }

    private suspend fun handleResume() {
        try {
            if (proxy == null || currentRemote == null || currentUri == null) {
                throw UserException("Сначала включите видео кнопкой «Включить на телевизоре».")
            }
            if (isNetworkAvailable()) runCatching { refreshRemoteAndProxy() }
            val ps = proxy ?: throw UserException("Сначала включите видео кнопкой «Включить на телевизоре».")
            val remote = currentRemote ?: throw UserException("Сначала включите видео кнопкой «Включить на телевизоре».")
            if (!ps.isRunning()) throw UserException("Трансляция остановлена. Включите видео заново.")
            val tv = runCatching { TvController.discover(applicationContext, 1800) }.getOrNull() ?: currentTv
                ?: throw UserException("Телевизор не найден.")
            currentTv = tv
            val freshUri = "http://${localIpFor(tv.ip)}:$PROXY_PORT$currentPath"
            currentUri = freshUri
            val uri = freshUri
            val st = TvController.getState(tv.controlUrl)
            val fallbackPos = prefs().getString("last_pos", "0:00:00") ?: "0:00:00"
            val posToUse = st.position.takeIf { it.isNotBlank() && it != "0:00:00" && it != "?" } ?: fallbackPos
            var playing = false
            when (st.state) {
                "PLAYING" -> playing = true
                "PAUSED_PLAYBACK" -> {
                    TvController.play(tv.controlUrl)
                    playing = TvController.waitForPlaying(tv.controlUrl, 10)
                }
                "STOPPED", "NO_MEDIA_PRESENT", "NO_MEDIA" -> {
                    if (posToUse.isNotBlank() && posToUse != "0:00:00" && posToUse != "?") {
                        runCatching {
                            TvController.seek(tv.controlUrl, posToUse)
                            TvController.play(tv.controlUrl)
                        }
                        playing = TvController.waitForPlaying(tv.controlUrl, 8)
                    }
                    if (!playing) {
                        TvController.setUriOnly(tv.controlUrl, uri, remote.title, totalSize)
                        if (posToUse.isNotBlank() && posToUse != "0:00:00" && posToUse != "?") {
                            runCatching { TvController.seek(tv.controlUrl, posToUse) }
                        }
                        delay(300)
                        TvController.play(tv.controlUrl)
                        playing = TvController.waitForPlaying(tv.controlUrl, 20)
                    }
                }
                else -> {
                    TvController.play(tv.controlUrl)
                    playing = TvController.waitForPlaying(tv.controlUrl, 15)
                }
            }
            if (!playing) throw UserException("Телевизор не продолжил показ. Попробуйте нажать «Включить на телевизоре».")
            idleSinceMs = 0L
            pausedSinceMs = 0L
            acquireLocks()
            CastState.update {
                it.copy(
                    playback = PlaybackStatus.PLAYING, error = "", info = "", reconnecting = false,
                    busy = false, serviceRunning = true
                )
            }
            ensureForeground("Идёт показ: ${remote.title.take(45)}", playing = true)
            acquireLocks()
            startMonitor()
        } catch (e: Exception) {
            CastState.update {
                it.copy(
                    busy = false,
                    error = if (e is UserException) e.message ?: "Ошибка" else "Не удалось продолжить показ."
                )
            }
        }
    }

    private suspend fun handleSeek(seconds: Int) {
        try {
            val tv = currentTv ?: discoverWithRetry(2)
                ?: throw UserException("Телевизор не найден.")
            currentTv = tv
            val cur = CastState.state.value
            val durSec = TvController.timeToSeconds(cur.duration)
            val target = if (durSec > 2) seconds.coerceIn(0, durSec - 2) else seconds.coerceAtLeast(0)
            val t = target / 3600
            val m = (target % 3600) / 60
            val sec = target % 60
            val tStr = String.format("%d:%02d:%02d", t, m, sec)
            TvController.seek(tv.controlUrl, tStr)
            lastSaveAt = 0L
            saveProgress(tStr, cur.duration, force = true)
            CastState.update { it.copy(position = tStr, error = "", info = "") }
            Diagnostics.log("seek to $tStr")
        } catch (e: Exception) {
            CastState.update {
                it.copy(error = if (e is UserException) e.message ?: "Ошибка" else "Не удалось перемотать.")
            }
        }
    }

    private suspend fun handleStop() {
        stopPlaybackInternal(sendTvStop = true)
        CastState.update {
            it.copy(
                playback = PlaybackStatus.IDLE, serviceRunning = false, busy = false, reconnecting = false,
                error = "", info = "", position = "", duration = "", title = ""
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val n = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(n) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun isInternetReachable(): Boolean {
        if (!isNetworkAvailable()) return false
        return try {
            val req = Request.Builder().url("https://vk.com/favicon.ico").head().build()
            probeClient.newCall(req).execute().use { true }
        } catch (_: Exception) {
            false
        }
    }

    private fun waitForPlayingWithConfirm(ctrl: String, timeoutSeconds: Int = 25): Boolean {
        var confirmSent = false
        for (i in 2 until timeoutSeconds) {
            Thread.sleep(1000)
            val st = try { TvController.getState(ctrl) } catch (_: Exception) { continue }
            when (st.state) {
                "PLAYING" -> return true
                "PAUSED_PLAYBACK" -> runCatching { TvController.play(ctrl) }
            }
            if (i == 5 && !confirmSent) {
                confirmSent = true
                if (IrRemote.hasEmitter(applicationContext)) {
                    CastState.update { it.copy(info = "Подтверждаю на телевизоре…") }
                    runCatching { IrRemote.pressOk(applicationContext) }
                } else {
                    CastState.update { it.copy(info = "Если на ТВ появилось окно — нажмите ОК на пульте") }
                }
            }
        }
        return try { TvController.getState(ctrl).state == "PLAYING" } catch (_: Exception) { false }
    }

    private fun prefs() = getSharedPreferences("tvcast", Context.MODE_PRIVATE)

    private fun saveProgress(pos: String, dur: String, force: Boolean = false) {
        if (pos.isBlank() || pos == "?" || pos == "0:00:00") return
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveAt < 12000L) return
        lastSaveAt = now
        val p = prefs()
        val e = p.edit().putString("last_pos", pos).putString("last_dur", dur)
        currentVideoId?.let { e.putString("last_video_id", it) }
        currentRemote?.let { e.putString("last_title", it.title) }
        e.apply()
    }

    private fun formatDuration(sec: Int): String {
        if (sec <= 0) return ""
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun isAtEnd(pos: String, dur: String): Boolean {
        val d = TvController.timeToSeconds(dur)
        val p = TvController.timeToSeconds(pos)
        return d > 60 && p > 0 && p >= d - 3
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        monitorJob = null
        try { proxy?.stop() } catch (_: Exception) {}
        proxy = null
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }
}
