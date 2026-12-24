package ink.sunrui.feiniutv.ui.home

import android.util.Log
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ink.sunrui.feiniutv.AppConfig
import ink.sunrui.feiniutv.MediaLibrary
import ink.sunrui.feiniutv.network.MediaCacheStore
import ink.sunrui.feiniutv.network.NasApiClient
import ink.sunrui.feiniutv.store.AccountStore
import ink.sunrui.feiniutv.store.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 主页 ViewModel。
 *
 * 数据源：仅当前已配置的 NAS，绝不访问任何第三方服务。
 *
 * 启动策略：
 *   1. 若 [AccountStore.hasToken]，直接用缓存 token 拉媒体库（跳过登录请求）
 *   2. 若任意请求 401/无效 → 清 token，发 [tokenExpired] 信号，由 Activity 路由回登录
 *   3. 登录成功后把 token 持久化到 [AccountStore]
 */
class HomeViewModel : ViewModel() {

    private val TAG = "HomeViewModel"

    val loginStatus = MutableLiveData<Boolean>()
    val libraryList = MutableLiveData<List<MediaLibrary>>()
    val errorMessage = MutableLiveData<String>()
    val logEvent = MutableLiveData<String>()

    /** token 失效（401 或登录拒绝）；Activity 观察并跳回 LoginActivity */
    val tokenExpired = MutableLiveData<Boolean>()

    private var token: String = ""

    /** 当前首屏是否已经展示过媒体库（缓存或网络）；后续静默刷新失败时保留已有界面 */
    private var hasShownAnyLibraries: Boolean = false

    /** 最近一次已发布到界面的媒体库列表；后台请求结果一致时不再触发 UI 刷新 */
    @Volatile private var lastPublishedLibraries: List<MediaLibrary>? = null

    /** 最近一次刷新请求，避免快速切换页面时旧请求覆盖新结果 */
    private var refreshJob: Job? = null

    fun getToken(): String = token

    private fun log(msg: String) {
        Log.i(TAG, msg)
        logEvent.postValue(msg)
    }

    /**
     * 主入口：
     *   - 有缓存 token → 直接拉库
     *   - 无 token → 走 login（凭 AppConfig.USERNAME + PASSWORD_TRANSIENT）
     */
    fun start() {
        val cached = AccountStore.getToken()
        if (cached.isNotBlank()) {
            log("Using cached token len=${cached.length}")
            token = cached
            viewModelScope.launch(Dispatchers.IO) {
                // 首屏优先读本地缓存立即渲染，网络请求放到后面静默刷新
                val cache = MediaCacheStore.readLibraries(AppPrefs.context())
                val cachedLibs = cache.data
                if (cache.hit && !cachedLibs.isNullOrEmpty()) {
                    hasShownAnyLibraries = true
                    log("Using cached libraries=${cachedLibs.size}")
                    publishLibraries(cachedLibs)
                }
                fetchLibraries()
            }
            return
        }
        if (AppConfig.PASSWORD_TRANSIENT.isBlank()) {
            log("No token, no password — should not happen if LoginActivity flow is followed")
            tokenExpired.postValue(true)
            return
        }
        login()
    }

    /**
     * 重新进入主页：先用本地缓存立即渲染（如与界面已有内容不同才发），
     * 同时后台请求最新媒体库；服务端结果和当前一致就不触发 UI 刷新，有变化才更新。
     * 不做后台轮询/监听，只在进入主页时检查一次。
     */
    fun refreshFromCacheThenNetwork() {
        val cached = AccountStore.getToken()
        if (cached.isBlank()) {
            start()
            return
        }
        token = cached
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            log("resume refresh: cache-first")
            val cache = MediaCacheStore.readLibraries(AppPrefs.context())
            val cachedLibs = cache.data
            if (cache.hit && !cachedLibs.isNullOrEmpty()) {
                hasShownAnyLibraries = true
                if (lastPublishedLibraries != cachedLibs) {
                    log("Using cached libraries=${cachedLibs.size} before network check")
                    publishLibraries(cachedLibs)
                }
            }
            fetchLibraries()
        }
    }

    /** 只有列表真正变化（或首次展示）时才通知界面，避免无意义的重新绑定/焦点跳动 */
    private suspend fun publishLibraries(libs: List<MediaLibrary>) {
        if (lastPublishedLibraries == libs) {
            log("libraries unchanged, skip UI refresh")
            return
        }
        lastPublishedLibraries = libs
        withContext(Dispatchers.Main) {
            libraryList.value = libs
            loginStatus.value = true
        }
    }

    /** 兼容老的 MainActivity.initData() 直接调 login() 的写法 */
    fun login() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val startMs = System.currentTimeMillis()
                log("login() calling NasApiClient.login()")
                val auth = withTimeoutOrNull(20000L) {
                    NasApiClient.loginSuspend()
                }
                val elapsedMs = System.currentTimeMillis() - startMs
                if (auth == null) {
                    postError("Login timeout after ${elapsedMs}ms")
                    return@launch
                }
                log("login result in ${elapsedMs}ms ok=${auth.ok} tokenLen=${auth.token?.length ?: 0} error=${auth.error}")
                if (auth.ok && !auth.token.isNullOrBlank()) {
                    token = auth.token
                    AccountStore.saveToken(auth.token)
                    // 密码用完即弃
                    AppConfig.PASSWORD_TRANSIENT = ""
                    withContext(Dispatchers.Main) {
                        loginStatus.value = true
                    }
                    fetchLibraries()
                } else {
                    AppConfig.PASSWORD_TRANSIENT = ""
                    postError("Login failed: ${auth.error ?: "unknown"}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Login exception", e)
                AppConfig.PASSWORD_TRANSIENT = ""
                postError("Login exception: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private suspend fun fetchLibraries() {
        try {
            log("fetchLibraries via NasApiClient")
            val result = NasApiClient.fetchMediaLibraries(token)
            result.onSuccess { libs ->
                log("Libraries loaded: ${libs.size} -> ${libs.map { it.name }}")
                hasShownAnyLibraries = true
                if (libs.isNotEmpty()) {
                    MediaCacheStore.writeLibraries(AppPrefs.context(), libs)
                }
                publishLibraries(libs)
            }.onFailure { err ->
                if (isAuthError(err.message)) {
                    handleTokenExpired("fetchLibraries: ${err.message}")
                } else if (hasShownAnyLibraries) {
                    log("refresh failed, keep current libraries: ${err.message}")
                } else {
                    postError("fetchLibraries failed: ${err.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "fetchLibraries exception", e)
            if (hasShownAnyLibraries) {
                log("refresh exception, keep current libraries: ${e.javaClass.simpleName}: ${e.message}")
            } else {
                postError("fetchLibraries exception: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * 简单识别 401 / unauthorized / invalid token —— NasApiClient 把 HTTP code 拼进 message。
     */
    private fun isAuthError(msg: String?): Boolean {
        if (msg.isNullOrBlank()) return false
        val lower = msg.lowercase()
        return lower.contains("401") ||
            lower.contains("unauthorized") ||
            lower.contains("invalid token") ||
            lower.contains("token") && lower.contains("expired")
    }

    private suspend fun handleTokenExpired(detail: String) {
        log("Token expired: $detail")
        AccountStore.clearToken()
        token = ""
        withContext(Dispatchers.Main) {
            tokenExpired.value = true
            errorMessage.value = "登录已过期，请重新登录"
        }
    }

    private suspend fun postError(msg: String) {
        log("ERROR: $msg")
        withContext(Dispatchers.Main) {
            errorMessage.value = msg
            loginStatus.value = false
        }
    }
}
