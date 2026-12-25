package ink.sunrui.feiniutv.network

import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 飞牛 HLS 本地代理（带磁盘预取缓存）。
 *
 * 背景：飞牛的 play_link（/v/media/{id}/preset.m3u8）是 VOD 型 HLS（通常 5s 一段），
 * 但用户侧实际是远程访问、链路不稳定。IjkPlayer 自带内存缓冲受限于 15MB（约 1 分钟），
 * 远程抖动较大时容易卡顿/断流。
 *
 * 本代理做三件事：
 *   1. 把 playlist 中每个分段的 URL 重写成 http://127.0.0.1:{port}/seg/{index}.ts；
 *   2. 后台单线程按顺序预取分段到磁盘（默认最多向前 300 段 ≈ 10 分钟 / 200MB），
 *      每个分段失败自动重试，直到会话停止；
 *   3. Ijk 请求分段时优先读本地缓存；未命中再同步回源下载并落盘，并支持 Range。
 *
 * 这样远程网络的抖动只影响"预取进度"，不直接卡正在播放的 Ijk；断流后 PlayerActivity
 * 重新申请 play_link 重建代理时，使用同一个 cacheKey 的磁盘缓存可立即复用。
 */
class HlsProxyServer(
    private val playlistUrl: String,
    private val token: String,
    private val cacheRootDir: File? = null,
    private val cacheKey: String = "default",
    private val prefetchAheadSegments: Int = 400,
    private val prefetchAheadMaxBytes: Long = 200L * 1024 * 1024
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    @Volatile private var port: Int = -1
    @Volatile private var prefetchThread: Thread? = null

    @Volatile private var sessionDir: File? = null
    @Volatile private var segments: List<Segment> = emptyList()
    @Volatile private var lastRewrittenPlaylist: String? = null
    @Volatile private var requestedIndex: Int = -1
    @Volatile private var prefetchIndex: Int = 0
    // 飞牛一次 play_link 的 HLS 会话约 100~120s 后过期，过期后分段返回 410 Gone。
    // 此时继续预取只会刷无用请求，等 PlayerActivity 续播创建新代理实例即可恢复。
    @Volatile private var upstreamGone: Boolean = false
    // 跨会话复用磁盘缓存前的校验状态：旧版本（V19 及之前）的缓存可能混入不同 play_link 会话的分段，
    // 分段边界可能错位重叠（播放时表现为一小段重复）。升级后先用 schema 清掉旧缓存；
    // 新会话首次命中已缓存分段时再回源对比该分段，不一致则清空整个会话缓存，避免新旧分段混拼。
    @Volatile private var reuseValidationPending: Boolean = false
    @Volatile private var reuseValidated: Boolean = false
    private val reuseValidationLock = Any()
    private val activeServeCount = AtomicInteger(0)
    private val segmentLocks = ConcurrentHashMap<Int, Any>()

    private data class Segment(val absoluteUrl: String, val durationMs: Long)

    /**
     * 当前磁盘预取缓存的时间轴快照，供播放器进度条展示"已缓存分段"。
     * rangesPermille 为合并后的闭区间 start..end，范围 0..1000，对应整条播放列表时长。
     */
    data class CachedTimeline(
        val rangesPermille: List<IntRange>,
        val totalDurationMs: Long,
        val cachedDurationMs: Long,
        val cachedBytes: Long,
        val cachedSegments: Int,
        val totalSegments: Int
    ) {
        companion object {
            val EMPTY = CachedTimeline(emptyList(), 0L, 0L, 0L, 0, 0)
        }
    }

    @Volatile private var cachedTimelineSnapshot: CachedTimeline = CachedTimeline.EMPTY
    private val cacheStateLock = Any()
    private var cachedFlags: BooleanArray = BooleanArray(0)
    private var cachedBytesTotal: Long = 0L

    fun cachedTimeline(): CachedTimeline = cachedTimelineSnapshot

    fun start(): String {
        if (running.get()) {
            return playlistEntryUrl()
        }
        val socket = ServerSocket(0)
        serverSocket = socket
        port = socket.localPort
        sessionDir = prepareSessionDir()
        reuseValidationPending = sessionDir?.listFiles()
            ?.any { it.isFile && it.name.startsWith("seg_") && it.length() > 0 } == true
        reuseValidated = false
        running.set(true)

        thread(name = "hls-proxy-$port", isDaemon = true) {
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                thread(name = "hls-req-$port", isDaemon = true) { handleClient(client) }
            }
        }
        prefetchThread = thread(name = "hls-prefetch-$port", isDaemon = true) { prefetchLoop() }

        Log.i(
            TAG,
            "started port=$port cacheDir=${sessionDir?.absolutePath} cacheKey=$cacheKey " +
                "aheadSegments=$prefetchAheadSegments aheadMaxBytes=$prefetchAheadMaxBytes " +
                "cachedFiles=${sessionDir?.listFiles()?.size ?: 0}"
        )
        return playlistEntryUrl()
    }

    fun playlistEntryUrl(): String = "http://127.0.0.1:$port/playlist.m3u8"

    fun proxyUrlFor(upstream: String): String = toLocalProxyLine(upstream)

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        prefetchThread?.interrupt()
        prefetchThread = null
        Log.i(TAG, "stopped port=$port")
    }

    // ============================== 本地缓存目录管理 ==============================

    private fun prepareSessionDir(): File? {
        val root = cacheRootDir ?: return null
        if (!root.exists()) root.mkdirs()
        val dir = File(root, md5Hex(cacheKey))
        if (!dir.exists()) dir.mkdirs()
        // 缓存 schema 升级：清掉旧版本留下的、可能跨会话混拼的分段缓存
        val schemaFile = File(dir, CACHE_SCHEMA_FILE)
        val schemaOk = runCatching { schemaFile.exists() && schemaFile.readText().trim() == CACHE_SCHEMA_VERSION }.getOrDefault(false)
        if (!schemaOk) {
            var removed = 0
            dir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.startsWith("seg_") || f.name.contains(".part"))) {
                    if (runCatching { f.delete() }.getOrDefault(false)) removed++
                }
            }
            runCatching { schemaFile.writeText(CACHE_SCHEMA_VERSION) }
            if (removed > 0) Log.i(TAG, "cache schema upgraded to $CACHE_SCHEMA_VERSION, cleared $removed legacy segment files")
        }
        // 清掉上次异常退出留下的临时文件
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.contains(".part")) {
                runCatching { f.delete() }
            }
        }
        trimRootCache(root, keepDir = dir)
        touchSessionDir(dir)
        return dir
    }

    private fun touchSessionDir(dir: File? = sessionDir) {
        runCatching { dir?.setLastModified(System.currentTimeMillis()) }
    }

    /** 跨会话磁盘缓存上限：LRU 删除最久未用的旧会话目录 */
    private fun trimRootCache(root: File, keepDir: File) {
        try {
            val others = root.listFiles()
                ?.filter { it.isDirectory && it.absolutePath != keepDir.absolutePath }
                ?.sortedBy { it.lastModified() }
                ?: return
            if (others.isEmpty()) return
            var total = calcDirSize(keepDir)
            others.forEach { total += calcDirSize(it) }
            if (total <= MAX_TOTAL_CACHE_BYTES) return
            for (d in others) {
                if (total <= MAX_TOTAL_CACHE_BYTES) break
                val size = calcDirSize(d)
                deleteRecursive(d)
                total -= size
                Log.i(TAG, "cache LRU evicted ${d.name} bytes=$size")
            }
        } catch (e: Exception) {
            Log.w(TAG, "trimRootCache error: ${e.message}")
        }
    }

    private fun calcDirSize(dir: File): Long {
        var total = 0L
        dir.listFiles()?.forEach { f ->
            total += if (f.isDirectory) calcDirSize(f) else f.length()
        }
        return total
    }

    private fun deleteRecursive(f: File) {
        if (f.isDirectory) {
            f.listFiles()?.forEach { deleteRecursive(it) }
        }
        runCatching { f.delete() }
    }

    private fun segmentFileName(index: Int): String = String.format(Locale.US, "seg_%05d.ts", index)

    private fun segmentFile(index: Int): File? {
        val dir = sessionDir ?: return null
        return File(dir, segmentFileName(index))
    }

    /** 当前请求位置之后已缓存的字节数（用于限制预取窗口大小） */
    private fun cachedWindowBytes(baseIndex: Int): Long {
        val dir = sessionDir ?: return 0L
        val list = segments
        val end = minOf(list.size, baseIndex + prefetchAheadSegments)
        var total = 0L
        for (i in baseIndex until end) {
            val f = File(dir, segmentFileName(i))
            if (f.exists()) total += f.length()
        }
        return total
    }

    // 说明：会话内不再主动删除已下载分段（整集约 50MB，远低于 200MB 预取上限）。
    // 这样即使 NAS 会话过期导致后续分段 410、PlayerActivity 续播重建代理，已缓存的前半段仍可直接复用。
    // 跨会话的容量控制统一由 trimRootCache() 的 512MB LRU 完成。

    // ============================== HTTP 服务 ==============================

    private fun handleClient(client: Socket) {
        client.use { socket ->
            try {
                val input = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val output = socket.getOutputStream()

                val requestLine = input.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    writeSimple(output, 400, "Bad Request")
                    return
                }

                val method = parts[0].uppercase()
                val headers = mutableMapOf<String, String>()
                var line: String?
                do {
                    line = input.readLine()
                    if (!line.isNullOrEmpty()) {
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val key = line.substring(0, idx).trim().lowercase()
                            val value = line.substring(idx + 1).trim()
                            headers[key] = value
                        }
                    }
                } while (line != null && line.isNotEmpty())

                val path = parts[1]
                when {
                    path.startsWith("/playlist.m3u8") -> {
                        Log.i(TAG, "client GET playlist range=${headers["range"]}")
                        servePlaylist(output)
                    }
                    path.startsWith("/seg/") -> {
                        val idx = path.removePrefix("/seg/").substringBefore("?").substringBefore(".").toIntOrNull()
                        if (idx == null) {
                            writeSimple(output, 400, "Bad segment index")
                            return
                        }
                        serveSegment(output, idx, method, headers)
                    }
                    path.startsWith("/proxy") -> {
                        val encoded = extractQueryParam(path, "u")
                        if (encoded.isBlank()) {
                            writeSimple(output, 400, "Missing upstream url")
                            return
                        }
                        val upstream = URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
                        serveUpstream(output, upstream, method, headers)
                    }
                    else -> writeSimple(output, 404, "Not Found")
                }
            } catch (e: IOException) {
                // 播放器 seek/重建/切段时会主动断开旧连接，属于正常现象
                Log.d(TAG, "client disconnected: ${e.message}")
            } catch (e: Throwable) {
                Log.e(TAG, "handleClient fatal: ${e.javaClass.simpleName}: ${e.message}")
                runCatching { writeSimple(socket.getOutputStream(), 502, "Proxy failure") }
            }
        }
    }

    private fun servePlaylist(output: OutputStream) {
        val rewritten = loadRewrittenPlaylist() ?: run {
            Log.w(TAG, "playlist fetch failed and no cache: $playlistUrl")
            writeSimple(output, 502, "Playlist fetch failed")
            return
        }
        val body = rewritten.toByteArray(StandardCharsets.UTF_8)
        writeHeaders(output, 200, "application/x-mpegURL", body.size.toLong(), isPlaylist = true)
        output.write(body)
        output.flush()
    }

    private fun loadRewrittenPlaylist(): String? {
        val raw = fetchText(playlistUrl)
        if (raw != null) {
            val (rewritten, list) = parseAndRewrite(raw)
            updateSegments(list)
            lastRewrittenPlaylist = rewritten
            Log.i(TAG, "playlist loaded segments=${list.size} rewrittenLength=${rewritten.length}")
            return rewritten
        }
        // 远程临时不可达时，若之前拿到过 playlist，继续提供旧列表，让已预取的分段先播
        val cached = lastRewrittenPlaylist
        if (cached != null) {
            Log.w(TAG, "playlist upstream failed, serving last cached playlist")
            return cached
        }
        return null
    }

    private fun parseAndRewrite(raw: String): Pair<String, List<Segment>> {
        val list = mutableListOf<Segment>()
        val sb = StringBuilder()
        var pendingDurationMs = 0L
        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            if (trimmed.startsWith("#EXTINF:", ignoreCase = true)) {
                pendingDurationMs = parseExtinfDurationMs(trimmed)
                sb.append(trimmed).append("\r\n")
                return@forEach
            }
            if (!trimmed.startsWith("#")) {
                val absolute = resolveAbsolute(playlistUrl, trimmed)
                if (absolute.contains(".m3u8", ignoreCase = true)) {
                    // 嵌套 playlist 不预取，直接交给通用代理并重写
                    sb.append(toLocalProxyLine(absolute)).append("\r\n")
                } else {
                    val idx = list.size
                    list.add(Segment(absolute, pendingDurationMs))
                    pendingDurationMs = 0L
                    sb.append("http://127.0.0.1:").append(port).append("/seg/").append(idx).append(".ts\r\n")
                }
            } else {
                sb.append(rewriteTagUriAttributes(trimmed, playlistUrl)).append("\r\n")
            }
        }
        return sb.toString() to list
    }

    private fun parseExtinfDurationMs(line: String): Long {
        return try {
            val sec = line.substringAfter(':', "").substringBefore(',').trim().toDoubleOrNull() ?: 0.0
            (sec * 1000.0).toLong().coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        }
    }

    // ============================== 缓存进度快照 ==============================

    /** playlist 刷新后重建分段列表 + 磁盘已有缓存标记（跨代理重建复用缓存时也能正确显示）。 */
    private fun updateSegments(list: List<Segment>) {
        synchronized(cacheStateLock) {
            segments = list
            val dir = sessionDir
            if (dir != null && list.isNotEmpty()) {
                // 分段数量/时长结构变化说明服务端切分方式变了，旧缓存不能再按 index 复用
                var sigHash = 1L
                for (s in list) sigHash = 31L * sigHash + s.durationMs
                val sig = "${list.size}:$sigHash"
                val metaFile = File(dir, PLAYLIST_META_FILE)
                val oldSig = if (metaFile.exists()) runCatching { metaFile.readText().trim() }.getOrNull() else null
                if (oldSig != null && oldSig != sig) {
                    val removed = clearSegmentFiles(dir)
                    reuseValidationPending = false
                    reuseValidated = true
                    prefetchIndex = 0
                    Log.w(TAG, "playlist signature changed old=$oldSig new=$sig, cleared $removed cached segments")
                }
                if (oldSig != sig) runCatching { metaFile.writeText(sig) }
            }
            val flags = BooleanArray(list.size)
            var bytes = 0L
            if (dir != null) {
                for (i in list.indices) {
                    val f = File(dir, segmentFileName(i))
                    if (f.exists() && f.length() > 0) {
                        flags[i] = true
                        bytes += f.length()
                    }
                }
            }
            cachedFlags = flags
            cachedBytesTotal = bytes
            rebuildCachedTimelineLocked()
        }
    }

    private fun clearSegmentFiles(dir: File): Int {
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.startsWith("seg_") || f.name.contains(".part") || f.name.startsWith("validate-"))) {
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            }
        }
        return removed
    }

    private fun markSegmentCached(index: Int, size: Long) {
        synchronized(cacheStateLock) {
            if (index !in cachedFlags.indices || cachedFlags[index]) return
            cachedFlags[index] = true
            cachedBytesTotal += size.coerceAtLeast(0L)
            rebuildCachedTimelineLocked()
        }
    }

    /** 调用方需持有 cacheStateLock。 */
    private fun rebuildCachedTimelineLocked() {
        val list = segments
        if (list.isEmpty()) {
            cachedTimelineSnapshot = CachedTimeline.EMPTY
            return
        }
        var totalMs = 0L
        for (s in list) {
            totalMs += if (s.durationMs > 0L) s.durationMs else DEFAULT_SEGMENT_DURATION_MS
        }
        if (totalMs <= 0L) {
            cachedTimelineSnapshot = CachedTimeline.EMPTY
            return
        }

        val ranges = mutableListOf<IntRange>()
        var cumulativeMs = 0L
        var runStartMs = -1L
        var runEndMs = 0L
        var cachedMs = 0L
        var cachedCount = 0

        fun flushRun(endMs: Long) {
            if (runStartMs < 0L) return
            val start = ((runStartMs * 1000L) / totalMs).toInt().coerceIn(0, 999)
            val end = ((endMs * 1000L) / totalMs).toInt().coerceIn(start + 1, 1000)
            // 与上一段紧邻则合并，避免视觉上的 1‰ 缝隙
            if (ranges.isNotEmpty() && start <= ranges.last().last + 1) {
                ranges[ranges.size - 1] = ranges.last().first..maxOf(ranges.last().last, end)
            } else {
                ranges.add(start..end)
            }
        }

        for (i in list.indices) {
            val dur = if (list[i].durationMs > 0L) list[i].durationMs else DEFAULT_SEGMENT_DURATION_MS
            val startMs = cumulativeMs
            cumulativeMs += dur
            val isCached = i < cachedFlags.size && cachedFlags[i]
            if (isCached) {
                cachedMs += dur
                cachedCount++
                if (runStartMs < 0L) runStartMs = startMs
                runEndMs = cumulativeMs
            } else if (runStartMs >= 0L) {
                flushRun(runEndMs)
                runStartMs = -1L
            }
        }
        flushRun(runEndMs)

        cachedTimelineSnapshot = CachedTimeline(
            rangesPermille = ranges,
            totalDurationMs = totalMs,
            cachedDurationMs = cachedMs,
            cachedBytes = cachedBytesTotal,
            cachedSegments = cachedCount,
            totalSegments = list.size
        )
    }

    private fun serveSegment(
        output: OutputStream,
        index: Int,
        method: String,
        requestHeaders: Map<String, String>
    ) {
        val list = segments
        if (index !in list.indices) {
            Log.w(TAG, "serveSegment index=$index out of range size=${list.size}")
            writeSimple(output, 404, "Segment not found")
            return
        }
        if (index > requestedIndex) {
            requestedIndex = index
        }

        val dir = sessionDir
        if (dir == null) {
            // 没有配置缓存目录时退化为直接透传
            serveUpstream(output, list[index].absoluteUrl, method, requestHeaders)
            return
        }

        var file = segmentFile(index)
        if (file != null && file.exists() && file.length() > 0) {
            if (reuseValidationPending && !reuseValidated) {
                ensureReuseValidated(index)
                file = segmentFile(index)
            }
            if (file != null && file.exists() && file.length() > 0) {
                markSegmentCached(index, file.length())
                touchSessionDir(dir)
                serveLocalFile(output, file, method, requestHeaders)
                return
            }
        }

        activeServeCount.incrementAndGet()
        try {
            Log.i(TAG, "segment $index cache miss (requested=$requestedIndex) -> sync fetch")
            val ok = downloadSegment(index, maxAttempts = 2)
            if (ok) {
                // 播放器主动 seek 到新位置并成功缓存时，把预取游标推进到它后面，避免预取还在旧位置补洞
                if (index >= prefetchIndex) {
                    prefetchIndex = index + 1
                }
            }
            file = segmentFile(index)
            if (ok && file != null && file.exists() && file.length() > 0) {
                serveLocalFile(output, file, method, requestHeaders)
            } else {
                Log.w(TAG, " segment $index sync fetch failed")
                writeSimple(output, 502, "Segment fetch failed")
            }
        } finally {
            activeServeCount.decrementAndGet()
        }
    }

    private fun serveLocalFile(
        output: OutputStream,
        file: File,
        method: String,
        requestHeaders: Map<String, String>
    ) {
        val total = file.length()
        if (total <= 0L) {
            writeSimple(output, 503, "Empty segment")
            return
        }
        var start = 0L
        var end = total - 1
        var partial = false
        val range = requestHeaders["range"]
        if (!range.isNullOrBlank() && range.startsWith("bytes=")) {
            try {
                val spec = range.removePrefix("bytes=").substringBefore(",")
                val s = spec.substringBefore("-").trim()
                val e = spec.substringAfter("-", "").trim()
                if (s.isEmpty()) {
                    val suffix = e.toLong()
                    start = maxOf(0L, total - suffix)
                    end = total - 1
                } else {
                    start = s.toLong()
                    end = if (e.isEmpty()) total - 1 else minOf(e.toLong(), total - 1)
                }
                if (start in 0 until total && end >= start) {
                    partial = true
                } else {
                    writeSimple(output, 416, "Range Not Satisfiable")
                    return
                }
            } catch (_: Exception) {
                start = 0L
                end = total - 1
                partial = false
            }
        }

        val length = end - start + 1
        val code = if (partial) 206 else 200
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(if (partial) " Partial Content" else " OK").append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Type: video/mp2t\r\n")
        sb.append("Content-Length: ").append(length).append("\r\n")
        if (partial) {
            sb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(total).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.UTF_8))

        if (method != "HEAD") {
            FileInputStream(file).use { fis ->
                fis.channel.position(start)
                val buf = ByteArray(32 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = fis.read(buf, 0, toRead)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    remaining -= n
                }
            }
        }
        output.flush()
    }

    // ============================== 后台预取 ==============================

    private fun prefetchLoop() {
        Log.i(TAG, "prefetch loop started")
        while (running.get()) {
            try {
                val list = segments
                val dir = sessionDir
                if (list.isEmpty() || dir == null) {
                    Thread.sleep(200)
                    continue
                }
                // 不再因为前台有分段请求就让路：否则播放器连续取段时预取线程会被一直饿死，
                // 预取进度永远追不上播放进度。分段级锁会保证同一下标只下载一次。
                // 注意：不要根据 requestedIndex 跳转预取游标 —— Ijk read_thread 会激进预读，
                // 网络抖动时可能直接跳到很远的分段，跳过去会在磁盘缓存里留下空洞。
                val req = requestedIndex
                val base = if (req >= 0) req else 0
                if (upstreamGone) {
                    Thread.sleep(1000)
                    continue
                }
                if (prefetchIndex >= list.size) {
                    Thread.sleep(400)
                    continue
                }
                if (prefetchIndex - base >= prefetchAheadSegments) {
                    Thread.sleep(500)
                    continue
                }
                val f = segmentFile(prefetchIndex)
                if (f != null && f.exists() && f.length() > 0) {
                    prefetchIndex++
                    continue
                }
                if (cachedWindowBytes(prefetchIndex) >= prefetchAheadMaxBytes) {
                    Thread.sleep(800)
                    continue
                }

                val idx = prefetchIndex
                val ok = downloadSegment(idx, maxAttempts = 2)
                if (ok) {
                    prefetchIndex = idx + 1
                    if (idx % 20 == 0 || idx == list.size - 1) {
                        val f2 = segmentFile(idx)
                        Log.i(
                            TAG,
                            "prefetch progress idx=$idx/${list.size} segKB=${(f2?.length() ?: 0L) / 1024} " +
                                "windowMB=${cachedWindowBytes(idx) / (1024 * 1024)}"
                        )
                    }
                } else {
                    Log.w(TAG, "prefetch failed at idx=$idx, will retry")
                    Thread.sleep(2000)
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "prefetchLoop error: ${e.javaClass.simpleName}: ${e.message}")
                    runCatching { Thread.sleep(1500) }
                }
            }
        }
        Log.i(TAG, "prefetch loop stopped")
    }

    /**
     * 下载单个分段到磁盘缓存（带同一分段去重锁）。
     * 成功返回 true；调用方（预取线程/同步请求）各自决定失败后的处理。
     */
    private fun ensureReuseValidated(index: Int) {
        synchronized(reuseValidationLock) {
            if (!reuseValidationPending || reuseValidated) return
            reuseValidated = true
            val dir = sessionDir ?: return
            val list = segments
            if (index !in list.indices) return
            val cached = segmentFile(index) ?: return
            if (!cached.exists() || cached.length() <= 0) return
            val tmp = File(dir, "validate-${index}-${System.nanoTime()}.part")
            val ok = downloadToTemp(index, tmp)
            if (!ok) {
                runCatching { tmp.delete() }
                // 回源失败（网络抖动/会话过期）时不惩罚本地缓存，先用旧缓存保证能播
                Log.w(TAG, "cache reuse validation skipped (upstream unavailable) index=$index")
                return
            }
            val same = tmp.length() == cached.length() && filesEqual(tmp, cached)
            if (same) {
                runCatching { tmp.delete() }
                Log.i(TAG, "cache reuse validated index=$index bytes=${cached.length()}")
                return
            }
            Log.w(
                TAG,
                "cache reuse mismatch index=$index cachedBytes=${cached.length()} upstreamBytes=${tmp.length()} " +
                    "-> clear mixed session cache"
            )
            clearSegmentFiles(dir)
            if (cached.exists()) cached.delete()
            if (!tmp.renameTo(cached)) {
                runCatching { tmp.delete() }
            }
            prefetchIndex = index + 1
            touchSessionDir(dir)
            updateSegments(list)
            Log.i(TAG, "cache cleared and reseeded at index=$index bytes=${cached.length()}")
        }
    }

    private fun filesEqual(a: File, b: File): Boolean {
        if (a.length() != b.length()) return false
        return try {
            FileInputStream(a).use { fa ->
                FileInputStream(b).use { fb ->
                    val ba = ByteArray(32 * 1024)
                    val bb = ByteArray(32 * 1024)
                    while (true) {
                        val na = fa.read(ba)
                        val nb = fb.read(bb)
                        if (na != nb) return false
                        if (na <= 0) return true
                        for (i in 0 until na) {
                            if (ba[i] != bb[i]) return false
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    true
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** 校验用途：把指定分段回源下载到临时文件（不触碰缓存目录里的正式分段） */
    private fun downloadToTemp(index: Int, tmp: File): Boolean {
        val list = segments
        if (index !in list.indices) return false
        val url = list[index].absoluteUrl
        var attempt = 0
        while (attempt < 2 && running.get()) {
            attempt++
            var conn: HttpURLConnection? = null
            try {
                conn = openUpstreamConnection(url, "GET", emptyMap(), false)
                val code = conn.responseCode
                if (code == 410) {
                    upstreamGone = true
                    Log.w(TAG, "validate segment $index HTTP 410 Gone -> session expired")
                    return false
                }
                if (code !in 200..299) {
                    Log.w(TAG, "validate segment $index HTTP $code attempt=$attempt")
                } else {
                    val expected = responseContentLength(conn)
                    var total = 0L
                    if (tmp.exists()) tmp.delete()
                    conn.inputStream.use { ins ->
                        FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (running.get()) {
                                val n = ins.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                total += n
                            }
                            out.flush()
                        }
                    }
                    if (!running.get()) throw IOException("proxy stopped")
                    if (total > 0L && (expected <= 0L || total == expected)) return true
                    throw IOException("incomplete validate total=$total expected=$expected")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "validate segment $index error attempt=$attempt: ${e.javaClass.simpleName}: ${e.message}")
                runCatching { if (tmp.exists()) tmp.delete() }
            } finally {
                runCatching { conn?.disconnect() }
            }
            if (attempt < 2 && running.get()) {
                try {
                    Thread.sleep(300L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        return false
    }

    private fun downloadSegment(index: Int, maxAttempts: Int): Boolean {
        val dir = sessionDir ?: return false
        val list = segments
        if (index !in list.indices) return false
        val target = segmentFile(index) ?: return false
        if (target.exists() && target.length() > 0) {
            markSegmentCached(index, target.length())
            return true
        }
        val lock = segmentLocks.getOrPut(index) { Any() }
        synchronized(lock) {
            if (!running.get()) return false
            if (upstreamGone) return false
            if (target.exists() && target.length() > 0) {
                markSegmentCached(index, target.length())
                return true
            }
            val url = list[index].absoluteUrl
            val tmpName = "${segmentFileName(index)}.part-${Thread.currentThread().id}-${System.nanoTime()}"
            val tmp = File(dir, tmpName)
            var attempt = 0
            while (attempt < maxAttempts && running.get()) {
                attempt++
                try {
                    val conn = openUpstreamConnection(url, "GET", emptyMap(), false)
                    try {
                        val code = conn.responseCode
                        if (code == 410) {
                            // 会话过期，后续分段全部 410；停止预取，等待续播重建新代理
                            upstreamGone = true
                            Log.w(TAG, "segment $index HTTP 410 Gone -> session expired, stop prefetch until recovery")
                            return false
                        } else if (code !in 200..299) {
                            Log.w(TAG, "segment $index HTTP $code attempt=$attempt/$maxAttempts")
                        } else {
                            val expected = responseContentLength(conn)
                            val input = conn.inputStream
                            var total = 0L
                            input.use { ins ->
                                FileOutputStream(tmp).use { out ->
                                    val buf = ByteArray(32 * 1024)
                                    while (running.get()) {
                                        val n = ins.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                        total += n
                                    }
                                    out.flush()
                                }
                            }
                            if (!running.get()) throw IOException("proxy stopped")
                            if (total <= 0L || (expected > 0L && total != expected)) {
                                throw IOException("incomplete segment total=$total expected=$expected")
                            }
                            if (target.exists()) target.delete()
                            if (tmp.renameTo(target)) {
                                touchSessionDir(dir)
                                markSegmentCached(index, target.length())
                                Log.d(TAG, "segment $index cached bytes=$total attempt=$attempt")
                                return true
                            } else {
                                throw IOException("rename failed")
                            }
                        }
                    } finally {
                        runCatching { conn.disconnect() }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "segment $index download error attempt=$attempt/$maxAttempts: ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    if (tmp.exists()) runCatching { tmp.delete() }
                }
                if (attempt < maxAttempts && running.get()) {
                    try {
                        Thread.sleep(400L * attempt)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }
        return false
    }

    // ============================== 兼容旧逻辑：嵌套 playlist / range 透传 ==============================

    private fun serveUpstream(output: OutputStream, upstream: String, method: String, requestHeaders: Map<String, String>) {
        var conn: HttpURLConnection? = null
        try {
            conn = openUpstreamConnection(upstream, method, requestHeaders, forceRangeStart = false)
            var code = conn.responseCode
            if (code == 416 && isRangeEndpoint(upstream)) {
                Log.w(TAG, "upstream 416; retrying with Range bytes=0- upstream=$upstream")
                conn.disconnect()
                conn = openUpstreamConnection(upstream, method, requestHeaders, forceRangeStart = true)
                code = conn.responseCode
            }

            Log.d(TAG, "upstream response method=$method code=$code upstream=$upstream ctype=${conn.contentType} reqRange=${requestHeaders["range"]}")
            if (method == "HEAD") {
                writeProxyHeaders(output, code, conn)
                output.flush()
                return
            }

            val stream: InputStream = try {
                if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            } catch (e: Exception) {
                Log.e(TAG, "open upstream stream failed code=$code upstream=$upstream", e)
                writeSimple(output, 502, "Upstream stream failure")
                return
            }

            val contentType = conn.contentType ?: "application/octet-stream"
            if (code in 200..299 && isPlaylist(upstream, contentType)) {
                val raw = BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
                val (rewritten, _) = parseAndRewrite(raw)
                val body = rewritten.toByteArray(StandardCharsets.UTF_8)
                writeHeaders(output, 200, "application/x-mpegURL", body.size.toLong(), isPlaylist = true)
                output.write(body)
                output.flush()
                return
            }

            writeProxyHeaders(output, code, conn)
            stream.use { ins ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
            }
            output.flush()
        } catch (e: Exception) {
            Log.e(TAG, "serveUpstream fatal upstream=$upstream method=$method", e)
            writeSimple(output, 502, "Upstream failure")
        } finally {
            conn?.disconnect()
        }
    }

    private fun rewriteTagUriAttributes(tagLine: String, sourceUrl: String): String {
        if (!tagLine.contains("URI=\"")) return tagLine
        return URI_ATTR_REGEX.replace(tagLine) { m ->
            val uri = m.groupValues[1]
            val absolute = resolveAbsolute(sourceUrl, uri)
            "URI=\"${toLocalProxyLine(absolute)}\""
        }
    }

    private fun isPlaylist(url: String, contentType: String): Boolean {
        val lowerType = contentType.lowercase()
        return url.lowercase().contains(".m3u8") ||
            lowerType.contains("application/vnd.apple.mpegurl") ||
            lowerType.contains("application/x-mpegurl")
    }

    /**
     * 兼容 Android 4.4（API 19）：HttpURLConnection.getContentLengthLong() 是 API 24 才有的方法，
     * 旧系统直接调用会抛 NoSuchMethodError。这里优先读响应头，再退回 int 版 contentLength。
     */
    private fun responseContentLength(conn: HttpURLConnection): Long {
        val header = try {
            conn.getHeaderField("Content-Length")
        } catch (_: Throwable) {
            null
        }
        header?.trim()?.toLongOrNull()?.let { return it }
        return try {
            conn.contentLength.toLong()
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun fetchText(url: String): String? {
        var attempt = 0
        while (attempt < 2) {
            attempt++
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = PLAYLIST_READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                    if (token.isNotBlank()) {
                        setRequestProperty("Authorization", token)
                    }
                    setRequestProperty("cookie", "mode=relay")
                    setRequestProperty("x-trim-client", "web")
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Accept-Encoding", "identity")
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                if (code in 200..299 && stream != null) {
                    return BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
                }
                Log.w(TAG, "fetchText non-2xx code=$code attempt=$attempt url=$url")
            } catch (e: Exception) {
                Log.w(TAG, "fetchText error attempt=$attempt url=$url: ${e.message}")
            } finally {
                runCatching { conn?.disconnect() }
            }
            if (attempt < 2 && running.get()) {
                try {
                    Thread.sleep(400L)
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }
        return null
    }

    private fun openUpstreamConnection(
        upstream: String,
        method: String,
        requestHeaders: Map<String, String>,
        forceRangeStart: Boolean
    ): HttpURLConnection {
        val reqMethod = if (method == "HEAD") "HEAD" else "GET"
        return (URL(upstream).openConnection() as HttpURLConnection).apply {
            requestMethod = reqMethod
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", token)
            }
            setRequestProperty("cookie", "mode=relay")
            setRequestProperty("x-trim-client", "web")
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Encoding", "identity")
            val incomingRange = requestHeaders["range"]
            when {
                forceRangeStart -> setRequestProperty("Range", "bytes=0-")
                !incomingRange.isNullOrBlank() -> setRequestProperty("Range", incomingRange)
            }
            requestHeaders["if-range"]?.let { setRequestProperty("If-Range", it) }
            requestHeaders["user-agent"]?.let { setRequestProperty("User-Agent", it) }
            instanceFollowRedirects = true
        }
    }

    private fun isRangeEndpoint(url: String): Boolean = url.contains("/api/v1/media/range/")

    private fun toLocalProxyLine(upstream: String): String {
        val encoded = URLEncoder.encode(upstream, StandardCharsets.UTF_8.name())
        return "http://127.0.0.1:$port/proxy?u=$encoded"
    }

    private fun resolveAbsolute(baseUrl: String, path: String): String {
        return try {
            URI(baseUrl).resolve(path).toString()
        } catch (_: Exception) {
            when {
                path.startsWith("http://") || path.startsWith("https://") -> path
                else -> path
            }
        }
    }

    private fun extractQueryParam(path: String, key: String): String {
        val query = path.substringAfter('?', "")
        if (query.isBlank()) return ""
        return query.split('&')
            .firstOrNull { it.substringBefore('=') == key }
            ?.substringAfter('=', "")
            .orEmpty()
    }

    private fun writeSimple(output: OutputStream, code: Int, text: String) {
        val body = text.toByteArray(StandardCharsets.UTF_8)
        writeHeaders(output, code, "text/plain; charset=utf-8", body.size.toLong())
        output.write(body)
        output.flush()
    }

    private fun writeHeaders(output: OutputStream, code: Int, contentType: String, contentLength: Long, isPlaylist: Boolean = false) {
        val statusText = when (code) {
            200 -> "OK"
            206 -> "Partial Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            416 -> "Range Not Satisfiable"
            410 -> "Gone"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            else -> "Status"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        if (isPlaylist) {
            sb.append("Cache-Control: no-cache, no-store, max-age=0\r\n")
            sb.append("Pragma: no-cache\r\n")
            sb.append("Expires: -1\r\n")
        }
        if (contentLength >= 0) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeProxyHeaders(output: OutputStream, code: Int, conn: HttpURLConnection) {
        val statusText = conn.responseMessage ?: when (code) {
            200 -> "OK"
            206 -> "Partial Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            416 -> "Range Not Satisfiable"
            410 -> "Gone"
            502 -> "Bad Gateway"
            else -> "Status"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText).append("\r\n")
        sb.append("Connection: close\r\n")

        conn.headerFields.forEach { (k, values) ->
            if (k == null || values.isNullOrEmpty()) return@forEach
            val lower = k.lowercase()
            if (lower == "transfer-encoding" || lower == "connection" || lower == "keep-alive") return@forEach
            values.forEach { v ->
                sb.append(k).append(": ").append(v).append("\r\n")
            }
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        private const val TAG = "HlsProxy"
        private const val CACHE_SCHEMA_FILE = ".cache_schema"
        private const val CACHE_SCHEMA_VERSION = "2"
        private const val PLAYLIST_META_FILE = ".playlist_meta"
        private const val DEFAULT_SEGMENT_DURATION_MS = 2_000L
        private const val MAX_TOTAL_CACHE_BYTES = 512L * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val PLAYLIST_READ_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private val URI_ATTR_REGEX = Regex("URI=\\\"([^\\\"]+)\\\"")
    }
}