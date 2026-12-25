package ink.sunrui.feiniutv

import android.app.AlertDialog
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import ink.sunrui.feiniutv.databinding.ActivityPlayerBinding
import ink.sunrui.feiniutv.network.HlsProxyServer
import ink.sunrui.feiniutv.network.NasApiClient
import ink.sunrui.feiniutv.store.DecodeMode
import ink.sunrui.feiniutv.store.DecodeModeStore
import java.io.File
import kotlin.concurrent.thread
import tv.danmaku.ijk.media.player.IMediaPlayer
import tv.danmaku.ijk.media.player.IjkMediaPlayer

class PlayerActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "PlayerActivity"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_TOKEN = "extra_token"
        const val EXTRA_ITEM_GUID = "extra_item_guid"

        /**
         * 联播队列：当 itemGuid 属于一个剧集列表时，传入完整的 guid / title 列表 + 当前索引，
         * 播放正常结束时会自动切到下一集（[playNextEpisodeIfAny]）。
         * 电影 / 单集 / 直接播放 TV 入口时不传，行为退化为播完即 finish。
         */
        const val EXTRA_EPISODE_GUIDS = "extra_episode_guids"
        const val EXTRA_EPISODE_TITLES = "extra_episode_titles"
        const val EXTRA_EPISODE_INDEX = "extra_episode_index"
        // 各集的观看进度（毫秒），与 episode_guids 一一对应，用于自动联播时接着看
        const val EXTRA_EPISODE_WATCHED_MS = "extra_episode_watched_ms"
        // 当前条目开始播放时自动续播的位置（毫秒），0 表示从头播放
        const val EXTRA_START_POSITION_MS = "extra_start_position_ms"

        /** 心跳间隔（毫秒）。与官方反编译值一致：PlayerViewModel.E = 15000。 */
        private const val HEARTBEAT_INTERVAL_MS = 15_000L
    }

    private lateinit var binding: ActivityPlayerBinding
    private var mediaPlayer: IjkMediaPlayer? = null
    private var surfaceHolder: SurfaceHolder? = null
    private var pendingPlayUrl: String? = null
    private var pendingUpstreamUrl: String? = null
    private var pendingToken: String = ""

    // ===== HLS 磁盘预取代理 =====
    // 传给 Ijk 的是本地 127.0.0.1 的 playlist，代理后台提前把远端分段下到 cacheDir。
    private var hlsProxy: HlsProxyServer? = null
    // 切换分辨率/音轨/字幕时递增，避免复用旧轨道的缓存分段；续播/恢复时保持不变以复用缓存。
    private var playbackCacheNonce: Int = 0

    // ===== 自动续播 / 断流重试状态 =====
    // 设计目标：一旦播放中断（伪 completion 或 Ijk 报错），无限重试直到恢复或用户退出。
    // 没有重试次数上限；reconnectAttempt 只在成功恢复播放后清零，用于计算退避时长和展示次数。
    // recoveryTargetMs >= 0 表示"正在恢复到该位置"，-1 表示正常播放中。
    @Volatile private var recoveryTargetMs: Long = -1L
    @Volatile private var lastKnownPositionMs: Long = 0L
    @Volatile private var lastKnownDurationMs: Long = 0L
    private var reconnectAttempt = 0
    private var recoveryPending = false
    private var wasRecovering = false
    private val recoveryHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private var token: String = ""
    private var itemGuid: String = ""
    private var mediaGuid: String = ""

    // 视频解码方式：auto=硬解优先失败回退软解，hard=强制硬解，soft=强制软解
    private var decodeMode: DecodeMode = DecodeMode.SOFT
    private var autoSoftFallback = false
    private var currentPlayerUsesHardware = false

    // 联播队列。若非空，则正常播完后切到下一集。
    private var episodeGuids: ArrayList<String>? = null
    private var episodeTitles: ArrayList<String>? = null
    private var episodeWatchedMs: LongArray? = null
    private var episodeIndex: Int = -1
    // 下一次 resolveAndPlay 成功后要自动 seek 的历史续播位置（毫秒）；0 表示从头
    private var initialResumePositionMs: Long = 0L

    // 当前播放会话状态（设置弹窗用）
    private var currentVideoGuid: String? = null
    private var currentAudioGuid: String? = null
    private var currentSubtitleGuid: String? = null  // 空串表示"关闭字幕"
    private var currentIsOriginal: Boolean = true    // true=原画优先（不传 resolution/bitrate）
    private var currentResolution: String = ""
    private var currentBitrate: Long = 0L
    private var currentSpeed: Float = 1.0f
    // 流轨道列表缓存（避免反复请求）
    private var cachedStreams: ink.sunrui.feiniutv.network.MediaStreams? = null

    private data class TrackPref(val key: String, val label: String)

    // 用户手动选过的音轨/字幕偏好：自动联播下一集时按语言/标题匹配同款轨道
    private var preferredAudio: TrackPref? = null
    private var preferredSubtitle: TrackPref? = null
    private var preferredSubtitleOff: Boolean = false

    private var pendingSeekPosition: Long = -1L
    private val seekHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val seekRunnable = Runnable { executeSeek() }
    private var originalPositionBeforeSeek: Long = 0L

    // 进度更新：每 500ms 刷新一次底部进度条与时间码
    private val progressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgressOverlay()
            progressHandler.postDelayed(this, 500)
        }
    }

    // 播放心跳：每 15 秒发 POST /v/api/v1/play/record。
    // 双重作用：1) 服务端进度持久化；2) **保活 ffmpeg 转码会话** —— 没有心跳
    // 服务端 ~3 分钟会 GC 掉转码会话，导致 .ts 段 410 Gone、IjkPlayer 重连卡顿。
    // 间隔与官方反编译值一致（PlayerViewModel.E = 15000）。
    private val heartbeatHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            sendPlayHeartbeat()
            heartbeatHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    // overlay 自动淡出：3 秒无按键则隐藏；任何按键唤醒；用户暂停时保持显示直到恢复播放
    private val overlayHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hideOverlayRunnable = Runnable { if (!userPaused) setOverlayVisible(false) }
    private var overlayVisible = true
    private var userPaused = false

    private var playerInitialized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        applyImmersiveFullscreen()

        token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
        itemGuid = intent.getStringExtra(EXTRA_ITEM_GUID).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()

        // 读取联播队列（可空，仅剧集播放时由 DetailActivity 传入）
        episodeGuids = intent.getStringArrayListExtra(EXTRA_EPISODE_GUIDS)
        episodeTitles = intent.getStringArrayListExtra(EXTRA_EPISODE_TITLES)
        episodeWatchedMs = intent.getLongArrayExtra(EXTRA_EPISODE_WATCHED_MS)
        episodeIndex = intent.getIntExtra(EXTRA_EPISODE_INDEX, -1)
        val explicitStartMs = intent.getLongExtra(EXTRA_START_POSITION_MS, 0L)
        initialResumePositionMs = if (explicitStartMs > 0L) {
            explicitStartMs
        } else {
            val idx = episodeIndex
            val arr = episodeWatchedMs
            if (arr != null && idx in 0 until arr.size) arr[idx].coerceAtLeast(0L) else 0L
        }
        Log.i(TAG, "initial resume position=${initialResumePositionMs}ms episodeIndex=$episodeIndex")

        if (token.isBlank() || itemGuid.isBlank()) {
            Toast.makeText(this, "缺少播放参数", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        decodeMode = DecodeModeStore.get()
        Log.i(TAG, "decode mode=${decodeMode.prefValue} label=${getString(decodeMode.labelRes)}")

        IjkMediaPlayer.loadLibrariesOnce(null)
        IjkMediaPlayer.native_profileBegin("libijkplayer.so")
        playerInitialized = true

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.playerSurface.holder.addCallback(this)
        binding.loadingView.visibility = android.view.View.VISIBLE
        // 进入页面时底部进度条可见 3 秒，之后淡出
        scheduleOverlayHide()

        resolveAndPlay()
    }

    /** 真正全屏：隐藏系统状态栏与导航栏（沉浸式，切回前台时保持隐藏） */
    private fun applyImmersiveFullscreen() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    private fun showLoading(text: CharSequence? = null) {
        binding.loadingView.visibility = android.view.View.VISIBLE
        binding.loadingText.text = text ?: getString(R.string.player_loading)
    }

    private fun hideLoading() {
        binding.loadingView.visibility = android.view.View.GONE
        binding.loadingText.text = getString(R.string.player_loading)
    }

    private fun resolveAndPlay() {
        showLoading()
        val tk = token
        val ig = itemGuid
        // 清晰度策略：首次进入默认原画优先；自动联播时保留用户上次选择的清晰度
        val preferOriginal = currentIsOriginal
        val targetResolution = currentResolution.ifBlank { null }
        val targetBitrate = currentBitrate.takeIf { it > 0L }
        val resumeMs = initialResumePositionMs
        initialResumePositionMs = 0L
        thread(name = "player-resolve") {
            // 自动联播时应用用户此前选择的音轨/字幕偏好（按语言/标题匹配新一集的同款轨道）
            val (audioOverride, subtitleOverride) = resolvePreferredTrackOverrides(tk, ig)
            var resolved = runCatching {
                NasApiClient.resolvePlayForSelection(
                    token = tk,
                    itemGuid = ig,
                    isOriginal = preferOriginal,
                    resolution = targetResolution,
                    bitrate = targetBitrate,
                    audioGuidOverride = audioOverride,
                    subtitleGuidOverride = subtitleOverride
                )
            }.getOrNull()
            // 自动联播到下一集时，如果用户指定的清晰度在新片源里不可用，降级为原画优先
            if (resolved == null && !preferOriginal) {
                Log.w(TAG, "resolveAndPlay fixed quality unavailable for item=$ig, fallback to original-first")
                resolved = runCatching {
                    NasApiClient.resolvePlayForSelection(
                        token = tk,
                        itemGuid = ig,
                        isOriginal = true,
                        audioGuidOverride = audioOverride,
                        subtitleGuidOverride = subtitleOverride
                    )
                }.getOrNull()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (resolved != null) {
                    applyResolvedPlay(resolved)
                    if (resumeMs > 0L && recoveryTargetMs < 0L) {
                        Log.i(TAG, "Resume from history position=${resumeMs}ms item=$ig")
                        pendingSeekAfterPrepareMs = resumeMs
                        pendingSeekFromResumeMs = resumeMs
                    }
                    startPlayback(resolved.url, tk)
                } else {
                    hideLoading()
                    Toast.makeText(this, "获取播放地址失败", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }

    private fun trackPrefKey(language: String, title: String): String =
        language.trim().lowercase() + "|" + title.trim().lowercase()

    private fun audioPref(t: ink.sunrui.feiniutv.network.AudioTrack): TrackPref {
        val key = trackPrefKey(t.languageName, t.title).let {
            if (it == "|") "label:" + t.displayLabel().lowercase() else it
        }
        return TrackPref(key, t.displayLabel())
    }

    private fun subtitlePref(t: ink.sunrui.feiniutv.network.SubtitleTrack): TrackPref {
        val key = trackPrefKey(t.languageName, t.title).let {
            if (it == "|") "label:" + t.displayLabel().lowercase() else it
        }
        return TrackPref(key, t.displayLabel())
    }

    /**
     * 根据用户上次选的音轨/字幕偏好，为新条目找同款轨道 GUID。
     * 返回 null 表示不覆盖（沿用服务端默认）；字幕偏好"关闭"返回空串。
     */
    private fun resolvePreferredTrackOverrides(tk: String, ig: String): Pair<String?, String?> {
        if (preferredAudio == null && preferredSubtitle == null && !preferredSubtitleOff) {
            return null to null
        }
        val streams = runCatching { NasApiClient.fetchMediaStreams(tk, ig).getOrNull() }.getOrNull()
        if (streams == null) {
            Log.w(TAG, "resolvePreferredTrackOverrides: stream/list failed, fallback to defaults")
            return null to null
        }
        val audioGuid = preferredAudio?.let { pref ->
            streams.audioTracks.firstOrNull {
                audioPref(it).key == pref.key || audioPref(it).label == pref.label
            }?.guid
        }
        val subtitleGuid = when {
            preferredSubtitleOff -> ""
            preferredSubtitle != null -> streams.subtitleTracks.firstOrNull {
                subtitlePref(it).key == preferredSubtitle!!.key || subtitlePref(it).label == preferredSubtitle!!.label
            }?.guid
            else -> null
        }
        if (preferredAudio != null) {
            Log.i(TAG, "Track preference audio=${preferredAudio!!.label} -> guid=${audioGuid ?: "fallback-default"}")
        }
        if (preferredSubtitleOff) {
            Log.i(TAG, "Track preference subtitle=OFF")
        } else if (preferredSubtitle != null) {
            Log.i(TAG, "Track preference subtitle=${preferredSubtitle!!.label} -> guid=${subtitleGuid ?: "fallback-default"}")
        }
        return audioGuid to subtitleGuid
    }

    /** 把一次清晰度解析结果同步到当前播放会话状态（UI 显示、心跳、缓存 key 共用）。 */
    private fun applyResolvedPlay(resolved: NasApiClient.ResolvedPlay) {
        mediaGuid = resolved.mediaGuid
        if (!resolved.videoGuid.isNullOrBlank()) currentVideoGuid = resolved.videoGuid
        if (!resolved.audioGuid.isNullOrBlank()) currentAudioGuid = resolved.audioGuid
        if (currentSubtitleGuid == null) currentSubtitleGuid = resolved.subtitleGuid ?: ""
        currentIsOriginal = resolved.isOriginal
        currentResolution = if (resolved.isOriginal) "" else resolved.resolution
        currentBitrate = if (resolved.isOriginal) 0L else resolved.bitrate
        Log.i(
            TAG,
            "applyResolvedPlay original=${resolved.isOriginal} resolution=${resolved.resolution} " +
                "bitrate=${resolved.bitrate} mediaGuid=${resolved.mediaGuid}"
        )
    }

    private fun currentQualityCacheKey(): String {
        return if (currentIsOriginal) "original" else "${currentResolution}_${currentBitrate}"
    }

    private fun startPlayback(sourceUrl: String, authToken: String) {
        pendingUpstreamUrl = sourceUrl
        // HLS 流（.m3u8）走本地磁盘预取代理；原始文件 range 兜底流则直连
        val playUrl = if (sourceUrl.contains(".m3u8", ignoreCase = true)) {
            startHlsProxyFor(sourceUrl, authToken)
        } else {
            stopHlsProxy()
            sourceUrl
        }
        pendingPlayUrl = playUrl
        pendingToken = authToken
        binding.loadingView.visibility = android.view.View.VISIBLE
        tryStartPlayerIfReady()
    }

    private fun startHlsProxyFor(playlistUrl: String, authToken: String): String {
        stopHlsProxy()
        val cacheRoot = File(cacheDir, "hls_cache")
        val cacheKey = "${itemGuid}_${currentQualityCacheKey()}_$playbackCacheNonce"
        return try {
            val proxy = HlsProxyServer(
                playlistUrl = playlistUrl,
                token = authToken,
                cacheRootDir = cacheRoot,
                cacheKey = cacheKey
            )
            val localUrl = proxy.start()
            hlsProxy = proxy
            Log.i(TAG, "HLS proxy started local=$localUrl upstream=$playlistUrl cacheKey=$cacheKey cacheRoot=${cacheRoot.absolutePath}")
            localUrl
        } catch (e: Exception) {
            Log.e(TAG, "HLS proxy start failed, fallback to direct upstream", e)
            playlistUrl
        }
    }

    private fun stopHlsProxy() {
        val p = hlsProxy ?: return
        hlsProxy = null
        runCatching { p.stop() }
    }

    private fun tryStartPlayerIfReady() {
        val holder = surfaceHolder ?: return
        val sourceUrl = pendingPlayUrl ?: return

        releasePlayer()

        val useHardware = when (decodeMode) {
            DecodeMode.HARD -> true
            DecodeMode.SOFT -> false
            DecodeMode.AUTO -> !autoSoftFallback
        }
        currentPlayerUsesHardware = useHardware
        Log.i(TAG, "create Ijk player decodeMode=${decodeMode.prefValue} useHardware=$useHardware autoSoftFallback=$autoSoftFallback")

        val player = IjkMediaPlayer().apply {
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", if (useHardware) 1L else 0L)
            if (useHardware) {
                // 允许 MediaCodec 接管所有声明支持的视频编码，并处理分辨率切换
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", 1L)
                setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 1L)
            }
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1)
            // ===== 抗远程抖动的 Ijk 大缓冲配置 =====
            // Ijk 0.8.8 自身 packet buffer 上限为 15MB（默认也是 15MB），min-frames 默认 50000；
            // 显式固定下来，避免被其他配置改回低延迟；实际分钟级预取由本地 HLS 磁盘代理承担。
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 15 * 1024 * 1024)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "min-frames", 50000)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 1)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_streamed", 1)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "http-detect-range-support", 0)
            // 远程链路慢时 15s 偏短，放宽到 30s，避免正常抖动被判定为超时错误
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "timeout", 30_000_000)
            if (pendingToken.isNotBlank()) {
                // 飞牛 nginx 对 HEAD/某些路由依赖 cookie:mode=relay
                // 缺它时 HEAD /preset.m3u8 / HEAD /*.ts 会被路由到 SPA index.html（3117 字节 HTML），
                // ffmpeg 误判分段大小导致播放 ~3-4 分钟后假死或提前 Completion。
                // 多 header 在 IjkPlayer "headers" 选项里用 \r\n 分隔。
                val headerValue = "Authorization: $pendingToken\r\n" +
                    "Cookie: mode=relay\r\n"
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "headers", headerValue)
            }

            setOnPreparedListener { mp ->
                if (mp !== mediaPlayer) return@setOnPreparedListener
                Log.i(TAG, "Ijk prepared, start playback source=$sourceUrl recoveryTarget=${recoveryTargetMs}ms")
                val seekPos = pendingSeekAfterPrepareMs
                if (seekPos >= 0) {
                    pendingSeekAfterPrepareMs = -1L
                    val fromResume = pendingSeekFromResumeMs == seekPos
                    pendingSeekFromResumeMs = -1L
                    val dur = runCatching { mp.duration }.getOrDefault(0L)
                    // 接近片尾（最后 5%）的旧进度不续播，直接从头开始，避免一打开就结束
                    if (fromResume && dur > 0L && seekPos >= (dur * 0.95).toLong()) {
                        Log.i(TAG, "Resume position ${seekPos}ms near end of ${dur}ms, start from beginning")
                        start()
                        hideLoading()
                    } else {
                        Log.i(TAG, "Auto-seeking to ${seekPos}ms after prepare (resume/reload)")
                        if (fromResume) {
                            Toast.makeText(this@PlayerActivity, "从 ${formatTime(seekPos)} 继续播放", Toast.LENGTH_SHORT).show()
                        }
                        // 先 seek 再 start：避免新播放器先从 0 或分段起点渲染几帧再跳到目标位置。
                        // 精确 seek 会丢弃目标位置之前的帧，loading 保留到 onSeekComplete。
                        seekTo(seekPos)
                        start()
                    }
                } else {
                    start()
                    hideLoading()
                }
                // 重建播放器后恢复倍速（setSpeed 需在 prepared 后应用才稳）
                if (currentSpeed != 1.0f) {
                    runCatching { setSpeed(currentSpeed) }
                        .onFailure { Log.w(TAG, "setSpeed after prepared failed", it) }
                }
                // 起播后开启进度更新
                progressHandler.removeCallbacks(progressRunnable)
                progressHandler.post(progressRunnable)
                // 启动心跳（保活转码会话，避免 ~3 分钟卡顿）
                startHeartbeat()
            }

            setOnInfoListener { mp, what, extra ->
                if (mp === mediaPlayer) {
                    Log.d(TAG, "Ijk info what=$what extra=$extra")
                    when (what) {
                        IMediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                            // 中途缓冲显示 loading；恢复重试中已有"正在续播…"文案，不覆盖
                            if (recoveryTargetMs < 0L) showLoading()
                        }
                        IMediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                            if (!recoveryPending) hideLoading()
                        }
                    }
                }
                false
            }

            setOnErrorListener { mp, what, extra ->
                if (mp !== mediaPlayer) {
                    Log.w(TAG, "Ignore stale player error what=$what extra=$extra")
                    return@setOnErrorListener true
                }
                Log.e(TAG, "Ijk error what=$what extra=$extra")
                if (tryAutoFallbackToSoftware(what, extra)) {
                    return@setOnErrorListener true
                }
                handlePlaybackError(what, extra)
                true
            }

            setOnSeekCompleteListener { mp ->
                if (mp === mediaPlayer && !recoveryPending) hideLoading()
            }

            setOnCompletionListener { mp ->
                if (mp !== mediaPlayer) return@setOnCompletionListener
                val durRaw = runCatching { mp.duration }.getOrDefault(0L)
                val dur = if (durRaw > 0L) durRaw else lastKnownDurationMs
                val rawPos = if (recoveryTargetMs >= 0L) {
                    recoveryTargetMs
                } else {
                    maxOf(runCatching { mp.currentPosition }.getOrDefault(0L), lastKnownPositionMs)
                }.coerceAtLeast(0L)
                val pos = if (dur > 0L) rawPos.coerceAtMost(dur) else rawPos
                Log.i(TAG, "Ijk completion pos=${pos}ms dur=${dur}ms recoveryTarget=${recoveryTargetMs}ms")
                // 飞牛的 HLS preset.m3u8 是逐段转码、会话型——
                // 转码会话或某段超时后 .ts 会 410 Gone，ffmpeg 视为流末触发 completion。
                // 经验阈值：若距离片尾还超过 8 秒，认为是"伪 completion"，无限自动续播；
                // 只有真正播完（剩余 <= 8s）才切下一集 / 退出播放页。
                // 用"剩余时长"而不是固定百分比，是为了避免长视频最后 2~3% 的缓存尚未预取完
                // （例如 NAS 会话过期导致最后 8 个分段 410）时被误判为正常播完而漏掉结尾。
                val isPrematureEnd = dur > 0L && pos < dur - 8_000L
                if (isPrematureEnd) {
                    Log.w(TAG, "Premature completion detected (${pos}ms / ${dur}ms = ${pos * 100 / dur}%) — auto resume")
                    scheduleRecovery(pos, "premature-eof")
                } else {
                    Log.i(TAG, "Playback finished normally")
                    resetRecoveryState()
                    if (!playNextEpisodeIfAny()) {
                        // 无下一集 → 退出播放页
                        finish()
                    }
                }
            }
        }

        mediaPlayer = player

        runCatching {
            player.setDisplay(holder)
            player.setDataSource(sourceUrl)
            Log.i(TAG, "Ijk setDataSource source=$sourceUrl")
            player.prepareAsync()
        }.onFailure {
            Log.e(TAG, "Ijk prepare failed source=$sourceUrl", it)
            handlePlaybackError(1, -1)
        }
    }

    /**
     * 续播/恢复时取"已播放过的最大位置"，避免 currentPosition 在错误/seek 瞬间回退到较早值
     * 导致恢复到几秒前，再次重复播放一小段。夹到已知总时长以内。
     */
    private fun bestKnownPlaybackPositionMs(): Long {
        val current = runCatching { mediaPlayer?.currentPosition ?: 0L }
            .getOrDefault(0L)
            .coerceAtLeast(0L)
        val raw = maxOf(
            current,
            lastKnownPositionMs.coerceAtLeast(0L),
            recoveryTargetMs.coerceAtLeast(0L),
        )
        val dur = lastKnownDurationMs
        return if (dur > 0L) raw.coerceAtMost(dur) else raw
    }

    /**
     * 「自动（硬解优先）」模式下，硬解播放器第一次报错时自动切换为软解，并从当前位置继续。
     * 仅在 AUTO 模式且当前确实使用硬解时生效；「硬解」/「软解」严格按用户选择执行。
     */
    private fun tryAutoFallbackToSoftware(what: Int, extra: Int): Boolean {
        if (decodeMode != DecodeMode.AUTO || !currentPlayerUsesHardware || autoSoftFallback) return false
        val url = pendingUpstreamUrl
        val tk = pendingToken
        if (url.isNullOrBlank()) return false
        autoSoftFallback = true
        val pos = bestKnownPlaybackPositionMs()
        Log.w(TAG, "Hardware decode failed what=$what extra=$extra at ${pos}ms; AUTO fallback to software")
        Toast.makeText(this, "硬解失败，已自动切换为软解", Toast.LENGTH_SHORT).show()
        resetRecoveryState()
        pendingSeekAfterPrepareMs = if (pos > 0L) pos else -1L
        pendingSeekFromResumeMs = -1L
        lastKnownPositionMs = pos
        userPaused = false
        showLoading()
        recoveryHandler.postDelayed({
            if (!isFinishing && !isDestroyed) {
                startPlayback(url, tk)
            }
        }, 120L)
        return true
    }

    /**
     * Ijk 播放错误统一入口：不再"3 段 fallback 失败就放弃"，而是捕获当前位置后进入无限自动续播。
     * 真正的 URL 刷新 / 原片 range 兜底在下一次 [doRecoveryAttempt] 里做。
     */
    private fun handlePlaybackError(what: Int, extra: Int) {
        if (isFinishing || isDestroyed) return
        if (token.isBlank() || itemGuid.isBlank()) {
            hideLoading()
            Toast.makeText(this, getString(R.string.play_failed, what, extra), Toast.LENGTH_SHORT).show()
            return
        }
        val pos = if (recoveryTargetMs >= 0L) {
            recoveryTargetMs
        } else {
            bestKnownPlaybackPositionMs()
        }
        Log.e(TAG, "playback error what=$what extra=$extra at pos=${pos}ms -> auto recovery")
        scheduleRecovery(pos, "error($what/$extra)")
    }

    /**
     * 安排一次自动续播（无限重试，指数退避封顶 8s，直到恢复成功或用户退出播放页）。
     * 同一时间只允许一个恢复流程在跑（[recoveryPending]），避免 onError + onCompletion 并发触发。
     */
    private fun scheduleRecovery(positionMs: Long, reason: String) {
        if (isFinishing || isDestroyed) return
        if (token.isBlank() || itemGuid.isBlank()) {
            Log.w(TAG, "scheduleRecovery skipped: missing token/itemGuid ($reason)")
            return
        }
        // 已经在恢复流程中时固定沿用原目标，避免旧播放器的滞后 currentPosition 把目标拉回几秒前。
        val target = when {
            recoveryTargetMs >= 0L -> recoveryTargetMs
            positionMs > 0L -> positionMs
            else -> lastKnownPositionMs.coerceAtLeast(0L)
        }
        recoveryTargetMs = target
        if (recoveryPending) {
            Log.i(TAG, "scheduleRecovery($reason): already pending, keep target=${target}ms")
            return
        }
        recoveryPending = true
        wasRecovering = true
        val attemptNo = reconnectAttempt + 1
        // 第1次等 0.5s，之后 1s → 2s → 4s → 8s 封顶，之后一直每 8s 重试一次
        val delayMs = if (reconnectAttempt == 0) {
            500L
        } else {
            minOf(1000L shl minOf(reconnectAttempt - 1, 3), 8000L)
        }
        Log.w(TAG, "scheduleRecovery($reason): target=${target}ms attempt=$attemptNo delay=${delayMs}ms")
        showLoading(getString(R.string.player_resume_loading, attemptNo))
        if (attemptNo == 1) {
            Toast.makeText(this, R.string.player_resume_toast, Toast.LENGTH_SHORT).show()
        }
        recoveryHandler.removeCallbacksAndMessages(null)
        recoveryHandler.postDelayed({ doRecoveryAttempt() }, delayMs)
    }

    /**
     * 执行一次恢复尝试（IO 线程刷新地址，主线程重建播放器并 seek 回断点）。
     * 每次先向飞牛申请新的 play_link（新转码会话）；拿不到时退回原始文件 range 流；
     * 两条路都失败则安排下一次重试，不设上限。
     */
    private fun doRecoveryAttempt() {
        if (isFinishing || isDestroyed) {
            recoveryPending = false
            return
        }
        reconnectAttempt++
        val attemptNo = reconnectAttempt
        val target = recoveryTargetMs.coerceAtLeast(0L)
        val tk = token
        val item = itemGuid
        val mgSnapshot = mediaGuid
        val selOriginal = currentIsOriginal
        val selResolution = currentResolution.ifBlank { null }
        val selBitrate = currentBitrate.takeIf { it > 0L }
        val selVideoGuid = currentVideoGuid
        val selAudioGuid = currentAudioGuid
        val selSubtitleGuid = currentSubtitleGuid
        Log.i(TAG, "doRecoveryAttempt #$attemptNo target=${target}ms item=$item original=$selOriginal res=$selResolution bitrate=$selBitrate")
        thread(name = "player-recovery") {
            var resolved: NasApiClient.ResolvedPlay? = null
            var url: String? = null
            var recoveredMediaGuid: String? = null
            var playInfo: NasApiClient.PlayInfoState? = null

            // 路线1：重新向飞牛要一个新的 play_link（保留当前清晰度；原画请求内部会自动降级到最高可用档）
            if (tk.isNotBlank() && item.isNotBlank()) {
                resolved = runCatching {
                    NasApiClient.resolvePlayForSelection(
                        token = tk,
                        itemGuid = item,
                        isOriginal = selOriginal,
                        resolution = selResolution,
                        bitrate = selBitrate,
                        videoGuidOverride = selVideoGuid,
                        audioGuidOverride = selAudioGuid,
                        subtitleGuidOverride = selSubtitleGuid
                    )
                }.getOrNull()
                if (resolved == null && !selOriginal) {
                    Log.w(TAG, "doRecoveryAttempt #$attemptNo fixed quality failed, fallback to original-first")
                    resolved = runCatching {
                        NasApiClient.resolvePlayForSelection(
                            token = tk,
                            itemGuid = item,
                            isOriginal = true,
                            videoGuidOverride = selVideoGuid,
                            audioGuidOverride = selAudioGuid,
                            subtitleGuidOverride = selSubtitleGuid
                        )
                    }.getOrNull()
                }
                url = resolved?.url
            }
            // 路线2：拿不到新 play_link 时，退回原始文件 range 直读流
            if (url.isNullOrBlank()) {
                var mg = mgSnapshot
                if (mg.isBlank() && tk.isNotBlank() && item.isNotBlank()) {
                    playInfo = runCatching {
                        NasApiClient.fetchPlayInfoState(tk, item).getOrNull()
                    }.getOrNull()
                    mg = playInfo?.mediaGuid.orEmpty()
                }
                if (mg.isNotBlank()) {
                    recoveredMediaGuid = mg
                    url = NasApiClient.buildOriginalRangeUrl(mg)
                }
            }

            val finalResolved = resolved
            val finalUrl = url
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    recoveryPending = false
                    return@runOnUiThread
                }
                recoveryPending = false
                if (finalUrl.isNullOrBlank()) {
                    Log.w(TAG, "doRecoveryAttempt #$attemptNo failed: no playable url, will retry")
                    scheduleRecovery(target, "no-url")
                    return@runOnUiThread
                }
                if (finalResolved != null) {
                    applyResolvedPlay(finalResolved)
                } else {
                    // 路线2走原片 range 直读，本质也是原画，同步状态避免 UI/缓存 key 错位
                    currentIsOriginal = true
                    currentResolution = ""
                    currentBitrate = 0L
                }
                recoveredMediaGuid?.let { if (mediaGuid.isBlank()) mediaGuid = it }
                playInfo?.let { st ->
                    if (mediaGuid.isBlank()) mediaGuid = st.mediaGuid
                    if (currentVideoGuid == null) currentVideoGuid = st.videoGuid
                    if (currentAudioGuid == null) currentAudioGuid = st.audioGuid
                    if (currentSubtitleGuid == null) currentSubtitleGuid = st.subtitleGuid
                }
                Log.i(TAG, "doRecoveryAttempt #$attemptNo: new url=$finalUrl, seek to ${target}ms after prepare")
                pendingSeekAfterPrepareMs = target
                pendingSeekFromResumeMs = -1L
                lastKnownPositionMs = target
                startPlayback(finalUrl, tk)
            }
        }
    }

    /** 结束恢复状态（正常播完 / 切下一集 / 手动切换流时调用） */
    private fun resetRecoveryState() {
        recoveryHandler.removeCallbacksAndMessages(null)
        recoveryPending = false
        recoveryTargetMs = -1L
        reconnectAttempt = 0
        wasRecovering = false
    }

    /** 下一次 onPrepared 触发后立即 seek 到的位置；负数表示无 pending seek */
    @Volatile private var pendingSeekAfterPrepareMs: Long = -1L
    /** 本次 pending seek 是否是"从历史观看进度续播"（用于提示文案和接近片尾时从头播） */
    @Volatile private var pendingSeekFromResumeMs: Long = -1L

    private fun releasePlayer() {
        val p = mediaPlayer ?: return
        mediaPlayer = null
        // 心跳依赖 mediaPlayer 存活，释放时同步停掉
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        runCatching {
            p.setDisplay(null)
            p.stop()
        }
        runCatching { p.release() }
    }

    /**
     * 启动 15s 心跳。重复调用幂等（先清后排）。
     * 心跳本身在 [heartbeatRunnable]，每次发完自我续期。
     */
    private fun startHeartbeat() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        // 立即发一次（保证刚起播立刻保活），之后每 15s 一次
        heartbeatHandler.post(heartbeatRunnable)
    }

    /**
     * 发送一次播放心跳。在 IO 线程跑，失败仅记日志（不影响播放）。
     * 字段策略：拿到什么传什么；item_guid + ts + play_link 是必需的。
     */
    private fun sendPlayHeartbeat() {
        val player = mediaPlayer ?: return
        // 心跳/进度上报给飞牛服务端时，必须用原始上游 play_link，而不是本地代理地址
        val playLink = pendingUpstreamUrl ?: pendingPlayUrl ?: return
        if (token.isBlank() || itemGuid.isBlank()) return
        val posSec = (runCatching { player.currentPosition }.getOrNull() ?: 0L) / 1000L
        val tsSec = posSec.toInt().coerceAtLeast(0)

        // 捕获到本地避免并发修改
        val mGuid = mediaGuid.ifBlank { null }
        val vGuid = currentVideoGuid
        val aGuid = currentAudioGuid
        val sGuid = currentSubtitleGuid
        // 原画模式不向服务端伪造固定分辨率/码率，避免心跳上报的清晰度与实际流不一致
        val res = if (currentIsOriginal) null else currentResolution.ifBlank { null }
        val br = if (currentIsOriginal) null else currentBitrate.takeIf { it > 0L }
        val tk = token

        thread {
            NasApiClient.recordPlay(
                token = tk,
                itemGuid = itemGuid,
                ts = tsSec,
                playLink = playLink,
                mediaGuid = mGuid,
                videoGuid = vGuid,
                audioGuid = aGuid,
                subtitleGuid = sGuid,
                resolution = res,
                bitrate = br
            )
        }
    }

    /**
     * 自动联播下一集。
     *
     * 返回 true 表示已切到下一集并触发 [resolveAndPlay]；返回 false 表示没有下一集（队列为空 / 已是最后一集），
     * 调用方应自行决定后续（通常是 finish）。
     *
     * 重置全部播放会话状态：播放器、流缓存、fallback 阶段、seek、进度更新、overlay。
     */
    private fun playNextEpisodeIfAny(): Boolean {
        val guids = episodeGuids ?: return false
        val nextIdx = episodeIndex + 1
        if (nextIdx < 0 || nextIdx >= guids.size) return false

        val nextGuid = guids[nextIdx]
        val nextTitle = episodeTitles?.getOrNull(nextIdx).orEmpty()

        Log.i(TAG, "Auto-next episode: index=$nextIdx guid=$nextGuid title=$nextTitle")
        Toast.makeText(this, "下一集：${nextTitle.ifBlank { "第 ${nextIdx + 1} 集" }}", Toast.LENGTH_SHORT).show()

        // 推进队列指针
        episodeIndex = nextIdx
        itemGuid = nextGuid

        // 重置全部播放会话状态（参考 onDestroy / onResume 的释放路径）
        progressHandler.removeCallbacks(progressRunnable)
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        seekHandler.removeCallbacks(seekRunnable)
        resetRecoveryState()
        releasePlayer()
        stopHlsProxy()
        pendingPlayUrl = null
        pendingUpstreamUrl = null
        playbackCacheNonce = 0
        pendingSeekAfterPrepareMs = -1L
        pendingSeekFromResumeMs = -1L
        pendingSeekPosition = -1L
        lastKnownPositionMs = 0L
        lastKnownDurationMs = 0L
        cachedStreams = null
        mediaGuid = ""
        currentVideoGuid = null
        currentAudioGuid = null
        currentSubtitleGuid = null
        // 下一集若之前看过一部分，也从上次位置继续；音轨/字幕偏好保留（resolveAndPlay 里按新片源匹配）
        val nextWatched = episodeWatchedMs?.let { arr ->
            if (nextIdx in arr.indices) arr[nextIdx].coerceAtLeast(0L) else 0L
        } ?: 0L
        initialResumePositionMs = nextWatched
        // 清晰度（currentIsOriginal/currentResolution/currentBitrate）跨集保留，用户选了固定档就继续尝试该档；
        // 新片源没有该档时 resolveAndPlay 会回退到原画优先
        // currentSpeed 保留（用户期望连贯）
        userPaused = false
        // 新一集重新按「自动（硬解优先）」尝试硬解
        autoSoftFallback = false

        setOverlayVisible(true)
        scheduleOverlayHide()

        resolveAndPlay()
        return true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceHolder = holder
        tryStartPlayerIfReady()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceHolder = holder
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (surfaceHolder == holder) {
            surfaceHolder = null
        }
        releasePlayer()
    }

    override fun onPause() {
        super.onPause()
        runCatching { mediaPlayer?.pause() }
        // 暂停播放时停止心跳；onResume 时由 setOnPreparedListener 路径或这里恢复
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
    }

    override fun onResume() {
        super.onResume()
        // 若播放器仍存在并处于可播放状态，恢复心跳
        if (mediaPlayer != null && itemGuid.isNotBlank() && !pendingPlayUrl.isNullOrBlank()) {
            startHeartbeat()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // 任何按键都唤醒 overlay
        setOverlayVisible(true)
        scheduleOverlayHide()
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                handleSeek(event, true)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                handleSeek(event, false)
                return true
            }
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_DPAD_UP -> {
                showPlayerSettingsDialog()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                mediaPlayer?.let {
                    if (it.isPlaying) pausePlayback() else resumePlayback()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                mediaPlayer?.let {
                    if (!it.isPlaying) resumePlayback()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                mediaPlayer?.let {
                    if (it.isPlaying) pausePlayback()
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** 用户暂停：底部进度条和时间保持显示，不参与自动淡出，直到再次播放 */
    private fun pausePlayback() {
        val p = mediaPlayer ?: return
        userPaused = true
        overlayHandler.removeCallbacks(hideOverlayRunnable)
        setOverlayVisible(true)
        runCatching { p.pause() }
        Toast.makeText(this, "暂停", Toast.LENGTH_SHORT).show()
    }

    /** 用户恢复播放：恢复 overlay 的 3 秒自动隐藏 */
    private fun resumePlayback() {
        val p = mediaPlayer ?: return
        userPaused = false
        runCatching { p.start() }
        Toast.makeText(this, "继续播放", Toast.LENGTH_SHORT).show()
        scheduleOverlayHide()
    }

    private fun executeSeek() {
        val p = mediaPlayer ?: return
        if (pendingSeekPosition >= 0) {
            showLoading()
            p.seekTo(pendingSeekPosition)
            lastKnownPositionMs = pendingSeekPosition
            pendingSeekPosition = -1L
        }
        binding.seekOverlayText.visibility = android.view.View.GONE
    }

    private fun handleSeek(event: KeyEvent?, forward: Boolean) {
        val p = mediaPlayer ?: return
        if (pendingSeekPosition < 0) {
            originalPositionBeforeSeek = p.currentPosition
            pendingSeekPosition = originalPositionBeforeSeek
        }

        val repeat = event?.repeatCount ?: 0
        // v8: 分段加速 X1 -> X2 -> X4 -> X8，按得越久越快；不再显示加减秒数
        val multiplier = when {
            repeat >= 18 -> 8L
            repeat >= 10 -> 4L
            repeat >= 4 -> 2L
            else -> 1L
        }
        val stepMs = 10000L * multiplier

        val duration = p.duration
        val maxPosition = if (duration > 0L) duration else Long.MAX_VALUE
        if (forward) {
            pendingSeekPosition = Math.min(pendingSeekPosition + stepMs, maxPosition)
        } else {
            pendingSeekPosition = Math.max(pendingSeekPosition - stepMs, 0L)
        }

        val speedText = if (multiplier > 1) "  X${multiplier}" else ""
        val arrow = if (forward) "⏩" else "⏪"

        // 只显示将要跳到的目标时间 + 当前倍速（X2 / X4 / X8）
        binding.seekOverlayText.text =
            "${arrow} 跳到 ${formatTime(pendingSeekPosition)}${speedText}"
        binding.seekOverlayText.visibility = android.view.View.VISIBLE

        seekHandler.removeCallbacks(seekRunnable)
        seekHandler.postDelayed(seekRunnable, 500)
    }

    // ============================== 播放设置弹窗 ==============================
    // 顶部菜单 4 项：分辨率 / 音轨 / 字幕 / 倍速
    // 首次打开会拉一次 play/info + stream/list 以确定当前状态和可选项

    private fun showPlayerSettingsDialog() {
        if (token.isBlank() || itemGuid.isBlank()) {
            Toast.makeText(this, "无法打开设置", Toast.LENGTH_SHORT).show()
            return
        }
        showLoading()
        thread {
            // 1) 确保播放状态已知（首次进入 mediaGuid 可能为空）
            if (mediaGuid.isBlank()) {
                val infoResult = NasApiClient.fetchPlayInfoState(token, itemGuid)
                val state = infoResult.getOrNull()
                if (state == null) {
                    runOnUiThread {
                        hideLoading()
                        Toast.makeText(this, "获取播放信息失败", Toast.LENGTH_SHORT).show()
                    }
                    return@thread
                }
                mediaGuid = state.mediaGuid
                if (currentVideoGuid == null) currentVideoGuid = state.videoGuid
                if (currentAudioGuid == null) currentAudioGuid = state.audioGuid
                if (currentSubtitleGuid == null) currentSubtitleGuid = state.subtitleGuid
            }
            // 2) 获取流轨道列表（缓存）— stream/list 接口收的是 item_guid
            if (cachedStreams == null) {
                val streamResult = NasApiClient.fetchMediaStreams(token, itemGuid)
                cachedStreams = streamResult.getOrNull()
                // 失败不致命，弹窗仍能切分辨率/倍速，只是音轨字幕不可选
            }
            runOnUiThread {
                hideLoading()
                renderSettingsMenu()
            }
        }
    }

    private fun renderSettingsMenu() {
        val streams = cachedStreams
        val resLabel = if (currentIsOriginal) {
            "原画（自动）"
        } else {
            "${currentResolution} (${currentBitrate / 1000}kbps)"
        }
        val audioLabel = streams?.audioTracks?.find { it.guid == currentAudioGuid }?.displayLabel() ?: "默认"
        val subLabel = when {
            currentSubtitleGuid.isNullOrEmpty() -> "已关闭"
            else -> streams?.subtitleTracks?.find { it.guid == currentSubtitleGuid }?.displayLabel() ?: "默认"
        }
        val speedLabel = if (currentSpeed == 1.0f) "正常" else "${currentSpeed}×"

        val items = arrayOf(
            "分辨率：$resLabel",
            "音轨：$audioLabel",
            "字幕：$subLabel",
            "倍速：$speedLabel"
        )
        AlertDialog.Builder(this)
            .setTitle("播放设置")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showResolutionDialog()
                    1 -> showAudioDialog()
                    2 -> showSubtitleDialog()
                    3 -> showSpeedDialog()
                }
            }
            .show()
    }

    // -------- 分辨率 --------
    private fun showResolutionDialog() {
        if (mediaGuid.isBlank()) {
            Toast.makeText(this, "媒体信息缺失", Toast.LENGTH_SHORT).show()
            return
        }
        showLoading()
        thread {
            val result = NasApiClient.fetchQualities(token, mediaGuid)
            runOnUiThread {
                hideLoading()
                if (result.isFailure) {
                    Toast.makeText(this, "获取分辨率失败", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val qs = result.getOrNull().orEmpty()
                if (qs.isEmpty()) {
                    Toast.makeText(this, "没有可选分辨率", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                // 同分辨率取最高码率
                val best = linkedMapOf<String, NasApiClient.Quality>()
                qs.forEach { q -> if ((best[q.resolution]?.bitrate ?: -1L) < q.bitrate) best[q.resolution] = q }
                val display = best.values.sortedByDescending { it.bitrate }
                val labels = mutableListOf<String>()
                labels += if (currentIsOriginal) "原画（自动） ✓" else "原画（自动）"
                display.forEach { q ->
                    val tag = if (!currentIsOriginal && q.resolution == currentResolution) " ✓" else ""
                    labels += "${q.resolution} (${q.bitrate / 1000}kbps)$tag"
                }
                AlertDialog.Builder(this)
                    .setTitle("选择分辨率")
                    .setItems(labels.toTypedArray()) { _, idx ->
                        if (idx == 0) {
                            if (!currentIsOriginal) {
                                currentIsOriginal = true
                                currentResolution = ""
                                currentBitrate = 0L
                                Toast.makeText(this, "切换到 原画（自动）", Toast.LENGTH_SHORT).show()
                                reloadCurrentPlayback()
                            }
                        } else {
                            val sel = display[idx - 1]
                            val changed = currentIsOriginal ||
                                sel.resolution != currentResolution ||
                                sel.bitrate != currentBitrate
                            if (changed) {
                                currentIsOriginal = false
                                currentResolution = sel.resolution
                                currentBitrate = sel.bitrate
                                Toast.makeText(this, "切换到 ${sel.resolution}", Toast.LENGTH_SHORT).show()
                                reloadCurrentPlayback()
                            }
                        }
                    }
                    .show()
            }
        }
    }

    // -------- 音轨 --------
    private fun showAudioDialog() {
        val streams = cachedStreams
        if (streams == null || streams.audioTracks.isEmpty()) {
            Toast.makeText(this, "无可切换音轨", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = streams.audioTracks.map {
            val tag = if (it.guid == currentAudioGuid) " ✓" else ""
            "${it.displayLabel()}$tag"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择音轨")
            .setItems(labels) { _, idx ->
                val sel = streams.audioTracks[idx]
                preferredAudio = audioPref(sel)
                if (sel.guid != currentAudioGuid) {
                    currentAudioGuid = sel.guid
                    Toast.makeText(this, "切换音轨：${sel.displayLabel()}", Toast.LENGTH_SHORT).show()
                    reloadCurrentPlayback()
                }
            }
            .show()
    }

    // -------- 字幕 --------
    private fun showSubtitleDialog() {
        val streams = cachedStreams
        val subs = streams?.subtitleTracks.orEmpty()
        // 首项始终是"关闭字幕"
        val options = mutableListOf<Pair<String, String>>()  // label → guid（空串表关闭）
        options += "关闭字幕${if (currentSubtitleGuid.isNullOrEmpty()) " ✓" else ""}" to ""
        subs.forEach { s ->
            val tag = if (s.guid == currentSubtitleGuid) " ✓" else ""
            options += "${s.displayLabel()}$tag" to s.guid
        }
        if (options.size == 1) {
            Toast.makeText(this, "无可用字幕", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = options.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择字幕")
            .setItems(labels) { _, idx ->
                val newGuid = options[idx].second
                val oldGuid = currentSubtitleGuid ?: ""
                currentSubtitleGuid = newGuid
                if (newGuid.isBlank()) {
                    preferredSubtitle = null
                    preferredSubtitleOff = true
                } else {
                    val track = subs.firstOrNull { it.guid == newGuid }
                    preferredSubtitle = track?.let { subtitlePref(it) }
                    preferredSubtitleOff = false
                }
                if (newGuid != oldGuid) {
                    Toast.makeText(this, "切换字幕：${options[idx].first.removeSuffix(" ✓")}", Toast.LENGTH_SHORT).show()
                    reloadCurrentPlayback()
                }
            }
            .show()
    }

    // -------- 倍速（本地 IjkMediaPlayer.setSpeed，不重新拉流） --------
    private fun showSpeedDialog() {
        val rates = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = rates.map {
            val name = if (it == 1.0f) "正常 (1.0×)" else "${it}×"
            if (it == currentSpeed) "$name ✓" else name
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("播放倍速")
            .setItems(labels) { _, idx ->
                val rate = rates[idx]
                if (rate != currentSpeed) {
                    currentSpeed = rate
                    runCatching { mediaPlayer?.setSpeed(rate) }
                        .onFailure { Log.e(TAG, "setSpeed failed", it) }
                    Toast.makeText(this, "倍速：${if (rate == 1.0f) "正常" else "${rate}×"}", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    // 用当前播放会话状态重新拉 play_link 并重启播放器
    private fun reloadCurrentPlayback() {
        // 用户主动切分辨率/音轨/字幕时换一代缓存 key，避免复用旧轨道已预取的分段
        playbackCacheNonce++
        val tk = token
        val ig = itemGuid
        val mg = mediaGuid
        val isOriginal = currentIsOriginal
        val res = currentResolution.ifBlank { null }
        val br = currentBitrate.takeIf { it > 0L }
        val vGuid = currentVideoGuid
        val aGuid = currentAudioGuid
        val sGuid = currentSubtitleGuid
        showLoading()
        thread(name = "player-reload") {
            val resolved = if (mg.isNotBlank()) {
                NasApiClient.getPlayForSelection(
                    token = tk,
                    mediaGuid = mg,
                    videoGuid = vGuid,
                    audioGuid = aGuid,
                    subtitleGuid = sGuid,
                    isOriginal = isOriginal,
                    resolution = res,
                    bitrate = br
                )
            } else {
                NasApiClient.resolvePlayForSelection(
                    token = tk,
                    itemGuid = ig,
                    isOriginal = isOriginal,
                    resolution = res,
                    bitrate = br,
                    videoGuidOverride = vGuid,
                    audioGuidOverride = aGuid,
                    subtitleGuidOverride = sGuid
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (resolved == null || resolved.url.isBlank()) {
                    hideLoading()
                    Toast.makeText(this, "切换失败", Toast.LENGTH_SHORT).show()
                } else {
                    applyResolvedPlay(resolved)
                    restartAtCurrentPosition(resolved.url)
                    // 重启后需要恢复倍速（IjkMediaPlayer 重建后 speed 复位）
                    applySpeedAfterStart()
                }
            }
        }
    }

    /** 切换分辨率/音轨/字幕时重建播放器，并 seek 回当前播放位置（不从头开始） */
    private fun restartAtCurrentPosition(url: String) {
        val pos = if (recoveryTargetMs >= 0L) recoveryTargetMs else bestKnownPlaybackPositionMs()
        resetRecoveryState()
        pendingSeekAfterPrepareMs = if (pos > 0L) pos else -1L
        pendingSeekFromResumeMs = -1L
        lastKnownPositionMs = pos
        userPaused = false
        startPlayback(url, token)
    }

    // 重建播放器后，等 prepared 再把 setSpeed 应用上去
    private fun applySpeedAfterStart() {
        if (currentSpeed == 1.0f) return
        // setOnPreparedListener 已在 tryStartPlayerIfReady 设置；这里追加一次延迟设置兜底
        binding.root.postDelayed({
            runCatching { mediaPlayer?.setSpeed(currentSpeed) }
                .onFailure { Log.w(TAG, "delayed setSpeed failed", it) }
        }, 1500)
    }

    override fun onDestroy() {
        super.onDestroy()
        progressHandler.removeCallbacks(progressRunnable)
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        overlayHandler.removeCallbacks(hideOverlayRunnable)
        seekHandler.removeCallbacks(seekRunnable)
        recoveryHandler.removeCallbacksAndMessages(null)
        recoveryPending = false
        releasePlayer()
        stopHlsProxy()
        if (playerInitialized) {
            runCatching { IjkMediaPlayer.native_profileEnd() }
        }
    }

    // ============================== overlay 控制 ==============================

    private fun setOverlayVisible(visible: Boolean) {
        if (overlayVisible == visible) return
        overlayVisible = visible
        val targetAlpha = if (visible) 1f else 0f
        binding.bottomOverlay.animate().alpha(targetAlpha).setDuration(180).start()
    }

    private fun scheduleOverlayHide() {
        overlayHandler.removeCallbacks(hideOverlayRunnable)
        if (userPaused) return
        overlayHandler.postDelayed(hideOverlayRunnable, 3000)
    }

    private fun updateProgressOverlay() {
        val p = mediaPlayer ?: return
        val current = runCatching { p.currentPosition }.getOrDefault(0L).coerceAtLeast(0L)
        val total = runCatching { p.duration }.getOrDefault(0L).coerceAtLeast(0L)
        val playing = runCatching { p.isPlaying }.getOrDefault(false)
        if (total > 0) lastKnownDurationMs = total

        // 判断"续播是否真的成功"：新播放器已 seek 回断点并继续播放超过 1.5s
        // → 清零重试计数、清除恢复状态；这样长片多次断流也不会累积到某次"次数用尽"。
        val target = recoveryTargetMs
        if (target >= 0L) {
            val passedTarget = current >= target + 1500L || (total > 0L && current >= total - 1000L)
            if (playing && passedTarget) {
                Log.i(TAG, "Recovery succeeded at ${current}ms (target=${target}ms, attempts=$reconnectAttempt)")
                val notify = wasRecovering
                recoveryTargetMs = -1L
                reconnectAttempt = 0
                wasRecovering = false
                lastKnownPositionMs = current
                hideLoading()
                if (notify) {
                    Toast.makeText(this, R.string.player_recovered_toast, Toast.LENGTH_SHORT).show()
                }
            }
        } else if (current > 0L) {
            lastKnownPositionMs = current
        }

        // 拖拽/长按快进快退期间预览目标位置；恢复/续播 seek 完成前保持显示恢复目标，避免进度条跳回 0。
        val displayPos = when {
            pendingSeekPosition >= 0L -> pendingSeekPosition
            target >= 0L -> target
            else -> current
        }
        binding.currentTimeText.text = formatTime(displayPos)
        binding.totalTimeText.text = if (total > 0) formatTime(total) else "--:--"
        if (total > 0) {
            val progress = ((displayPos.toDouble() / total.toDouble()) * 1000).toInt().coerceIn(0, 1000)
            binding.playerProgress.progress = progress
        }
        // 进度条上叠加 HLS 磁盘预取代理当前已缓存的分段区间（原画/转码均按 playlist 的 EXTINF 时长映射）
        binding.playerProgress.cachedRanges = hlsProxy?.cachedTimeline()?.rangesPermille.orEmpty()
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%02d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }
}
