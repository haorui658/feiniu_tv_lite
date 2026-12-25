package ink.sunrui.feiniutv

import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ink.sunrui.feiniutv.base.BaseVMActivity
import ink.sunrui.feiniutv.databinding.ActivityMainBinding
import ink.sunrui.feiniutv.modules.login.LoginActivity
import ink.sunrui.feiniutv.modules.server.ScanDeviceActivity
import ink.sunrui.feiniutv.store.AccountStore
import ink.sunrui.feiniutv.store.DecodeMode
import ink.sunrui.feiniutv.store.DecodeModeStore
import ink.sunrui.feiniutv.store.ServerStore
import ink.sunrui.feiniutv.ui.home.HomeViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主页（MovieLab 风格首屏）：
 *   - 3 列 16:9 媒体库拼贴大卡片（多封面竖条 + 倒影渐隐 + 白色焦点描边 + 卡下库名）
 *   - 品牌栏：蓝色播放标识 +「媒体库」+ FNOS，右上仅时钟（无设置按钮）
 *   - 左下焦点大标题；无右下提示文字；无系统状态栏
 *   - 点媒体库卡片 → BrowseActivity 以 3 列 16:9 卡片浏览目录与视频
 */
class MainActivity : BaseVMActivity<ActivityMainBinding, HomeViewModel>() {

    private companion object {
        private const val TAG = "MainActivity"
        private const val COLUMNS = 3
    }

    private lateinit var libraryAdapter: LibraryCardAdapter
    private var settingsDialog: Dialog? = null
    private var lastFocusedGuid: String? = null
    private var firstResumeHandled = false
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            clockHandler.postDelayed(this, 30_000L)
        }
    }

    override fun initView() {
        setTheme(R.style.Theme_FeiniuTvLite)
        Log.d(TAG, "initView start")

        libraryAdapter = LibraryCardAdapter(
            tokenProvider = { mViewModel.getToken() },
            onFocus = { library ->
                lastFocusedGuid = library.guid
                binding.focusTitleText.text = library.name
            }
        ) { library ->
            Log.d(TAG, "Opening library: ${library.name} guid=${library.guid}")
            val intent = Intent(this, BrowseActivity::class.java).apply {
                putExtra(BrowseActivity.EXTRA_GUID, library.guid)
                putExtra(BrowseActivity.EXTRA_TITLE, library.name)
                putExtra(BrowseActivity.EXTRA_IS_LIBRARY, true)
            }
            startActivity(intent)
        }

        binding.libraryGrid.apply {
            layoutManager = GridLayoutManager(this@MainActivity, COLUMNS)
            adapter = libraryAdapter
            addItemDecoration(GridSpacingDecoration(dp(24), dp(18)))
            setHasFixedSize(false)
        }

        binding.focusTitleText.text = ""
        updateClock()

        // 右上角「设置」入口（遥控器也可按菜单键呼出）
        binding.settingsButton.setOnClickListener { showSettingsDialog() }
    }

    // ======================== 设置（复用已有配置页面） ========================

    private fun showSettingsDialog() {
        if (settingsDialog?.isShowing == true) return
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_settings)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.6f)
        }

        val currentServer = ServerStore.getRootUrl().ifBlank { "-" }
        dialog.findViewById<TextView>(R.id.currentServerText)?.text =
            getString(R.string.settings_current_server, currentServer)
        dialog.findViewById<TextView>(R.id.settingsTitleText)?.text =
            getString(R.string.settings_title_version, AppConfig.APP_VERSION_TAG)

        dialog.findViewById<View>(R.id.changeServerButton)?.setOnClickListener {
            dialog.dismiss()
            // 复用原有「更换服务器」逻辑：清空当前服务器与 token → 进入扫描/手动输入页
            ServerStore.clear()
            AccountStore.clearToken()
            val intent = Intent(this, ScanDeviceActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
            finish()
        }
        val decodeModeButton = dialog.findViewById<TextView>(R.id.decodeModeButton)
        fun updateDecodeModeText() {
            val mode = DecodeModeStore.get()
            decodeModeButton?.text =
                getString(R.string.settings_decode_mode, getString(mode.labelRes))
        }
        updateDecodeModeText()
        decodeModeButton?.setOnClickListener {
            val modes = DecodeMode.values()
            val current = DecodeModeStore.get()
            val labels = modes.map { mode ->
                val name = getString(mode.labelRes)
                if (mode == current) "$name ✓" else name
            }.toTypedArray()
            val picker = AlertDialog.Builder(this)
                .setTitle(R.string.decode_mode_title)
                .setItems(labels) { _, which ->
                    val selected = modes[which]
                    DecodeModeStore.set(selected)
                    updateDecodeModeText()
                    Toast.makeText(
                        this,
                        getString(R.string.settings_decode_mode, getString(selected.labelRes)),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .show()
            picker.setOnDismissListener { decodeModeButton?.requestFocus() }
        }
        dialog.findViewById<View>(R.id.cancelButton)?.setOnClickListener {
            dialog.dismiss()
            binding.settingsButton.requestFocus()
        }
        dialog.setOnDismissListener {
            if (settingsDialog === dialog) settingsDialog = null
        }

        settingsDialog = dialog
        dialog.show()
        dialog.findViewById<View>(R.id.changeServerButton)?.requestFocus()
    }

    /** 返回 view 在媒体库网格里的 adapter position；不在网格中返回 -1 */
    private fun findGridPosition(view: View?): Int {
        var v: View? = view
        while (v != null) {
            if (v.parent === binding.libraryGrid) {
                return binding.libraryGrid.getChildAdapterPosition(v)
            }
            v = v.parent as? View
        }
        return -1
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && settingsDialog?.isShowing != true) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    showSettingsDialog()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    // 媒体库网格第一行再按上 → 聚焦右上角「设置」
                    val pos = findGridPosition(currentFocus)
                    if (pos in 0 until COLUMNS) {
                        binding.settingsButton.requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (currentFocus === binding.settingsButton) {
                        val vh = binding.libraryGrid.findViewHolderForAdapterPosition(0)
                        if (vh != null) vh.itemView.requestFocus() else binding.settingsButton.requestFocus()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        settingsDialog?.dismiss()
        settingsDialog = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun initData() {
        Log.d(TAG, "start (token cached=${ink.sunrui.feiniutv.store.AccountStore.hasToken()})")
        mViewModel.start()
    }

    override fun initObserver() {
        mViewModel.logEvent.observe(this) { msg ->
            Log.d(TAG, msg)
        }

        mViewModel.loginStatus.observe(this) { success ->
            Log.d(TAG, "loginStatus=$success")
        }

        mViewModel.libraryList.observe(this) { libraries ->
            Log.d(TAG, "libraryList arrived size=${libraries.size}")
            if (libraries.isEmpty()) {
                showEmpty(getString(R.string.status_auth_no_library))
                return@observe
            }
            binding.emptyHint.visibility = View.GONE
            binding.libraryGrid.visibility = View.VISIBLE
            // 刷新后按上次停留的媒体库恢复焦点，新增/删除库时不跳回第一张卡片
            val focusPos = lastFocusedGuid?.let { guid ->
                libraries.indexOfFirst { it.guid == guid }.takeIf { it >= 0 }
            } ?: 0
            if (binding.focusTitleText.text.isNullOrBlank()) {
                binding.focusTitleText.text = libraries[focusPos].name
            } else if (lastFocusedGuid != null) {
                binding.focusTitleText.text = libraries[focusPos].name
            }
            libraryAdapter.submitList(libraries, focusPos)
        }

        mViewModel.errorMessage.observe(this) { error ->
            Log.w(TAG, "ERROR: $error")
            showEmpty(shorten(error))
        }

        // token 失效 → 跳回登录页
        mViewModel.tokenExpired.observe(this) { expired ->
            if (expired == true) {
                Log.w(TAG, "Token expired, redirecting to LoginActivity")
                val intent = Intent(this, LoginActivity::class.java)
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.post(clockRunnable)
        // 每次重新进入主页（从目录/详情/播放页返回、或从桌面切回）：
        // 先展示本地缓存，同时后台检查是否有变化，有变化才刷新界面。
        // 首次进入由 initData 的 start() 负责，这里跳过避免重复请求。
        if (!firstResumeHandled) {
            firstResumeHandled = true
        } else {
            mViewModel.refreshFromCacheThenNetwork()
        }
    }

    override fun onPause() {
        super.onPause()
        clockHandler.removeCallbacks(clockRunnable)
    }

    private fun updateClock() {
        binding.clockText.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
    }

    /** 把后端/异常长字符串裁短，避免空态文案变成多行错误码 */
    private fun shorten(text: String): String {
        val firstLine = text.lineSequence().firstOrNull()?.trim().orEmpty()
        return if (firstLine.length > 80) firstLine.substring(0, 78) + "…" else firstLine
    }

    private fun showEmpty(text: String) {
        binding.emptyHint.text = text
        binding.emptyHint.visibility = View.VISIBLE
        binding.libraryGrid.visibility = View.GONE
        binding.focusTitleText.text = ""
        libraryAdapter.submitList(emptyList())
    }

    /** 3 列网格间距：右 24dp（paddingEnd 已相应扣除）、下 18dp */
    private class GridSpacingDecoration(
        private val hSpace: Int,
        private val vSpace: Int
    ) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State
        ) {
            outRect.right = hSpace
            outRect.bottom = vSpace
        }
    }
}
