package com.github.mytv.music

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.WindowInfoTracker
import com.github.mytv.music.data.RemoteShortcutAction
import com.github.mytv.music.ui.RemoteShortcutKeyHandler
import com.github.mytv.music.ui.isLauncherEntry
import com.github.mytv.music.ui.components.Fold
import com.github.mytv.music.ui.components.LocalWindowFold
import com.github.mytv.music.ui.components.toFold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import com.github.mytv.music.ui.MyMusicApp
import com.github.mytv.music.widget.ChartWidgetWorker
import com.github.mytv.music.widget.WidgetLinks
import com.github.mytv.music.ui.components.LocalDarkBarsRequests
import com.github.mytv.music.ui.components.LocalKeepScreenOnRequests
import com.github.mytv.music.ui.theme.LayoutMode
import com.github.mytv.music.ui.theme.MyMusicTheme
import com.github.mytv.music.ui.theme.appColorScheme
import com.github.mytv.music.ui.theme.effectiveDark
import com.github.mytv.music.ui.theme.effectiveSeed
import com.github.mytv.music.ui.theme.wallpaperSeed

private data class RootThemeInput(
    val appearance: com.github.mytv.music.ui.theme.Appearance,
    val coverSeed: Int,
    val immersiveDark: Boolean,
)

class MainActivity : ComponentActivity() {
    private val model get() = (application as com.github.mytv.music.MyMusicApp).musicViewModel
    private val remoteShortcutKeys = RemoteShortcutKeyHandler { action ->
        if (action == RemoteShortcutAction.Exit) finish() else model.runRemoteShortcut(action)
    }
    private val fold = MutableStateFlow<Fold?>(null)

    /**
     * 系统栏图标该不该用浅色（页面是深色的），界面每次组合时更新。系统栏样式不把它抄成定值，每次现读：
     * enableEdgeToEdge 第一次调用时往 decor 里塞一个隐藏 View，之后每次配置变化（旋转、折叠屏开合、改窗口大小，
     * activity 自己处理、不重建）都按**第一次**传进去的样式把系统栏重设一遍，后面的调用换不掉它。
     * 以前第一次传的是跟系统深浅色的默认样式，开着播放页一转屏、一折叠，状态栏图标就变回深色。
     */
    private var barsDark = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        // 设置加载完成前不收起启动屏，避免先按默认外观画一帧再跳走
        splashScreen.setKeepOnScreenCondition { !model.settingsReady.value }
        // 启动主题换成 Theme.MyMusic 后窗口底色回到系统默认，先垫成启动屏同色；设置就绪后按真实主题刷新（见 setContent）
        window.setBackgroundDrawable(ColorDrawable(getColor(R.color.splash_surface)))
        // ViewModel 是进程级的，activity 退出后它还在：全新启动时收起上次留下的播放页。
        // 从桌面打开应用才算「启动」：小组件、通知、打开文件各有落点，不按启动时自动播放处理进程还活着的那份队列
        model.onUiLaunched(
            fresh = savedInstanceState == null,
            fromLauncher = isLauncherEntry(intent?.action, WidgetLinks.parse(intent) != null),
        )
        if (savedInstanceState == null) {
            openWidgetTarget(intent)
            openExternalFile(intent)
            // 桌面上有榜单组件时顺带刷一次榜（上次刷新超过半小时才刷）
            ChartWidgetWorker.refreshOnOpen(this)
        }
        // 界面组合出来之前先跟系统深浅色
        barsDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        applySystemBars()
        // 折叠屏的折痕、双屏的铰链：窗口横跨它时才报，分屏和小窗里是空的
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WindowInfoTracker.getOrCreate(this@MainActivity)
                    .windowLayoutInfo(this@MainActivity)
                    .collect { fold.value = it.toFold() }
            }
        }
        setContent {
            val model = remember { model }
            // 只订阅外壳主题真正用到的字段：播放进度、队列位置等高频变化不再触发整棵 Compose 树重组
            val themeInput by remember {
                model.state.let { flow ->
                    kotlinx.coroutines.flow.flow {
                        var last: RootThemeInput? = null
                        flow.collect { s ->
                            val next = RootThemeInput(
                                appearance = s.appearance,
                                coverSeed = s.coverSeed,
                                immersiveDark = (s.playerOpen || s.posterOpen) && s.current != null,
                            )
                            if (next != last) {
                                last = next
                                emit(next)
                            }
                        }
                    }
                }
            }.collectAsState(initial = model.state.value.let {
                RootThemeInput(it.appearance, it.coverSeed, (it.playerOpen || it.posterOpen) && it.current != null)
            })
            val fold by fold.collectAsState()
            // 启动屏收起后窗口底色要和界面首帧的 surface 一致；换主题、封面种子、深浅后跟着刷新
            val ready by model.settingsReady.collectAsState()
            val context = LocalContext.current
            val wallpaperSeed = remember(context) { context.wallpaperSeed() }
            val systemDark = isSystemInDarkTheme()
            LaunchedEffect(ready, themeInput.appearance, themeInput.coverSeed, systemDark, wallpaperSeed) {
                if (!ready) return@LaunchedEffect
                val appearance = themeInput.appearance
                val cover = themeInput.coverSeed.takeIf { it != 0 }?.let { androidx.compose.ui.graphics.Color(it) }
                val surface = appColorScheme(
                    seed = appearance.effectiveSeed(cover, wallpaperSeed),
                    dark = appearance.effectiveDark(systemDark),
                    appearance = appearance,
                ).surface
                window.setBackgroundDrawable(ColorDrawable(surface.toArgb()))
            }
            // 手动布局模式同时锁定屏幕方向；自动保持系统默认
            LaunchedEffect(themeInput.appearance.layout) {
                requestedOrientation = when (themeInput.appearance.layout) {
                    LayoutMode.Auto -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    LayoutMode.Phone -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    LayoutMode.Tablet -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
            }
            val darkBars = remember { mutableIntStateOf(0) }
            val keepOnRequests = remember { mutableIntStateOf(0) }
            // 看全屏歌词、逛海报墙时保持常亮，由页面自己请求（RequestKeepScreenOn）
            LaunchedEffect(keepOnRequests.intValue) {
                if (keepOnRequests.intValue > 0) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            val dark = themeInput.appearance.isDark(isSystemInDarkTheme()) ||
                themeInput.immersiveDark ||
                darkBars.intValue > 0
            // 配置变化后 enableEdgeToEdge 的钩子重设系统栏时会把三键导航的白色遮罩重新打开（见 [barsDark]），
            // 它在这次组合之前就跑完了：跟着配置再设一次
            val configuration = LocalConfiguration.current
            SideEffect(dark, configuration) {
                barsDark = dark
                applySystemBars()
            }
            MyMusicTheme(
                appearance = themeInput.appearance,
                coverSeed = themeInput.coverSeed.takeIf { it != 0 }?.let { androidx.compose.ui.graphics.Color(it) },
            ) {
                CompositionLocalProvider(
                    LocalDarkBarsRequests provides darkBars,
                    LocalKeepScreenOnRequests provides keepOnRequests,
                    LocalWindowFold provides fold,
                ) { MyMusicApp(model) }
            }
        }
    }

    /** 系统栏透明，图标深浅按 [barsDark]。 */
    private fun applySystemBars() {
        // Android 6–7 的导航栏图标只能是白色，导航栏颜色固定取 darkScrim；全透明时浅色主题下按键看不见
        val navDarkScrim = if (android.os.Build.VERSION.SDK_INT < 26) Color.argb(0x80, 0x1b, 0x1b, 0x1b) else Color.TRANSPARENT
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { barsDark },
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, navDarkScrim) { barsDark },
        )
        // 三键导航下系统会在导航栏铺一层白色遮罩，盖住我们自己的磨砂底栏
        if (android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
    }

    /**
     * 遥控器快捷指令在 Compose 之前拦按键：命中的键整个吃掉，没绑定的照常交给界面和系统。
     * 只在电视布局下生效；设置页里的按键捕获对话框是独立窗口，按键不会经过这里。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val bindings = model.remoteShortcuts.value
        if (bindings.isNotEmpty() && model.remoteShortcutKeysEnabled() && remoteShortcutKeys.handle(event, bindings)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openWidgetTarget(intent)
        openExternalFile(intent)
    }

    /** 桌面小组件点开 App 时带着目标页（播放页、搜索、某个榜单……），交给界面去跳。 */
    private fun openWidgetTarget(intent: Intent?) {
        val target = WidgetLinks.parse(intent) ?: return
        WidgetLinks.consume(intent)
        model.openFromWidget(target)
    }

    /**
     * 文件管理器「用 myMusic 打开」、别的应用「分享到 myMusic」进来的音频、歌单文件、音源脚本。
     * 认不出的类型直接忽略：那时我们本就不该出现在「打开方式」列表里，弹错误只会打扰用户。
     * 旋转、折叠开合不重建 activity（configChanges 里声明过），同一个 Intent 不会被处理两遍。
     */
    private fun openExternalFile(intent: Intent?) {
        val open = ExternalFiles.read(intent) ?: return
        model.openExternalFile(open)
    }

    override fun onDestroy() {
        remoteShortcutKeys.cancel()
        super.onDestroy()
    }
}
