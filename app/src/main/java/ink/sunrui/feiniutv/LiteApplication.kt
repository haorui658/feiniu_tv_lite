package ink.sunrui.feiniutv

import android.util.Log
import androidx.multidex.MultiDexApplication
import ink.sunrui.feiniutv.store.AppPrefs

class LiteApplication : MultiDexApplication() {

    override fun onCreate() {
        super.onCreate()
        AppPrefs.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e("LiteApp", "FATAL CRASH on ${thread.name}", throwable)
            // 记录日志后交还系统默认处理，避免异常后进程假死不退出
            previous?.uncaughtException(thread, throwable)
        }
    }
}
