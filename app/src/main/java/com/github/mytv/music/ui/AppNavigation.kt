package com.github.mytv.music.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavOptionsBuilder
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.input.nestedscroll.nestedScroll
import com.github.mytv.music.CrashReport
import com.github.mytv.music.CrashReporter
import com.github.mytv.music.data.LyricFontPrefs
import com.github.mytv.music.data.Song
import com.github.mytv.music.data.TopList
import com.github.mytv.music.data.update.UpdatePrompt
import com.github.mytv.music.ui.adaptive.BottomPlayerBar
import com.github.mytv.music.ui.adaptive.BottomPlayerBarHeight
import com.github.mytv.music.ui.adaptive.NowPlayingPane
import com.github.mytv.music.ui.adaptive.PhoneBottomBar
import com.github.mytv.music.ui.adaptive.TabletNavRail
import com.github.mytv.music.ui.adaptive.phoneOverlayHeight
import com.github.mytv.music.ui.charts.discoverRoutes
import com.github.mytv.music.ui.components.LocalAppSnackbar
import com.github.mytv.music.ui.components.LocalSongSwipeEnv
import com.github.mytv.music.ui.components.LocalSwipeNotifier
import com.github.mytv.music.ui.components.SongSwipeEnv
import com.github.mytv.music.ui.components.SwipeCoordinator
import com.github.mytv.music.ui.components.SwipeNotifier
import com.github.mytv.music.ui.components.LocalCoverVisibilityScope
import com.github.mytv.music.ui.components.LocalSharedTransitionScope
import com.github.mytv.music.ui.components.LocalAppWindow
import com.github.mytv.music.ui.components.LocalOverlayPadding
import com.github.mytv.music.ui.components.LocalPageChromeScheme
import com.github.mytv.music.ui.components.LocalSelectionChrome
import com.github.mytv.music.ui.components.PageChromeScheme
import com.github.mytv.music.ui.components.SelectionActionDock
import com.github.mytv.music.ui.components.SelectionChrome
import com.github.mytv.music.ui.components.rememberAppWindow
import com.github.mytv.music.ui.harness.HarnessPermissionDialog
import com.github.mytv.music.ui.harness.harnessRoutes
import com.github.mytv.music.ui.library.libraryRoutes
import com.github.mytv.music.ui.stats.statsRoutes
import com.github.mytv.music.ui.player.LocalPlayerBottomChrome
import com.github.mytv.music.ui.player.LocalLyricFont
import com.github.mytv.music.ui.player.LyricFonts
import com.github.mytv.music.ui.player.LyricFontRuntime
import com.github.mytv.music.ui.player.PlayerBottomChrome
import com.github.mytv.music.ui.player.PlayerScreen
import com.github.mytv.music.ui.player.QualityPickerSheet
import com.github.mytv.music.ui.player.QueueSheet
import com.github.mytv.music.ui.player.rememberScreenReaderOn
import com.github.mytv.music.ui.player.SleepTimerSheet
import com.github.mytv.music.ui.poster.PosterWallBottomChrome
import com.github.mytv.music.ui.poster.PosterWallScreen
import com.github.mytv.music.ui.search.searchRoutes
import com.github.mytv.music.ui.settings.settingsRoutes
import com.github.mytv.music.ui.theme.LocalAppearance
import com.github.mytv.music.ui.theme.LocalHazeState
import com.github.mytv.music.ui.theme.PlayerTheme
import com.github.mytv.music.widget.SearchRequest
import com.github.mytv.music.widget.WidgetTarget
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState

/** 顶层入口。设置不再占一格：手机在“我的”右上角，平板和电视在导航栏底部。 */
enum class TopTab(val route: String, val label: String, val icon: ImageVector, val selectedIcon: ImageVector) {
    Charts("charts", "榜单", Icons.Outlined.Insights, Icons.Filled.Insights),
    Playlists("playlists", "歌单", Icons.AutoMirrored.Outlined.QueueMusic, Icons.AutoMirrored.Filled.QueueMusic),
    Search("search", "搜索", Icons.Outlined.Search, Icons.Filled.Search),
    Library("library", "我的", Icons.Outlined.LibraryMusic, Icons.Filled.LibraryMusic),
}

/** 各功能的路由文件通过它拿到导航、ViewModel 和公共跳转。 */
class AppNav(
    val nav: NavHostController,
    val model: MusicViewModel,
    val actions: MusicActions,
    val openTab: (String) -> Unit,
    val openSettings: (String) -> Unit,
    private val navigateQueued: (String, NavOptionsBuilder.() -> Unit) -> Unit,
    private val openDetailQueued: (String, String) -> Unit,
) {
    fun back() {
        nav.popBackStack()
    }

    /** 和 [NavHostController.navigate] 一样，只是转场动画期间会排队，结束后再执行（见 MyMusicApp 里的说明）。 */
    fun navigate(route: String, options: NavOptionsBuilder.() -> Unit = {}) = navigateQueued(route, options)

    /** 压一层详情页，同样会排队；栈顶已经是同一页时不重复压。 */
    fun openDetail(base: String, key: String) = openDetailQueued(base, key)
}

/** 转场动画期间记下、结束后补做的那一次导航；只保留最后一次请求。 */
private sealed interface PendingNav {
    data class Tab(val tab: String) : PendingNav
    data class Settings(val route: String) : PendingNav
    data class Route(val route: String, val options: NavOptionsBuilder.() -> Unit) : PendingNav
    data class Detail(val base: String, val key: String) : PendingNav
}

/** 根壳只观察这些字段：歌词原文、队列位置、播放进度变化不再触发整个外壳重组。 */
private data class ShellState(
    val layout: com.github.mytv.music.ui.theme.LayoutMode,
    val hiddenTabs: Set<String>,
    val startupTab: String,
    val swipe: com.github.mytv.music.data.SwipePrefs,
    val error: String,
    val deepLink: String,
    val playbackNotice: String,
    val playerOpen: Boolean,
    val posterOpen: Boolean,
    val hasCurrent: Boolean,
    val lyricFonts: LyricFontPrefs,
    val qualityPickerOpen: Boolean,
    val currentSong: Song?,
    val currentSourceProviderId: String?,
    val currentTrackFirstSourceSong: Song?,
    val sourcePickerOpen: Boolean,
    val mergeTrack: com.github.mytv.music.aggregate.CanonicalTrack?,
    val providers: List<com.github.mytv.music.data.ProviderInfo>,
) {
    companion object {
        fun from(s: MusicUiState) = ShellState(
            layout = s.appearance.layout,
            hiddenTabs = s.hiddenTabs,
            startupTab = s.startupTab,
            swipe = s.swipe,
            error = s.error,
            deepLink = s.deepLink,
            playbackNotice = s.playbackNotice,
            playerOpen = s.playerOpen,
            posterOpen = s.posterOpen,
            hasCurrent = s.current != null,
            lyricFonts = s.lyricFonts,
            qualityPickerOpen = s.qualityPicker.open,
            currentSong = s.current,
            currentSourceProviderId = s.currentSource?.providerId,
            currentTrackFirstSourceSong = s.currentTrack?.sources?.firstOrNull()?.song,
            sourcePickerOpen = s.sourcePickerTrack != null,
            mergeTrack = s.mergeTrack,
            providers = s.providers,
        )
    }
}

/** 只在需要整份 MusicUiState 的子块内部订阅，让高频状态变化只重组这一小块。 */
@Composable
private fun WithFullState(model: MusicViewModel, content: @Composable (MusicUiState) -> Unit) {
    content(model.state.collectAsState().value)
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun MyMusicApp(model: MusicViewModel) {
    // DataStore 第一帧没到之前整个外壳都不组合：启动页、主题、外观都要等设置落地，
    // 不然冷启动会先按默认值画一帧再跳走；ready 前也不订阅整份 MusicUiState
    val ready by model.settingsReady.collectAsState()
    if (!ready) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
        return
    }
    // 只订阅外壳用到的字段；经 distinctUntilChanged 去重后，进度、歌词原文更新不再带着外壳重组
    val shell by remember(model) {
        model.state.map { ShellState.from(it) }.distinctUntilChanged()
    }.collectAsState(initial = ShellState.from(model.state.value))
    val favoritesState = model.favorites.collectAsState()
    val favorites by favoritesState
    val sleep by model.sleepTimer.collectAsState()
    // 不在这里读 value：进度每 100ms 变一次，读了会让整棵界面跟着重组
    val position = model.position.collectAsState()
    val update by model.updateDetails.collectAsState()
    val updateProgress = model.updateState.collectAsState()
    val updatePrompt by model.updatePrompt.collectAsState()
    val transfer by model.transfer.collectAsState()
    val platformImport by model.platformImport.collectAsState()
    val aiClassifying by model.aiClassifying.collectAsState()
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext as com.github.mytv.music.MyMusicApp }
    // 冷启动异步取一次并写“已提示”标记；报告保留在本机，关于页仍可查看。
    var startupCrash by remember { mutableStateOf<CrashReport?>(null) }
    LaunchedEffect(context) {
        startupCrash = withContext(Dispatchers.IO) { CrashReporter.consumePending(context) }
    }

    val actions = remember(model) { MusicActions(model) }
    // 进程级 myHarness 运行时随首次打开 myHarness 才创建；根界面只观察它是否已挂上
    val harness by com.github.mytv.music.harness.HarnessUi.runtime.collectAsState()
    val noHarnessState = remember { kotlinx.coroutines.flow.MutableStateFlow<com.github.mytv.music.harness.HarnessUiState?>(null) }
    val harnessUiState by (harness?.state ?: noHarnessState).collectAsState()
    // 分类授权对话框放在根级：加歌面板从播放页等任意路由打开时也要能弹权限确认
    val pendingPermission = harnessUiState?.pendingPermission
    val snackbar = remember { SnackbarHostState() }
    val nav = rememberNavController()
    val window = rememberAppWindow(shell.layout)
    // 减少动画设置同时控制页面转场
    val reduceMotion = LocalAppearance.current.reduceMotion
    // 播放页打开时它自己上报底部控件区的高度，更新胶囊读它让开
    val playerChrome = remember { PlayerBottomChrome() }
    val hazeState = rememberHazeState()
    val pageChrome = remember { PageChromeScheme() }
    val selectionChrome = remember { SelectionChrome() }
    // 导航栏里可见的入口（设置里可以隐藏）；启动页只在建图时定一次，切走的 tab 由返回栈同步
    val visibleTabs = remember(shell.hiddenTabs) { visibleTopTabs(shell.hiddenTabs) }
    val startupTab = startupTabFor(shell.startupTab, shell.hiddenTabs)
    var selectedTab by rememberSaveable { mutableStateOf(startupTab.route) }
    var queueOpen by rememberSaveable { mutableStateOf(false) }
    var timerOpen by rememberSaveable { mutableStateOf(false) }
    // 列表左右滑：收藏 / 下载状态包成 State 交给滑开的那一行自己读，平时列表不跟着下载进度重组
    val downloadsState = model.downloads.collectAsState()
    val swipePrefs = rememberUpdatedState(shell.swipe)
    val screenReader = rememberUpdatedState(rememberScreenReaderOn())
    var swipePlaylistSong by remember { mutableStateOf<Song?>(null) }
    // 推荐卡「手动选择」：运行时创建后常驻收集，收到歌曲就打开加歌面板
    LaunchedEffect(harness) {
        val runtime = harness ?: return@LaunchedEffect
        runtime.playlistPicker.collect { song -> swipePlaylistSong = song }
    }
    val swipeEnv = remember(actions) {
        SongSwipeEnv(
            actions = actions,
            prefs = swipePrefs,
            favorites = derivedStateOf { favoritesState.value.associateBy { it.key } },
            downloads = derivedStateOf { downloadsState.value.associate { it.key to it.state } },
            screenReader = screenReader,
            openAddToPlaylist = { swipePlaylistSong = it },
            coordinator = SwipeCoordinator(),
        )
    }
    val swipeScope = rememberCoroutineScope()
    // 滑动的提示走外壳的 Snackbar（和撤销条同一个），有撤销时带「撤销」按钮
    val swipeNotifier = remember(snackbar, swipeScope) {
        SwipeNotifier { message, undo ->
            swipeScope.launch {
                snackbar.currentSnackbarData?.dismiss()
                val result = snackbar.showSnackbar(message, actionLabel = if (undo != null) "撤销" else null, duration = SnackbarDuration.Short)
                if (result == SnackbarResult.ActionPerformed) undo?.invoke()
            }
        }
    }

    // NavHost 的转场动画还没跑完时再导航，会去组合一个已经销毁的 entry，抛
    // "You cannot access the NavBackStackEntry's ViewModels after the NavBackStackEntry is destroyed"
    // （issuetracker.google.com/566503950，navigation 2.9 / 2.10 都有）。连点导航项、连点卡片
    // 都可能在动画中途再发起一次导航：动画期间只记下最后一次请求，等可见 entry 只剩一个再执行。
    var pendingNav by remember { mutableStateOf<PendingNav?>(null) }
    // 正在转场时 visibleEntries 是「退出的 + 进来的」两条；停下来只剩当前这一条
    val visibleEntries by nav.visibleEntries.collectAsState()
    fun navigating() = nav.visibleEntries.value.size > 1

    fun navigateRoute(route: String, options: NavOptionsBuilder.() -> Unit = {}) {
        if (navigating()) {
            pendingNav = PendingNav.Route(route, options)
        } else {
            nav.navigate(route, builder = options)
        }
    }

    fun openDetailRoute(base: String, key: String) {
        if (key.isBlank()) return
        if (navigating()) {
            pendingNav = PendingNav.Detail(base, key)
        } else {
            nav.openDetail(base, key)
        }
    }

    fun navigateTab(tab: String) {
        selectionChrome.current?.state?.exit()
        if (selectedTab == tab) {
            nav.popBackStack(tab, inclusive = false)
            return
        }
        selectedTab = tab
        nav.switchTab(tab, phone = window.isPhone)
    }

    fun navigateSettings(route: String) {
        val current = nav.currentBackStackEntry?.destination?.route
        // 设置是顶层目的地：已经在这一页上就不再入栈，免得把当前的设置 entry 换成新的一份
        if (current == route) return
        // 小于 840dp 的平板上设置分区是独立页：再点导航栏「设置」回到列表，不往栈上叠第二份设置
        if (route == "settings" && current?.startsWith("settings") == true &&
            nav.popBackStack("settings", inclusive = false)
        ) {
            return
        }
        nav.navigate(route) { launchSingleTop = true }
    }

    fun openTab(tab: String) {
        val pending = pendingNav
        when {
            !navigating() -> navigateTab(tab)
            // 转场途中移走又移回当前入口：只是作废前一次切换，不当成“再点一次回到首页”
            tab == selectedTab && (pending is PendingNav.Tab || pending is PendingNav.Settings) -> pendingNav = null
            else -> pendingNav = PendingNav.Tab(tab)
        }
    }

    fun openSettings(route: String) {
        if (navigating()) pendingNav = PendingNav.Settings(route) else navigateSettings(route)
    }

    // 转场结束（或者本来就不在转场）：把最后记下的那次导航补上
    LaunchedEffect(visibleEntries.size) {
        if (visibleEntries.size > 1) return@LaunchedEffect
        val pending = pendingNav ?: return@LaunchedEffect
        pendingNav = null
        when (pending) {
            is PendingNav.Tab -> navigateTab(pending.tab)
            is PendingNav.Settings -> navigateSettings(pending.route)
            is PendingNav.Route -> nav.navigate(pending.route, builder = pending.options)
            is PendingNav.Detail -> nav.openDetail(pending.base, pending.key)
        }
    }

    val app = remember(nav, model, actions) {
        AppNav(nav, model, actions, ::openTab, ::openSettings, ::navigateRoute, ::openDetailRoute)
    }
    LaunchedEffect(window.showNowPlayingPane) { model.setAutoOpenPlayer(!window.showNowPlayingPane) }

    // 桌面小组件点进来要去的页面：冷启动和已在前台都从这里走（MainActivity 把 Intent 里的目标交给 ViewModel）
    val widgetTarget by model.widgetTarget.collectAsState()
    val lyricsRequest by model.lyricsViewRequest.collectAsState()
    LaunchedEffect(widgetTarget) {
        val target = widgetTarget ?: return@LaunchedEffect
        model.consumeWidgetTarget()
        // 播放页、定时面板之外的目标都在主界面上：先收起盖在上面的播放页和海报墙
        val overPlayer = target == WidgetTarget.Player || target == WidgetTarget.Lyrics || target == WidgetTarget.Timer
        if (!overPlayer) {
            actions.closePlayer()
            actions.closePosterWall()
        }
        when (target) {
            WidgetTarget.Player -> model.openPlayer(true)
            WidgetTarget.Lyrics -> {
                model.openPlayer(true)
                model.requestLyricsView()
            }
            WidgetTarget.Timer -> {
                model.openPlayer(true)
                timerOpen = true
            }
            WidgetTarget.Search -> {
                openTab(TopTab.Search.route)
                model.requestSearch(SearchRequest.Focus)
            }
            WidgetTarget.Recognize -> {
                openTab(TopTab.Search.route)
                model.requestSearch(SearchRequest.Recognize)
            }
            WidgetTarget.Login -> openSettings("settings/accounts")
            WidgetTarget.Favorites -> navigateRoute("favorites") { launchSingleTop = true }
            WidgetTarget.History -> navigateRoute("history") { launchSingleTop = true }
            WidgetTarget.Modes -> {
                openTab(TopTab.Playlists.route)
                actions.setPlaylistMode(PlaylistMode.Listening)
            }
            WidgetTarget.Charts -> openTab(TopTab.Charts.route)
            is WidgetTarget.Chart -> {
                openTab(TopTab.Charts.route)
                actions.openChart(TopList(id = target.id, name = target.name, source = target.source))
            }
            is WidgetTarget.LocalPlaylist -> navigateRoute("localPlaylist/${target.id}") { launchSingleTop = true }
            WidgetTarget.LocalMusic -> navigateRoute(com.github.mytv.music.ui.local.LOCAL_MUSIC_ROUTE) { launchSingleTop = true }
        }
    }

    // 选中的入口跟着返回栈走：详情页这类不是入口的页面归到栈里它下面最近的入口，
    // 从详情页进设置再返回时选中的回到原来的入口，不停在设置上
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    LaunchedEffect(route, window.isPhone) {
        if (route == null) return@LaunchedEffect
        val currentRoute = route
        val owner = nav.currentBackStack.value.asReversed().firstNotNullOfOrNull { tabOf(it.destination.route, window.isPhone) }
        if (owner != null) selectedTab = owner
        // 选中态先更新，浏览记录异步写盘，不让 SharedPreferences/JSON 解析挡住切页
        withContext(Dispatchers.IO) {
            val harnessStore = appContext.harnessStore
            if (harnessStore.settings.value.permissions.browseRecordTitles) {
                harnessStore.recordBrowse(com.github.mytv.music.harness.harnessBrowseLabel(currentRoute))
            } else {
                harnessStore.recordBrowse(currentRoute)
            }
        }
    }

    // 每次回到前台都通知一次：从“安装未知来源”设置页授权返回后要靠它继续安装
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.onAppForeground() }
    LaunchedEffect(harness) {
        val runtime = harness ?: return@LaunchedEffect
        runtime.navigation.collect { target ->
            when {
                target.startsWith("settings") -> openSettings(target)
                target == "library" -> openTab(TopTab.Library.route)
                target == "charts" -> openTab(TopTab.Charts.route)
                target == "playlists" -> openTab(TopTab.Playlists.route)
                target == "search" -> openTab(TopTab.Search.route)
                target == "favorites" -> navigateRoute("favorites") { launchSingleTop = true }
                target == "history" -> navigateRoute("history") { launchSingleTop = true }
                target == "downloads" -> navigateRoute("downloads") { launchSingleTop = true }
                target == "stats" -> navigateRoute("stats") { launchSingleTop = true }
                target == "syncCenter" -> navigateRoute("syncCenter") { launchSingleTop = true }
                target == com.github.mytv.music.ui.local.LOCAL_MUSIC_ROUTE ->
                    navigateRoute(target) { launchSingleTop = true }
                target == com.github.mytv.music.ui.local.CLOUD_MUSIC_ROUTE ->
                    navigateRoute(target) { launchSingleTop = true }
            }
        }
    }
    LaunchedEffect(Unit) {
        launch { model.syncEvents.collect { event -> snackbar.showSnackbar(event.message) } }
        model.events.collect { event ->
            when (event) {
                // 详情页按 key 入栈：专辑页里点“更多专辑”、歌手页点专辑都是压一层，返回回到上一层
                is UiEvent.OpenCollection -> openDetailRoute(COLLECTION_ROUTE, event.key)
                is UiEvent.OpenLocalPlaylist -> navigateRoute("localPlaylist/${event.id}") { launchSingleTop = true }
                is UiEvent.OpenArtist -> openDetailRoute(com.github.mytv.music.ui.artist.ARTIST_ROUTE, event.key)
                // showSnackbar 会挂起到提示消失，放在 collect 里会把后面的跳转事件卡住几秒
                is UiEvent.Message -> launch { snackbar.showSnackbar(event.text) }
                // 只在本机的本地歌加进了同步的歌单：给“上传”，点了打开上传面板；只提示，不自动传
                is UiEvent.UploadPrompt -> launch {
                    val result = snackbar.showSnackbar(
                        message = event.text,
                        actionLabel = "上传",
                        withDismissAction = true,
                        duration = SnackbarDuration.Long,
                    )
                    if (result == SnackbarResult.ActionPerformed) model.openUploadSheet(event.ids)
                }
                is UiEvent.AiClassificationFailed -> launch {
                    val result = snackbar.showSnackbar(
                        "「${event.title}」收藏已保留，分类失败，可在加歌面板重试",
                        actionLabel = "AI 设置",
                        duration = SnackbarDuration.Long,
                    )
                    if (result == SnackbarResult.ActionPerformed) openSettings("settings/ai")
                }
                is UiEvent.AiClassified -> launch {
                    val result = snackbar.showSnackbar(
                        message = event.text,
                        actionLabel = "撤销",
                        duration = SnackbarDuration.Short,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        // 分类结果写的是云歌单，撤销也要走平台接口，不能当成本机歌单
                        event.undo()
                    }
                }
            }
        }
    }
    LaunchedEffect(shell.error) {
        val message = shell.error
        if (message.isNotBlank()) {
            snackbar.showSnackbar(message)
            actions.clearError()
        }
    }
    // 播放页打开时换源结果写在音源 chip 下面；播放页没打开、或者需要用户决定（去平台打开）时才用 Snackbar
    LaunchedEffect(shell.deepLink, shell.playbackNotice, shell.playerOpen) {
        val message = shell.playbackNotice
        if (message.isBlank()) return@LaunchedEffect
        if (shell.deepLink.isNotBlank()) {
            val result = snackbar.showSnackbar(
                message = message,
                actionLabel = "在平台打开",
                withDismissAction = true,
                // 电视上遥控器焦点到不了 Snackbar（播放页、榜单页、歌单页都一样），点不到 ×，
                // 一直显示就永远关不掉（#140）；电视一律限时自动消失，手机平板能点再留着等用户选
                duration = SnackbarDuration.Indefinite,
            )
            if (result == SnackbarResult.ActionPerformed) actions.openDeepLink()
            actions.clearNotice()
        } else if (!shell.playerOpen) {
            snackbar.showSnackbar(message)
            actions.clearNotice()
        }
    }

    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val selectionDock = selectionChrome.current?.takeIf { it.showDock }
    // myHarness 的对话与设置页都是沉浸式界面：隐藏迷你播放器 / 底部播放条，把空间留给内容与输入区
    val hideMiniPlayer = route == "harness" || route?.startsWith("harness/") == true
    val overlayBottom = when {
        // 多选菜单与 MiniPlayer 同槽位；无播放进入时也按「Dock + 贴底导航」让位。
        window.isPhone -> phoneOverlayHeight(
            hasMini = selectionDock != null || (shell.hasCurrent && !hideMiniPlayer),
            dockedNavOnly = hideMiniPlayer && selectionDock == null && shell.hasCurrent,
        ) + navInset
        // 横屏和没有固定侧栏的宽页使用悬浮 Dock，原底部播放条此时不再占一排。
        selectionDock != null -> BottomPlayerBarHeight + navInset
        window.showBottomPlayerBar && shell.hasCurrent && !hideMiniPlayer -> 0.dp
        else -> navInset
    }
    val playerVisible = shell.playerOpen && shell.hasCurrent
    // 队列海报墙在主界面之上、播放页之下；播放页可以盖在墙上，关掉回到墙
    val posterVisible = shell.posterOpen && shell.hasCurrent
    // K 歌整页盖在最上面：底下的主界面、海报墙、播放页都算被挡住，不拿焦点也不接遥控器
    val karaokeStage by com.github.mytv.music.playback.karaoke.Karaoke.state.collectAsState()
    val karaokeVisible = karaokeStage.stage && shell.hasCurrent
    val covered = playerVisible || posterVisible || karaokeVisible
    // 这三页都没有输入框，盖上来时把底下还聚焦着的搜索框收掉：输入法留着会把窗口压到约 500dp，
    // 播放页仍按满屏排（最小约 640dp），封面、歌名、歌词和按钮组会叠在一起。
    // 电视的遥控焦点由各页自己请求，这里不动。
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    LaunchedEffect(covered) {
        if ( !covered ) return@LaunchedEffect
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    // 更新胶囊要让开的那一截：播放页上报的控件区（测量里量的，已含它自己的底边让位）加系统导航栏——
    // 电视播放页不套 safeDrawing、量到的就是整屏坐标，不用再加；底部播放条不铺在内容上，多出来的是整条高度；
    // 海报墙让开右下角的按钮；其余就是普通底栏
    val pillBottom = when {
        playerVisible ->
            (navInset) + with(LocalDensity.current) { playerChrome.bottomPx.toDp() }
        posterVisible -> navInset + PosterWallBottomChrome
        window.showBottomPlayerBar && shell.hasCurrent && selectionDock == null && !hideMiniPlayer -> BottomPlayerBarHeight + navInset
        else -> overlayBottom
    }
    // 播放页还在组合里（含退场动画）：墙等它完全退场再拿遥控器焦点（播放页的焦点组退场途中不放焦点出去）
    val playerComposed = remember { mutableStateOf(false) }
    val enterSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val exitSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val lyricFont by produceState<LyricFontRuntime?>(null, shell.lyricFonts) {
        value = withContext(Dispatchers.IO) { LyricFonts.resolve(context, shell.lyricFonts) }
    }

    CompositionLocalProvider(
        LocalAppWindow provides window,
        LocalLyricFont provides lyricFont,
        LocalHazeState provides hazeState,
        LocalAppSnackbar provides snackbar,
        LocalSongSwipeEnv provides swipeEnv,
        LocalSwipeNotifier provides swipeNotifier,
        LocalPageChromeScheme provides pageChrome,
        LocalSelectionChrome provides selectionChrome,
        // 播放页在这里往上报底部控件高度，胶囊在同一个范围里读
        LocalPlayerBottomChrome provides playerChrome,
    ) {
        // 共享元素：手机上正在播放的封面从迷你播放器飞到播放页。
        // 底色跟着页面的外壳配色走：平板右侧播放栏顶上状态栏那一条露的是它，深色页面（海报视图）时状态栏图标是浅色的
        val shellSurface = MaterialTheme.colorScheme.surface
        SharedTransitionLayout(Modifier.fillMaxSize().drawBehind { drawRect(pageChrome.scheme?.surface ?: shellSurface) }) {
        CompositionLocalProvider(LocalSharedTransitionScope provides this) {
        Box(Modifier.fillMaxSize()) {
            // 手机横屏（≥600dp 走平板布局）时导航栏、挖孔在左右两侧，内容不能伸到下面
            Row(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    // 播放页或海报墙盖在上面时，下面的页面不让读屏读到、也不让遥控器焦点进入
                    .then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)
                    .focusProperties { onEnter = { if (covered) cancelFocusChange() } }
                    .focusGroup(),
            ) {
                when {
                    window.showRail -> ShellChromeTheme(pageChrome) {
                        TabletNavRail(
                            selected = selectedTab,
                            tabs = visibleTabs,
                            onSelect = ::openTab,
                            onSettings = { openSettings("settings") },
                        )
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Box(Modifier.weight(1f)) {
                        CompositionLocalProvider(LocalOverlayPadding provides PaddingValues(bottom = overlayBottom)) {
                            NavHost(
                                navController = nav,
                                startDestination = startupTab.route,
                                // 手指一滚列表，开着的那一行收起
                                modifier = Modifier.fillMaxSize().nestedScroll(swipeEnv.coordinator.scrollConnection).hazeSource(hazeState),
                                enterTransition = { if (reduceMotion) EnterTransition.None else fadeIn(enterSpec) },
                                exitTransition = { if (reduceMotion) ExitTransition.None else fadeOut(exitSpec) },
                                popEnterTransition = { if (reduceMotion) EnterTransition.None else fadeIn(enterSpec) },
                                popExitTransition = { if (reduceMotion) ExitTransition.None else fadeOut(exitSpec) },
                            ) {
                                discoverRoutes(app)
                                com.github.mytv.music.ui.artist.artistRoutes(this, app)
                                searchRoutes(app)
                                libraryRoutes(app)
                                statsRoutes(app)
                                settingsRoutes(app)
                                harnessRoutes(app)
                            }
                        }
                        // 横屏与没有固定侧栏的宽页：Dock 只覆盖当前内容区，不跨导航轨和常驻播放窗格。
                        androidx.compose.animation.AnimatedVisibility(
                            visible = !window.isPhone && selectionDock != null && !covered,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 16.dp)
                                .padding(bottom = navInset + 12.dp),
                            enter = fadeIn(),
                            exit = fadeOut(),
                        ) {
                            ShellChromeTheme(pageChrome) {
                                selectionDock?.let { SelectionActionDock(it, Modifier.widthIn(max = 560.dp)) }
                            }
                        }
                        androidx.compose.animation.AnimatedVisibility(
                            // 海报墙开着时也收起：迷你播放器的封面不能在墙底下和播放页的封面配成共享元素飞出来
                            visible = window.isPhone && !covered,
                            modifier = Modifier.align(Alignment.BottomCenter),
                            enter = fadeIn(),
                            exit = fadeOut(),
                        ) {
                            CompositionLocalProvider(LocalCoverVisibilityScope provides this) {
                                ShellChromeTheme(pageChrome) {
                                    WithFullState(model) { full ->
                                        PhoneBottomBar(
                                            state = full,
                                            position = position,
                                            selected = selectedTab,
                                            actions = actions,
                                            onSelect = ::openTab,
                                            onOpenQueue = { queueOpen = true },
                                            showMiniPlayer = !hideMiniPlayer,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (window.showBottomPlayerBar && shell.hasCurrent && selectionDock == null && !hideMiniPlayer) {
                        ShellChromeTheme(pageChrome) {
                            WithFullState(model) { full ->
                                BottomPlayerBar(full, position, actions, onOpenQueue = { queueOpen = true }, visible = !covered)
                            }
                        }
                    }
                }
                if (window.showNowPlayingPane) {
                    WithFullState(model) { full ->
                        NowPlayingPane(full, position, favorites, actions, onOpenQueue = { queueOpen = true }, onOpenTimer = { timerOpen = true }, sleep = sleep, visible = !covered)
                    }
                }
            }
            AnimatedVisibility(
                visible = posterVisible,
                enter = fadeIn(enterSpec),
                exit = fadeOut(exitSpec),
            ) {
                PlayerTheme {
                    val playlists by model.localPlaylists.collectAsState()
                    WithFullState(model) { full ->
                        PosterWallScreen(
                            state = full,
                            position = position,
                            favorites = favorites,
                            playlists = playlists,
                            actions = actions,
                            active = !playerVisible && !karaokeVisible,
                            focusReady = { !playerComposed.value },
                            onOpenQueue = { queueOpen = true },
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = playerVisible,
                // 手机上封面走共享元素，页面本身只淡入淡出；平板和电视没有迷你播放器，仍从下方滑入
                enter = if (reduceMotion || window.isPhone) fadeIn() else slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 3 } + fadeIn(),
                exit = if (reduceMotion || window.isPhone) fadeOut() else slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { it / 3 } + fadeOut(),
            ) {
                DisposableEffect(Unit) {
                    playerComposed.value = true
                    onDispose { playerComposed.value = false }
                }
                CompositionLocalProvider(LocalCoverVisibilityScope provides this) {
                PlayerTheme {
                    WithFullState(model) { full ->
                        PlayerScreen(
                            state = full,
                            position = position,
                            favorites = favorites,
                            sleep = sleep,
                            actions = actions,
                            onClose = { actions.closePlayer() },
                            onOpenQueue = { queueOpen = true },
                            onOpenTimer = { timerOpen = true },
                            // K 歌整页盖在上面时播放页也算被挡住：不进环境模式、不抢焦点，否则遥控器的上键落到底下切了歌
                            sheetOpen = queueOpen || timerOpen || full.qualityPicker.open ||
                                karaokeVisible || com.github.mytv.music.ui.karaoke.KaraokeUi.sheetOpen,
                            lyricsRequest = lyricsRequest,
                            onLyricsRequestHandled = model::consumeLyricsView,
                        )
                    }
                }
                }
            }
            // K 歌整页：盖在播放页、海报墙之上
            AnimatedVisibility(
                visible = karaokeVisible,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                PlayerTheme { WithFullState(model) { full -> com.github.mytv.music.ui.karaoke.KaraokeScreen(full, position, actions) } }
            }
            // 放在播放页之上：播放页打开时的错误、“在平台打开”等提示也要看得见；同时让开底部播放条。
            // 分类进度和 Snackbar 上下叠在同一个底部居中区，同时出现时也不重叠
            Column(
                Modifier.align(Alignment.BottomCenter).padding(
                    bottom = 8.dp + when {
                        playerVisible -> navInset
                        // 让开海报墙右下角的定位和设置按钮
                        posterVisible -> navInset + PosterWallBottomChrome
                        window.showBottomPlayerBar && shell.hasCurrent && selectionDock == null && !hideMiniPlayer -> BottomPlayerBarHeight + navInset
                        else -> overlayBottom
                    },
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AiClassificationProgress(aiClassifying.values)
                SnackbarHost(snackbar)
            }
        }
        }
        }

        if (queueOpen) {
            PlayerTheme { WithFullState(model) { full -> QueueSheet(full, actions, onDismiss = { queueOpen = false }) } }
        }
        if (timerOpen) {
            PlayerTheme { WithFullState(model) { full -> SleepTimerSheet(full, sleep, actions, onDismiss = { timerOpen = false }) } }
        }
        pendingPermission?.let { request ->
            harness?.let { runtime -> HarnessPermissionDialog(request, runtime) }
        }
        SideEffect {
            com.github.mytv.music.ui.karaoke.KaraokeUi.singSong = { song ->
                actions.singNow(song)
                com.github.mytv.music.ui.karaoke.KaraokeUi.openStage()
            }
            com.github.mytv.music.ui.karaoke.KaraokeUi.resume = actions::ensurePlaying
            com.github.mytv.music.ui.CoverExportUi.save = actions::saveCover
            // 播放页、歌单 / 专辑页呼出 myHarness：带上场景上下文，关掉盖在上面的播放页再进对话页
            com.github.mytv.music.harness.HarnessUi.open = { request ->
                if (request.source == "player") actions.closePlayer()
                com.github.mytv.music.harness.HarnessUi.pendingScene.value = request
                navigateRoute("harness") { launchSingleTop = true }
            }
        }
        // 伴唱面板：播放页工具栏、电视控制条、K 歌页共用
        if (com.github.mytv.music.ui.karaoke.KaraokeUi.sheetOpen) {
            shell.currentSong?.let { song ->
                PlayerTheme {
                    com.github.mytv.music.ui.karaoke.VocalSheet(song, onDismiss = { com.github.mytv.music.ui.karaoke.KaraokeUi.sheetOpen = false })
                }
            }
        }
        // 列表滑动的「加到歌单」：和播放页同一个勾选面板，默认分组同样按这首歌的音源算
        swipePlaylistSong?.let { song ->
            AddToPlaylistSheet(
                song = song,
                providers = shell.providers,
                actions = actions,
                defaultGroup = defaultPlaylistGroup(
                    song = song,
                    currentSong = shell.currentSong,
                    currentSourceId = shell.currentSourceProviderId,
                    primarySong = shell.currentTrackFirstSourceSong,
                ),
                onDismiss = { swipePlaylistSong = null },
            )
        }
        // 从文件导入的预览（设计稿 06 节 ⑬）：从哪一页导入都盖在上面，电视扫码收到的文件也直接弹
        if (transfer !is TransferUi.Idle) {
            com.github.mytv.music.ui.library.ImportPreviewSheet(transfer, actions)
        }
        // 登录成功后问一次「把这些歌单导入成绑定歌单」（设计稿 docs/platform-import.html）
        if (platformImport.open) {
            com.github.mytv.music.ui.library.PlatformImportSheet(platformImport, actions)
        }
        // 本地歌的上传面板（设计稿第 ⑥ 张）：本地音乐页、歌曲信息、加进歌单后的提示都从这里打开
        com.github.mytv.music.ui.local.LocalUploadSheetHost(
            onOpenAccounts = { openSettings("settings/accounts") },
            onConnectWebDav = { navigateRoute(com.github.mytv.music.ui.local.localWebDavRoute(app)) { launchSingleTop = true } },
        )
        if (shell.qualityPickerOpen) {
            WithFullState(model) { full ->
                if (covered) PlayerTheme { QualityPickerSheet(full, actions) } else QualityPickerSheet(full, actions)
            }
        }
        if (shell.sourcePickerOpen) {
            WithFullState(model) { full ->
                // 从播放页、海报墙打开时沿用它们的深色配色
                if (covered) PlayerTheme { SourcePickerSheet(full, actions) } else SourcePickerSheet(full, actions)
            }
        }
        shell.mergeTrack?.let { track ->
            val mergeQueue by remember(model) {
                model.state.map { it.canonicalQueue }.distinctUntilChanged()
            }.collectAsState(initial = model.state.value.canonicalQueue)
            val searchGroups by remember(model) {
                model.searchState.map { it.aggregateGroups }.distinctUntilChanged()
            }.collectAsState(initial = model.searchState.value.aggregateGroups)
            val candidates = remember(searchGroups, mergeQueue, track.id) {
                (searchGroups + mergeQueue)
                    .distinctBy { it.id }
                    .filterNot { it.id == track.id }
            }
            MergeDialog(
                track = track,
                candidates = candidates,
                onMerge = { target -> actions.mergeTo(target) },
                onDismiss = actions::closeMerge,
            )
        }
        // 更新浮层：下载期间只占底栏上方一条，应用照常可用；只有安装被系统拦下时才要用户动手
        UpdateOverlay(
            update = update,
            prompt = updatePrompt,
            actions = actions,
            progress = { updateProgress.value.progress },
            bottomPadding = pillBottom,
        )
        // 每次启动发现新版本都弹一次；用户点「暂不更新」后本次运行只留底栏那条提醒
        if (updatePrompt == UpdatePrompt.Dialog) {
            update.info?.let { info -> UpdatePromptDialog(info, update.silentInstallExpected, actions) }
        }
        startupCrash?.let { report ->
            CrashReportDialog(report = report, onDismiss = { startupCrash = null })
        }
    }
}

/**
 * 外壳的手机底栏、平板导航栏和底部播放条：整页深色的页面（详情页海报视图）登记了配色就换成它，否则沿用当前主题。
 * 始终包这一层，切换时里面的内容不重建；配色只在这里读，过渡期间只重组这一小块。
 */
/** 返回栈里这一页对应的入口：顶层页就是它自己；设置在手机上归到“我的”，在平板和电视上是导航栏底部的“设置”；别的页面不算。 */
/** 详情页（榜单 / 歌单 / 专辑 / 歌手）的路由前缀，参数是 Uri 编码过的页面 key。 */
internal const val COLLECTION_ROUTE = "collection"

/**
 * 压一层详情页。栈顶已经是同一页（连点两下）就不再压；不用 launchSingleTop——
 * 它会把栈顶同类页面换掉，专辑页点“更多专辑”后就回不到原来那张了。
 */
internal fun NavHostController.openDetail(base: String, key: String) {
    if (key.isBlank()) return
    val top = currentBackStackEntry
    if (top?.destination?.route == "$base/{key}" && top.arguments?.getString("key") == key) return
    navigate("$base/${android.net.Uri.encode(key)}")
}

/**
 * 切到另一个页签：原来那个页签的返回栈存起来，要去的恢复出来。
 *
 * 平板和电视的「设置」是导航栏里单独的入口，不属于任何页签，离开时直接弹掉、不存状态。
 * 否则 popUpTo(saveState) 会把它记在起始页（或它底下那个页签）名下，下次切回那个入口时又恢复出来：
 * 侧边栏焦点停在「榜单」，内容和选中项却跳回了「设置」（#169）。手机的设置归「我的」，照旧保留。
 */
internal fun NavController.switchTab(tab: String, phone: Boolean) {
    while (!phone) {
        val settings = currentBackStack.value.firstOrNull { tabOf(it.destination.route, phone = false) == "settings" } ?: break
        if (!popBackStack(settings.destination.id, inclusive = true)) break
    }
    navigate(tab) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

private fun tabOf(route: String?, phone: Boolean): String? = when {
    route == null -> null
    TopTab.entries.any { it.route == route } -> route
    route.startsWith("settings") -> if (phone) TopTab.Library.route else "settings"
    else -> null
}

@Composable
private fun ShellChromeTheme(page: PageChromeScheme, content: @Composable () -> Unit) {
    val scheme = page.scheme
    val outerContent = LocalContentColor.current
    MaterialExpressiveTheme(
        colorScheme = scheme ?: MaterialTheme.colorScheme,
        motionScheme = MaterialTheme.motionScheme,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography,
    ) {
        CompositionLocalProvider(LocalContentColor provides (scheme?.onSurface ?: outerContent), content = content)
    }
}
