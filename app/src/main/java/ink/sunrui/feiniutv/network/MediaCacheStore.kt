package ink.sunrui.feiniutv.network

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import ink.sunrui.feiniutv.MediaLibrary

object MediaCacheStore {
    private const val TAG = "MediaCacheStore"
    private const val PREF = "feiniu_tv_cache"
    private const val CACHE_VERSION = 3
    private const val KEY_CACHE_VERSION = "cache_version"
    private const val KEY_LIB_TS = "libraries_ts"
    private const val KEY_LIB_DATA = "libraries_data"
    // 仅用于首屏“先用缓存渲染、再后台刷新”，允许展示旧缓存（最长 7 天），避免过期首屏又变空
    private const val CACHE_TTL_MS = 7 * 24 * 60 * 60 * 1000L

    private val gson = Gson()

    data class CacheResult<T>(
        val data: T?,
        val hit: Boolean
    )

    fun readLibraries(context: Context): CacheResult<List<MediaLibrary>> {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val version = prefs.getInt(KEY_CACHE_VERSION, 0)
        if (version != CACHE_VERSION) {
            Log.i(TAG, "cache miss: version mismatch stored=$version expected=$CACHE_VERSION")
            return CacheResult(null, false)
        }
        val ts = prefs.getLong(KEY_LIB_TS, 0L)
        val now = System.currentTimeMillis()
        if (ts <= 0 || now - ts > CACHE_TTL_MS) {
            Log.i(TAG, "cache miss: expired or empty ts=$ts ageMs=${now - ts}")
            return CacheResult(null, false)
        }
        val raw = prefs.getString(KEY_LIB_DATA, null) ?: return CacheResult(null, false)
        return try {
            val type = object : TypeToken<List<MediaLibrary>>() {}.type
            val list: List<MediaLibrary> = gson.fromJson(raw, type)
            Log.i(TAG, "cache hit: libraries=${list.size}")
            CacheResult(list, true)
        } catch (e: Exception) {
            Log.e(TAG, "cache parse error", e)
            CacheResult(null, false)
        }
    }

    fun writeLibraries(context: Context, libraries: List<MediaLibrary>) {
        Log.i(TAG, "cache write libraries=${libraries.size}")
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(KEY_CACHE_VERSION, CACHE_VERSION)
            .putLong(KEY_LIB_TS, System.currentTimeMillis())
            .putString(KEY_LIB_DATA, gson.toJson(libraries))
            .apply()
    }
}
