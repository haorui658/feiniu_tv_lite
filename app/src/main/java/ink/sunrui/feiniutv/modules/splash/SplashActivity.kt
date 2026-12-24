package ink.sunrui.feiniutv.modules.splash

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import ink.sunrui.feiniutv.MainActivity
import ink.sunrui.feiniutv.R
import ink.sunrui.feiniutv.modules.login.LoginActivity
import ink.sunrui.feiniutv.modules.server.ScanDeviceActivity
import ink.sunrui.feiniutv.store.AccountStore
import ink.sunrui.feiniutv.store.ServerStore

/**
 * 启动屏 + 路由：
 *   1. 未配置 NAS → ScanDeviceActivity
 *   2. 已配置 NAS、未登录（无 token） → LoginActivity
 *   3. 已配置 + 有 token → MainActivity
 *
 * 不做任何第三方网络访问，包括 update 检查、遥测、云中转等。
 */
class SplashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 启动窗口已由 Theme.FeiniuTvLite.Launch 绘制品牌深蓝底；
        // 这里不再 inflate 启动布局、也不再固定等待 800ms，直接路由，缩短冷启动到主页的时间。
        route()
    }

    private fun route() {
        if (isFinishing) return
        val intent = when {
            !ServerStore.isConfigured() -> Intent(this, ScanDeviceActivity::class.java)
            !AccountStore.hasToken() -> Intent(this, LoginActivity::class.java)
            else -> Intent(this, MainActivity::class.java)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        startActivity(intent)
        finish()
        // 使用与主题相同的深蓝渐变作为过渡窗口底色，避免默认淡入淡出时透出黑色
        overridePendingTransition(0, 0)
    }
}
