package com.example.iptvplayer

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.platform.LocalContext
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class PlayerUiState { LOADING, PLAYING, ERROR }

private enum class PlaybackOverlay { NONE, CHANNELS, GROUPS, OPTIONS }
private data class PanelGroup(val key: String, val label: String, val indices: List<Int>)

@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var playerState by mutableStateOf(PlayerUiState.LOADING)
    private var errorMessage by mutableStateOf<String?>(null)
    private var loadingMessage by mutableStateOf("正在连接直播源…")
    private var channelInfoVisible by mutableStateOf(true)
    private var playbackActionsVisible by mutableStateOf(true)
    private var playbackQuality by mutableStateOf<String?>(null)

    private var urls by mutableStateOf<List<String>>(emptyList())
    private var isCatchupPlayback by mutableStateOf(false)
    private var currentLineIndex by mutableIntStateOf(0)
    private var failedAttemptUrls by mutableStateOf<Set<String>>(emptySet())
    private var overlay by mutableStateOf(PlaybackOverlay.NONE)
    private var pictureMode by mutableStateOf(PictureMode.FIT)
    private val sleepTimer = SleepTimer()
    private var sleepRemaining by mutableStateOf<Int?>(null)
    private var sleepDuration by mutableIntStateOf(0)
    private val sleepTick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            sleepRemaining = sleepTimer.remainingMinutes(now)
            if (sleepTimer.isExpired(now)) {
                player?.pause()
                finish()
            } else if (sleepRemaining != null) mainHandler.postDelayed(this, 1_000L)
        }
    }
    private var channelName by mutableStateOf("")
    private var previousChannelName: String? = null
    private var playbackInForeground = false
    private var resumePlayback = true
    private var channelIndex = -1
    private var totalChannels = 0
    private var channelTvgIds: List<String> = emptyList()
    private var channelLogoUrl by mutableStateOf<String?>(null)
    private var currentAttemptUrl: String? = null
    private var currentAttemptLastResult: Boolean? = null
    private var playbackStartedForAttempt = false
    private var attemptStartedAtMs = 0L
    private var firstFrameMs: Long? = null
    private var selectionStartedAtMs: Long? = null
    private var attemptSequence = 0L
    private var diagnostics by mutableStateOf(PlaybackDiagnostics())
    private val lineTimings by lazy { getSharedPreferences("line_timings", MODE_PRIVATE) }
    private val lineSwitch by lazy { LineSwitchCoordinator(lifecycleScope, ::probeHlsLine) }
    private val startupPolicy by lazy { LiveStartupLoadPolicy() }
    private var knownHlsLines = emptySet<String>()
    private var decodeFits = emptyMap<String, DecodeFit>()
    private var fallbackFailedAtMs: Long? = null

    private var channelListSelection by mutableIntStateOf(0)
    private var panelGroups by mutableStateOf<List<PanelGroup>>(emptyList())
    private var panelSnapshot = emptyList<Channel>()
    private var panelGroupIndex by mutableIntStateOf(0)
    private var groupSelection by mutableIntStateOf(0)
    private var lastPanelGroupKey = "all"

    private val markPlaybackStable = Runnable {
        if (playerState == PlayerUiState.PLAYING && player?.isPlaying == true) {
            recordCurrentAttempt(success = true)
        }
    }

    private val hideChannelInfo = Runnable {
        channelInfoVisible = false
    }

    private val hidePlaybackActionsRunnable = Runnable {
        playbackActionsVisible = false
    }

    @UnstableApi
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pictureMode = getPictureMode(this)

        // 播放页沉浸式全屏：隐藏系统栏（状态栏/导航栏），滑动可临时呼出。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        urls = intent.getStringArrayListExtra(EXTRA_URLS) ?: emptyList()
        channelName = intent.getStringExtra(EXTRA_NAME) ?: ""
        previousChannelName = getRecentChannels(this).firstOrNull { it != channelName }
        isCatchupPlayback = intent.getBooleanExtra(EXTRA_IS_CATCHUP, false)

        val allChannels = ChannelCache.channels
        totalChannels = allChannels.size
        channelIndex = allChannels.indexOfFirst { it.name == channelName }
        val initialChannel = allChannels.getOrNull(channelIndex)
        channelTvgIds = initialChannel?.tvgIds ?: emptyList()
        channelLogoUrl = initialChannel?.logoUrl

        val playbackHttpClient = sharedHttpClient.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            // 直播媒体连接可以持续数小时，仅清单/测速使用总请求时限。
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        val httpFactory = OkHttpDataSource.Factory(playbackHttpClient)
            .setUserAgent(APP_USER_AGENT)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                PlaybackTuning.MIN_BUFFER_MS,
                PlaybackTuning.MAX_BUFFER_MS,
                PlaybackTuning.START_BUFFER_MS,
                PlaybackTuning.REBUFFER_MS
            )
            .setBackBuffer(PlaybackTuning.BACK_BUFFER_MS, true)
            .build()
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(startupPolicy)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()
            .also { exoPlayer ->
                exoPlayer.setHandleAudioBecomingNoisy(true)
                exoPlayer.addAnalyticsListener(playbackAnalytics())
                exoPlayer.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        updateScreenAwake()
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        when (state) {
                            Player.STATE_READY -> {
                                if (playbackStartedForAttempt ||
                                    !exoPlayer.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                                    playbackStartedForAttempt = true
                                    endLineStartup()
                                    cancelPlaybackTimeout()
                                }
                                exoPlayer.videoFormat?.let { format ->
                                    updatePlaybackResolution(format.width, format.height)
                                }
                                playerState = PlayerUiState.PLAYING
                                loadingMessage = ""
                                scheduleStablePlaybackMark()
                                showChannelInfoBriefly()
                                showPlaybackActionsBriefly()
                            }
                            Player.STATE_BUFFERING -> if (playerState != PlayerUiState.ERROR) {
                                mainHandler.removeCallbacks(markPlaybackStable)
                                playerState = PlayerUiState.LOADING
                                loadingMessage = if (playbackStartedForAttempt) {
                                    "网络波动，正在补充缓冲…"
                                } else {
                                    "正在连接直播源…"
                                }
                                schedulePlaybackTimeout()
                            }
                            Player.STATE_ENDED -> {
                                cancelPlaybackTimeout()
                                if (isCatchupPlayback) exoPlayer.pause() else tryNextLine("直播已中断")
                            }
                            Player.STATE_IDLE -> Unit
                        }
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        updatePlaybackResolution(videoSize.width, videoSize.height)
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                            scheduleStablePlaybackMark()
                        } else {
                            mainHandler.removeCallbacks(markPlaybackStable)
                        }
                    }
                })
            }

        setContent {
            IptvPlayerTheme(fontScale = fontScaleFor(getFontSize(this))) {
                val panelGroup = panelGroups.getOrNull(panelGroupIndex)
                val panelChannels = remember(panelGroup) {
                    panelGroup?.indices?.mapNotNull(panelSnapshot::getOrNull).orEmpty()
                }
                PlayerScreen(
                    player = player,
                    playerState = playerState,
                    errorMessage = errorMessage,
                    channelName = channelName,
                    channelPosition = if (channelIndex >= 0) "${channelIndex + 1}/$totalChannels" else "",
                    channelTvgIds = channelTvgIds,
                    channelLogoUrl = channelLogoUrl,
                    loadingMessage = loadingMessage,
                    linePosition = if (urls.isEmpty()) "" else "线路 ${currentLineIndex + 1}/${urls.size}",
                    playbackQuality = playbackQuality,
                    channelInfoVisible = channelInfoVisible,
                    playbackActionsVisible = playbackActionsVisible,
                    channels = panelChannels,
                    channelListVisible = overlay == PlaybackOverlay.CHANNELS || overlay == PlaybackOverlay.GROUPS,
                    optionsVisible = overlay == PlaybackOverlay.OPTIONS,
                    channelListSelection = channelListSelection,
                    playingIndex = panelChannels.indexOfFirst { it.name == channelName },
                    onChannelSelected = ::playPanelChannel,
                    channelGroupLabel = panelGroup?.label,
                    onNextChannelGroup = if (panelGroups.size > 1) ::openPanelGroups else null,
                    groupChoices = if (overlay == PlaybackOverlay.GROUPS) panelGroups.map { it.label } else emptyList(),
                    groupSelection = groupSelection,
                    onGroupSelected = ::selectPanelGroup,
                    onOpenChannels = { openChannelList() },
                    onCloseChannels = ::closeOverlay,
                    onRetry = { startFromFirst() },
                    onBack = { finish() },
                    pictureMode = pictureMode,
                    onOpenMenu = { openOverlay(PlaybackOverlay.OPTIONS) },
                    onPlaybackActionsChanged = { visible ->
                        if (visible) showPlaybackActionsBriefly() else hidePlaybackActions()
                    }
                )
                if (overlay == PlaybackOverlay.OPTIONS) MenuContent()
            }
        }

        startFromFirst(intent.getLongExtra(EXTRA_SELECTION_STARTED, 0L)
            .takeIf { it in 1..SystemClock.elapsedRealtime() } ?: SystemClock.elapsedRealtime())
    }

    @UnstableApi
    private fun playbackAnalytics(): AnalyticsListener = object : AnalyticsListener {
        private val window = Timeline.Window()

        private fun attemptId(event: AnalyticsListener.EventTime): String? =
            if (event.windowIndex in 0 until event.timeline.windowCount)
                event.timeline.getWindow(event.windowIndex, window).mediaItem.mediaId else null

        override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
            val id = attemptId(eventTime) ?: return
            if (id != diagnostics.attemptId) return
            val code = if (!isCatchupPlayback && !playbackStartedForAttempt) terminalStartupHttpCode(error) else null
            AppLog.log("线路 ${currentLineIndex + 1} 播放错误：${error.errorCodeName}")
            tryNextLine(code?.let { "源返回 HTTP $it" } ?: "线路不可用", attemptId = id)
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            diagnostics = diagnostics.update(attemptId(eventTime)) {
                val mime = format.sampleMimeType.orEmpty()
                val hdr = when {
                    mime == "video/dolby-vision" -> "Dolby Vision"
                    format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
                    format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR (PQ)"
                    format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_SDR -> "SDR"
                    else -> null
                }
                it.copy(signal = VideoSignal(mime, format.width, format.height, format.frameRate), hdr = hdr)
            }
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime, decoderName: String,
            initializedTimestampMs: Long, initializationDurationMs: Long
        ) {
            diagnostics = diagnostics.update(attemptId(eventTime)) {
                it.copy(hardware = DeviceVideoDecoders.hardwareAccelerated(decoderName),
                    decoderMs = initializationDurationMs, droppedFrames = it.droppedFrames ?: 0)
            }
        }

        override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
            diagnostics = diagnostics.update(attemptId(eventTime)) {
                it.copy(droppedFrames = (it.droppedFrames ?: 0) + droppedFrames)
            }
        }

        override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData) {
            if (data.dataType != C.DATA_TYPE_MEDIA) return
            diagnostics = diagnostics.update(attemptId(eventTime)) {
                if (it.firstMediaLoadMs == null) it.copy(firstMediaLoadMs = info.loadDurationMs) else it
            }
        }

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            if (attemptId(eventTime) != diagnostics.attemptId || playbackStartedForAttempt) return
            playbackStartedForAttempt = true
            endLineStartup()
            if (playbackInForeground) {
                val elapsed = (renderTimeMs - attemptStartedAtMs).coerceAtLeast(0)
                val total = selectionStartedAtMs?.let { (renderTimeMs - it).coerceAtLeast(0) }
                firstFrameMs = elapsed
                diagnostics = diagnostics.copy(firstFrameMs = elapsed, selectionToFrameMs = total,
                    failureToFrameMs = fallbackFailedAtMs?.let { (renderTimeMs - it).coerceAtLeast(0) })
                AppLog.log("线路 ${currentLineIndex + 1} 首帧 ${elapsed}ms，选台总耗时 ${total?.let { "${it}ms" } ?: "未知"}")
            }
            player?.let {
                if (it.playbackState == Player.STATE_READY) cancelPlaybackTimeout()
                updatePlaybackResolution(it.videoSize.width, it.videoSize.height)
            }
        }
    }

    @UnstableApi
    @Composable
    private fun MenuContent() {
        var epgTick by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    refreshConfiguredEpg(this@PlayerActivity)
                    epgTick++
                    delay(30_000L)
                }
            }
        }
        val programmes = remember(channelTvgIds, epgTick) { EpgCache.guide(channelTvgIds) }
        PlaybackMenu(player, playbackLineChoices(), pictureMode, sleepRemaining, programmes,
            onLine = ::selectLine,
            onPicture = ::changePictureMode,
            onSleep = ::configureSleepTimer,
            onChannels = ::openChannelList,
            onDismiss = ::closeOverlay,
            timerMinutes = sleepDuration,
            diagnostics = diagnostics,
            onPreviousChannel = previousChannelIndex().takeIf { it >= 0 }?.let {
                { closeOverlay(); switchToPreviousChannel() }
            })
    }

    private fun playbackLineChoices(): List<PlaybackChoice> {
        val channel = ChannelCache.channels.firstOrNull { it.name == channelName }
        return urls.mapIndexed { index, url ->
            val quality = channel?.lineQuality?.firstOrNull { it.url == url }
            PlaybackChoice(index.toString(), "线路 ${index + 1}",
                listOfNotNull(quality?.measuredResolution?.label ?: quality?.resolution?.label ?: channel?.urlQualityHints?.get(url),
                    recentFirstFrameMs(url)?.let { "历史首帧 ${it}ms" },
                    if (url in failedAttemptUrls) "本轮播放失败" else null)
                    .joinToString(" · ").takeIf { it.isNotBlank() },
                selected = index == currentLineIndex)
        }
    }

    private fun selectLine(index: Int) {
        if (index !in urls.indices) return
        selectionStartedAtMs = SystemClock.elapsedRealtime()
        failedAttemptUrls = emptySet()
        lineSwitch.reset()
        currentLineIndex = index
        startPlayback(urls[index], "正在切换线路…")
    }

    private fun changePictureMode(mode: PictureMode) {
        pictureMode = mode
        setPictureMode(this, mode)
    }

    private fun configureSleepTimer(minutes: Int) {
        sleepTimer.set(minutes, SystemClock.elapsedRealtime())
        sleepDuration = sleepTimer.durationMinutes
        mainHandler.removeCallbacks(sleepTick)
        sleepTick.run()
    }

    /** 换台/选台的公共入口：更新当前频道状态、记录最近观看并从头开始播放。 */
    private fun startChannel(channel: Channel, index: Int, total: Int, action: String) {
        closeOverlay()
        if (channelName.isNotBlank() && channelName != channel.name) previousChannelName = channelName
        channelIndex = index
        channelName = channel.name
        channelTvgIds = channel.tvgIds
        channelLogoUrl = channel.logoUrl
        urls = channel.urls
        isCatchupPlayback = false
        totalChannels = total
        addRecentChannel(this, channel.name)
        AppLog.log("$action：$channelName（${index + 1}/$total）")
        startFromFirst()
    }

    private fun switchChannel(delta: Int) {
        val allChannels = ChannelCache.channels
        if (allChannels.isEmpty()) return

        val current = if (channelIndex in allChannels.indices) channelIndex else 0
        val newIndex = ((current + delta) % allChannels.size + allChannels.size) % allChannels.size
        startChannel(allChannels[newIndex], newIndex, allChannels.size, "换台")
    }

    private fun previousChannelIndex(): Int =
        ChannelCache.channels.indexOfFirst { it.name == previousChannelName && it.urls.isNotEmpty() }

    private fun switchToPreviousChannel() {
        playChannelAt(previousChannelIndex())
    }

    // PlayerView 会优先消费方向键，因此需要在 Activity 最外层拦截换台按键。
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (overlay == PlaybackOverlay.OPTIONS) return super.dispatchKeyEvent(event)
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)

        if (overlay == PlaybackOverlay.CHANNELS || overlay == PlaybackOverlay.GROUPS) {
            val choosingGroup = overlay == PlaybackOverlay.GROUPS
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                    if (choosingGroup) groupSelection = (groupSelection + delta).coerceIn(0, panelGroups.lastIndex)
                    else channelListSelection = (channelListSelection + delta)
                        .coerceIn(0, panelGroups[panelGroupIndex].indices.lastIndex)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.repeatCount == 0) {
                        if (choosingGroup) selectPanelGroup(groupSelection) else playPanelChannel(channelListSelection)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!choosingGroup && event.repeatCount == 0) openPanelGroups()
                    return true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.repeatCount == 0) closeOverlay()
                    return true
                }
                else -> return super.dispatchKeyEvent(event)
            }
        }

        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                finish()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (event.repeatCount == 0) openChannelList()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (event.repeatCount == 0) switchChannel(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (event.repeatCount == 0) switchChannel(1)
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.repeatCount == 0) openOverlay(PlaybackOverlay.OPTIONS)
                return true
            }
            KeyEvent.KEYCODE_INFO -> {
                showChannelInfoBriefly()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun openOverlay(next: PlaybackOverlay) {
        hidePlaybackActions()
        overlay = next
    }

    private fun closeOverlay() {
        if (overlay == PlaybackOverlay.GROUPS) {
            overlay = PlaybackOverlay.CHANNELS
        } else if (overlay != PlaybackOverlay.NONE) {
            overlay = PlaybackOverlay.NONE
            showPlaybackActionsBriefly()
        }
    }

    /** 呼出左侧悬浮频道面板，选中项定位到当前播放的频道。 */
    private fun openChannelList() {
        val allChannels = ChannelCache.channels
        if (allChannels.isEmpty()) return
        panelSnapshot = allChannels
        panelGroups = buildList {
            add(PanelGroup("all", "全部频道", allChannels.indices.toList()))
            val favorites = getFavorites(this@PlayerActivity)
            val favoriteIndices = allChannels.indices.filter { allChannels[it].name in favorites }
            if (favoriteIndices.isNotEmpty()) add(PanelGroup("favorites", "收藏频道", favoriteIndices))
            allChannels.indices.groupBy { allChannels[it].group }.forEach { (group, indices) ->
                add(PanelGroup("group:$group", group, indices))
            }
        }
        selectPanelGroup(panelGroups.indexOfFirst { it.key == lastPanelGroupKey }.coerceAtLeast(0))
    }

    private fun openPanelGroups() {
        if (panelGroups.size < 2) return
        groupSelection = panelGroupIndex
        openOverlay(PlaybackOverlay.GROUPS)
    }

    private fun selectPanelGroup(index: Int) {
        val group = panelGroups.getOrNull(index) ?: return
        panelGroupIndex = index
        lastPanelGroupKey = group.key
        channelListSelection = group.indices
            .indexOfFirst { panelSnapshot[it].name == channelName }.coerceAtLeast(0)
        openOverlay(PlaybackOverlay.CHANNELS)
    }

    private fun playPanelChannel(index: Int) {
        val snapshotIndex = panelGroups.getOrNull(panelGroupIndex)?.indices?.getOrNull(index) ?: return
        val name = panelSnapshot[snapshotIndex].name
        if (name == channelName && playerState == PlayerUiState.PLAYING && !isCatchupPlayback) {
            closeOverlay()
            return
        }
        playChannelAt(ChannelCache.channels.indexOfFirst { it.name == name })
    }

    /** 播放悬浮面板中选中的频道，并关闭面板。 */
    private fun playChannelAt(index: Int) {
        val allChannels = ChannelCache.channels
        if (index !in allChannels.indices) return
        startChannel(allChannels[index], index, allChannels.size, "选台")
        // 切换后短暂显示新频道信息，让用户确认已换台。
        showChannelInfoBriefly()
    }

    private fun startFromFirst(selectionTimeMs: Long = SystemClock.elapsedRealtime()) {
        selectionStartedAtMs = selectionTimeMs
        lineSwitch.reset()
        failedAttemptUrls = emptySet()
        val variants = ChannelCache.channels.firstOrNull { it.name == channelName }
            ?.lineQuality.orEmpty().associateBy { it.url }
        knownHlsLines = variants.values.filter { it.videoVariants.isNotEmpty() }.mapTo(mutableSetOf()) { it.url }
        decodeFits = urls.associateWith { url ->
            if (isCatchupPlayback) DecodeFit.UNKNOWN else lineDecodeFit(
                variants[url]?.videoVariants.orEmpty(), recentVideoSignal(url), DeviceVideoDecoders::classify
            )
        }
        urls = prioritizePlaybackUrls(urls, ::recentFirstFrameMs, decodeFit = { decodeFits[it] ?: DecodeFit.UNKNOWN }) { url ->
            getFailCount(this, url) + if (!isCatchupPlayback && recentlySlow(url)) 1 else 0
        }
        currentLineIndex = 0
        if (urls.isEmpty()) {
            diagnostics = PlaybackDiagnostics()
            showPlaybackError("这个频道暂时没有可用线路，请稍后再试")
            return
        }
        startPlayback(urls.first(), "正在连接直播源…")
    }

    private fun tryNextLine(
        reason: String, earlyFallback: Boolean = false, attemptId: String = diagnostics.attemptId
    ) {
        if (!lineSwitch.acceptFailure(attemptId)) return
        val failureTime = SystemClock.elapsedRealtime()
        if (earlyFallback) {
            if (!isCatchupPlayback) currentAttemptUrl?.let { url ->
                lineTimings.edit().putLong("${lineTimingKey(url)}.slow", System.currentTimeMillis()).apply()
            }
        } else recordCurrentAttempt(success = false)
        currentAttemptUrl?.let { failedAttemptUrls = failedAttemptUrls + it }
        val candidates = fallbackCandidates()
        val next = lineSwitch.choose(candidates) { decodeFits[it] != DecodeFit.INCOMPATIBLE }
        val nextIndex = next?.let(urls::indexOf)
        if (nextIndex != null) {
            currentLineIndex = nextIndex
            AppLog.log("$channelName $reason，切换到线路 ${currentLineIndex + 1}/${urls.size}")
            startPlayback(
                urls[currentLineIndex],
                "$reason，正在尝试备用线路…",
                failureTime
            )
        } else {
            showPlaybackError("$reason · 当前频道的 ${urls.size} 条线路均无法播放")
        }
    }

    private fun startPlayback(url: String, message: String, failureTime: Long? = null) {
        val exoPlayer = player ?: return
        cancelPlaybackTimeout()
        playerState = PlayerUiState.LOADING
        errorMessage = null
        loadingMessage = message
        channelInfoVisible = true
        currentAttemptUrl = url
        currentAttemptLastResult = null
        playbackStartedForAttempt = false
        attemptStartedAtMs = SystemClock.elapsedRealtime()
        fallbackFailedAtMs = failureTime
        diagnostics = PlaybackDiagnostics(
            attemptId = "attempt-${++attemptSequence}", line = currentLineIndex + 1,
            probeHit = failureTime?.let { lineSwitch.wasProbed(url) }
        )
        lineSwitch.start(diagnostics.attemptId)
        startupPolicy.startingLive = !isCatchupPlayback
        firstFrameMs = null
        playbackQuality = null
        mainHandler.removeCallbacks(markPlaybackStable)

        val mediaItemBuilder = MediaItem.Builder().setUri(url).setMediaId(diagnostics.attemptId)
        if (!isCatchupPlayback) {
            mediaItemBuilder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(PlaybackTuning.LIVE_TARGET_OFFSET_MS)
                    .setMinPlaybackSpeed(0.97f)
                    .setMaxPlaybackSpeed(1.0f)
                    .build()
            )
        }
        val mediaItem = mediaItemBuilder.build()
        exoPlayer.stop()
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
        exoPlayer.setMediaItem(mediaItem)
        failureTime?.let {
            diagnostics = diagnostics.copy(failureToStartMs = SystemClock.elapsedRealtime() - it)
        }
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        schedulePlaybackTimeout()
        probeBackupLine()
    }

    private fun probeBackupLine() {
        if (!playbackInForeground || playbackStartedForAttempt || isCatchupPlayback) return
        lineSwitch.probeBackup(parallelLineProbeEnabled(this), fallbackCandidates()) { url ->
            (url in knownHlsLines || isHlsLineUrl(url)) && decodeFits[url] != DecodeFit.INCOMPATIBLE
        }
    }

    private fun fallbackCandidates(): List<String> =
        untriedPlaybackLines(urls, currentLineIndex, failedAttemptUrls)

    private fun endLineStartup() {
        startupPolicy.startingLive = false
        lineSwitch.endStartup()
    }

    private fun updatePlaybackResolution(width: Int, height: Int) {
        if (!playbackStartedForAttempt) return
        if (width !in 160..8192 || height !in 120..4320) return
        val resolution = StreamResolution(width, height)
        playbackQuality = resolution.label
        currentAttemptUrl?.let { url ->
            ChannelCache.updateLineResolution(channelName, url, resolution)
        }
    }

    /** 每次播放尝试只记一次结果，避免错误回调和超时回调重复累计。 */
    private fun recordCurrentAttempt(success: Boolean) {
        val url = currentAttemptUrl ?: return
        if (currentAttemptLastResult == success) return
        currentAttemptLastResult = success
        recordLineResult(this, url, success)
        if (success && !isCatchupPlayback) firstFrameMs?.let { sample ->
            val key = lineTimingKey(url)
            val signal = diagnostics.signal?.takeIf { it.complete }
            lineTimings.edit()
                .putLong(key, smoothFirstFrameMs(recentFirstFrameMs(url), sample))
                .putLong("$key.time", System.currentTimeMillis())
                .remove("$key.slow")
                .putString("$key.video", signal?.let { "${it.mime} ${it.width} ${it.height} ${it.fps}" })
                .apply()
        }
        AppLog.log("$channelName 线路 ${currentLineIndex + 1}${if (success) "播放成功" else "播放失败，已记录"}")
    }

    private fun lineTimingKey(url: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun recentFirstFrameMs(url: String): Long? {
        val key = lineTimingKey(url)
        val age = System.currentTimeMillis() - lineTimings.getLong("$key.time", 0L)
        return lineTimings.getLong(key, 0L).takeIf { it > 0 && age in 0..604_800_000L }
    }

    private fun recentlySlow(url: String): Boolean =
        System.currentTimeMillis() - lineTimings.getLong("${lineTimingKey(url)}.slow", 0L) in 0..3_600_000L

    private fun recentVideoSignal(url: String): VideoSignal? {
        if (recentFirstFrameMs(url) == null) return null
        val parts = lineTimings.getString("${lineTimingKey(url)}.video", null)?.split(' ') ?: return null
        if (parts.size != 4) return null
        return VideoSignal(parts[0], parts[1].toIntOrNull() ?: return null,
            parts[2].toIntOrNull() ?: return null, parts[3].toFloatOrNull() ?: return null)
    }

    private fun showPlaybackError(message: String) {
        cancelPlaybackTimeout()
        mainHandler.removeCallbacks(markPlaybackStable)
        player?.stop()
        errorMessage = message
        playerState = PlayerUiState.ERROR
    }

    private fun showChannelInfoBriefly() {
        channelInfoVisible = true
        mainHandler.removeCallbacks(hideChannelInfo)
        mainHandler.postDelayed(hideChannelInfo, CHANNEL_INFO_DURATION_MS)
    }

    private fun showPlaybackActionsBriefly() {
        if (overlay != PlaybackOverlay.NONE) return
        playbackActionsVisible = true
        mainHandler.removeCallbacks(hidePlaybackActionsRunnable)
        mainHandler.postDelayed(hidePlaybackActionsRunnable, PLAYBACK_ACTIONS_DURATION_MS)
    }

    private fun hidePlaybackActions() {
        mainHandler.removeCallbacks(hidePlaybackActionsRunnable)
        playbackActionsVisible = false
    }

    private fun cancelPlaybackTimeout() {
        lineSwitch.cancelTimeout()
    }

    private fun schedulePlaybackTimeout() {
        val recentTiming = if (playbackStartedForAttempt || isCatchupPlayback) null
            else currentAttemptUrl?.let(::recentFirstFrameMs)
        val timeout = PlaybackTuning.timeoutMs(playbackStartedForAttempt, hasAlternateLine(), recentTiming)
        val elapsed = if (playbackStartedForAttempt) 0L else SystemClock.elapsedRealtime() - attemptStartedAtMs
        lineSwitch.armTimeout(timeout - elapsed) { id ->
            if (playbackInForeground && player?.playWhenReady == true &&
                (playerState == PlayerUiState.LOADING || !playbackStartedForAttempt)) {
                val earlyFallback = !playbackStartedForAttempt && hasAlternateLine()
                tryNextLine(if (playbackStartedForAttempt) "缓冲超时" else "首帧超时", earlyFallback, id)
            }
        }
    }

    private fun hasAlternateLine(): Boolean =
        fallbackCandidates().isNotEmpty()

    private fun scheduleStablePlaybackMark() {
        mainHandler.removeCallbacks(markPlaybackStable)
        if (currentAttemptLastResult != true && player?.isPlaying == true) {
            mainHandler.postDelayed(markPlaybackStable, PlaybackTuning.STABLE_PLAYBACK_MS)
        }
    }

    override fun onResume() {
        super.onResume()
        if (sleepTimer.isExpired(SystemClock.elapsedRealtime())) {
            finish()
            return
        }
        playbackInForeground = true
        if (playerState != PlayerUiState.ERROR && resumePlayback) {
            if (player?.playerError != null) {
                currentAttemptUrl?.let { startPlayback(it, "正在重新连接…") }
                return
            }
            lineSwitch.start(diagnostics.attemptId)
            if (!playbackStartedForAttempt && selectionStartedAtMs == null) {
                attemptStartedAtMs = SystemClock.elapsedRealtime()
            }
            player?.play()
            if (playerState == PlayerUiState.LOADING || !playbackStartedForAttempt) {
                schedulePlaybackTimeout()
                probeBackupLine()
            } else if (playerState == PlayerUiState.PLAYING) {
                scheduleStablePlaybackMark()
            }
        }
        updateScreenAwake()
    }

    override fun onPause() {
        playbackInForeground = false
        lineSwitch.reset()
        resumePlayback = player?.playWhenReady == true
        firstFrameMs = null
        selectionStartedAtMs = null
        fallbackFailedAtMs = null
        updateScreenAwake()
        cancelPlaybackTimeout()
        mainHandler.removeCallbacks(markPlaybackStable)
        mainHandler.removeCallbacks(hideChannelInfo)
        mainHandler.removeCallbacks(hidePlaybackActionsRunnable)
        player?.pause()
        super.onPause()
    }

    private fun updateScreenAwake() {
        val activeVideo = player?.let {
            it.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                it.playWhenReady &&
                it.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                (it.playbackState == Player.STATE_READY || it.playbackState == Player.STATE_BUFFERING)
        } == true
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val keepAwake = playbackInForeground && activeVideo
        if (keepAwake == ((window.attributes.flags and flag) != 0)) return
        if (keepAwake) window.addFlags(flag) else window.clearFlags(flag)
    }

    override fun onStop() {
        cancelPlaybackTimeout()
        mainHandler.removeCallbacks(markPlaybackStable)
        mainHandler.removeCallbacks(hideChannelInfo)
        mainHandler.removeCallbacks(hidePlaybackActionsRunnable)
        player?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URLS = "channel_urls"
        private const val EXTRA_NAME = "channel_name"
        private const val EXTRA_IS_CATCHUP = "is_catchup_playback"
        private const val EXTRA_SELECTION_STARTED = "selection_started"
        private const val CHANNEL_INFO_DURATION_MS = 4_000L
        private const val PLAYBACK_ACTIONS_DURATION_MS = 4_000L

        fun createIntent(context: Context, channel: Channel): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_SELECTION_STARTED, SystemClock.elapsedRealtime())
                .putStringArrayListExtra(EXTRA_URLS, ArrayList(channel.urls))
                .putExtra(EXTRA_NAME, channel.name)

        fun createCatchupIntent(context: Context, channel: Channel, programme: Programme): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_SELECTION_STARTED, SystemClock.elapsedRealtime())
                .putStringArrayListExtra(EXTRA_URLS, ArrayList(catchupPlaybackUrls(channel, programme)))
                .putExtra(EXTRA_NAME, channel.name)
                .putExtra(EXTRA_IS_CATCHUP, true)
    }
}

@UnstableApi
@Composable
fun PlayerScreen(
    player: ExoPlayer?,
    playerState: PlayerUiState,
    errorMessage: String?,
    channelName: String,
    channelPosition: String,
    channelTvgIds: List<String>,
    channelLogoUrl: String?,
    loadingMessage: String,
    linePosition: String,
    playbackQuality: String?,
    channelInfoVisible: Boolean,
    channels: List<Channel>,
    channelListVisible: Boolean,
    channelListSelection: Int,
    playingIndex: Int,
    onChannelSelected: (Int) -> Unit,
    onOpenChannels: () -> Unit,
    onCloseChannels: () -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    pictureMode: PictureMode = PictureMode.FIT,
    onOpenMenu: () -> Unit = {},
    playbackActionsVisible: Boolean = true,
    onPlaybackActionsChanged: (Boolean) -> Unit = {},
    channelGroupLabel: String? = null,
    onNextChannelGroup: (() -> Unit)? = null,
    optionsVisible: Boolean = false,
    groupChoices: List<String> = emptyList(),
    groupSelection: Int = 0,
    onGroupSelected: (Int) -> Unit = {}
) {
    BackHandler(enabled = channelListVisible) { onCloseChannels() }
    val context = LocalContext.current
    val isTv = isTvDevice(context)
    val channelButtonFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val optionsButtonFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    var hasOpenedOptions by remember { mutableStateOf(false) }
    LaunchedEffect(optionsVisible) {
        if (optionsVisible) hasOpenedOptions = true
        else if (hasOpenedOptions && !channelListVisible) {
            androidx.compose.runtime.withFrameNanos { }
            optionsButtonFocus.requestFocus()
        }
    }
    var hasOpenedChannels by remember { mutableStateOf(false) }
    LaunchedEffect(channelListVisible) {
        if (channelListVisible) hasOpenedChannels = true
        else if (hasOpenedChannels) {
            onPlaybackActionsChanged(true)
            androidx.compose.runtime.withFrameNanos { }
            if (!isTv) channelButtonFocus.requestFocus()
        }
    }
    var epgRefreshTick by remember { mutableIntStateOf(0) }
    var playerControllerWasVisible by remember(player) { mutableStateOf(false) }
    val latestPlayerState = androidx.compose.runtime.rememberUpdatedState(playerState)
    val latestActionsCallback = androidx.compose.runtime.rememberUpdatedState(onPlaybackActionsChanged)
    LaunchedEffect(playerState) {
        if (playerState != PlayerUiState.PLAYING) playerControllerWasVisible = false
    }
    val lifecycle = (context as ComponentActivity).lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                refreshConfiguredEpg(context)
                epgRefreshTick++
                delay(60_000)
            }
        }
    }
    LaunchedEffect(channelTvgIds, channelInfoVisible, channelListVisible) {
        if (!channelInfoVisible && !channelListVisible) return@LaunchedEffect
        // EPG 可能在进入播放页后才下载完成，先快速刷新两次，之后按节目单粒度刷新。
        delay(1_000)
        epgRefreshTick++
        delay(2_000)
        epgRefreshTick++
        while (true) {
            delay(30_000)
            epgRefreshTick++
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        val lineDetails = listOfNotNull(
            linePosition.takeIf { it.isNotBlank() },
            playbackQuality
        ).joinToString(" · ")
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                PlayerView(context).apply {
                    this.player = player
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    controllerShowTimeoutMs = 3_000
                    controllerAutoShow = false
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                        if (latestPlayerState.value == PlayerUiState.PLAYING) {
                            if (visibility == View.VISIBLE) {
                                playerControllerWasVisible = true
                                latestActionsCallback.value(true)
                            } else if (playerControllerWasVisible) {
                                latestActionsCallback.value(false)
                            }
                        }
                    })
                }
            },
            update = { view ->
                view.player = player
                view.useController = playerState == PlayerUiState.PLAYING && !channelListVisible && !optionsVisible
                view.resizeMode = when (pictureMode) {
                    PictureMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    PictureMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    PictureMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                }
            }
        )

        when (playerState) {
            PlayerUiState.LOADING -> Box(
                modifier = Modifier.fillMaxSize().background(Color(0xB3000000)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        modifier = Modifier.width(36.dp).height(36.dp),
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.dp
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Text(
                        channelName,
                        color = Color.White,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(loadingMessage, color = Color(0xFFD2D6DA), fontSize = 14.sp)
                    if (linePosition.isNotEmpty()) {
                        Text(linePosition, color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
                    }
                }
            }

            PlayerUiState.ERROR -> Box(
                modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("暂时无法播放", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.error)
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        errorMessage ?: "未知错误",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 15.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 48.dp)
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    Text(channelName, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                    Spacer(modifier = Modifier.height(22.dp))
                    FormActions(
                        primary = UiAction(
                            label = "重新尝试",
                            icon = UiIcons.Refresh,
                            accentColor = UiColors.Refresh,
                            onClick = onRetry
                        ),
                        secondary = UiAction(
                            label = "返回频道",
                            icon = UiIcons.ArrowLeft,
                            accentColor = UiColors.Info,
                            onClick = onBack
                        ),
                        modifier = Modifier.widthIn(max = 420.dp),
                        stackOnCompact = true
                    )
                }
            }

            PlayerUiState.PLAYING -> if (channelInfoVisible) {
                val schedule = remember(channelTvgIds, epgRefreshTick) {
                    EpgCache.schedule(channelTvgIds)
                }
                Column(
                    modifier = Modifier
                        .safeDrawingPadding()
                        .padding(start = 16.dp, top = 72.dp, end = 16.dp, bottom = 16.dp)
                        .widthIn(max = 420.dp)
                        .fillMaxWidth()
                        .glassSurface(shape = AppleUi.Panel)
                        .padding(16.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ChannelLogo(
                            name = channelName,
                            logoUrl = channelLogoUrl,
                            size = 52.dp,
                            selected = false
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                channelName,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                schedule.current?.let { "正在播  ${it.title}" } ?: lineDetails,
                                color = AppleUi.Secondary,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            schedule.next?.let { next ->
                                Text(
                                    "接下来  ${formatProgrammeTime(next)}  ${next.title}",
                                    color = UiColors.Info,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(listOf(channelPosition, lineDetails).filter { it.isNotBlank() }.joinToString(" · "),
                        color = AppleUi.Secondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        if (!channelListVisible && !optionsVisible &&
            (playerState != PlayerUiState.PLAYING || playbackActionsVisible)) {
            Row(
                modifier = Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ToolbarAction(UiIcons.Sliders, "播放选项", onOpenMenu,
                    modifier = Modifier.focusRequester(optionsButtonFocus), showLabel = true)
                if (!isTv) {
                    ToolbarAction(UiIcons.List, "频道", onOpenChannels,
                        modifier = Modifier.focusRequester(channelButtonFocus), showLabel = true)
                }
            }
        }

        // 左侧悬浮频道列表：覆盖在画面上选台，不用返回列表页。
        if (channelListVisible) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.24f)).clickable { onCloseChannels() })
            ChannelSelectOverlay(
                channels = channels,
                selectedIndex = channelListSelection,
                playingIndex = playingIndex,
                epgRevision = epgRefreshTick,
                onChannelSelected = onChannelSelected,
                onClose = onCloseChannels,
                groupLabel = channelGroupLabel,
                onNextGroup = onNextChannelGroup,
                groupChoices = groupChoices,
                groupSelection = groupSelection,
                onGroupSelected = onGroupSelected
            )
        }
    }
}

/**
 * 播放页左侧悬浮的频道选择面板。
 * 选择由 Activity 的 dispatchKeyEvent 驱动（方向键移动、OK 播放、BACK/LEFT 关闭），
 * 这里只负责渲染：当前播放频道带播放图标，选中项高亮。
 */
@Composable
fun ChannelSelectOverlay(
    channels: List<Channel>,
    selectedIndex: Int,
    playingIndex: Int,
    epgRevision: Int,
    onChannelSelected: (Int) -> Unit,
    onClose: () -> Unit,
    groupLabel: String? = null,
    onNextGroup: (() -> Unit)? = null,
    groupChoices: List<String> = emptyList(),
    groupSelection: Int = 0,
    onGroupSelected: (Int) -> Unit = {}
) {
    val choosingGroup = groupChoices.isNotEmpty()
    val listState = androidx.compose.runtime.key(choosingGroup) { rememberLazyListState() }
    // 选中项变化时滚动到可见位置（居中附近）。用无动画的 scrollToItem，
    // 避免逐帧动画在低端/模拟器环境造成主线程卡顿。
    LaunchedEffect(channels, selectedIndex, choosingGroup, groupSelection) {
        val target = if (choosingGroup) groupSelection else selectedIndex
        val visible = listState.layoutInfo.visibleItemsInfo
        if (visible.none { it.index == target }) listState.scrollToItem(target.coerceAtLeast(0))
    }

    // 手机窄屏按屏幕比例取宽，电视/平板用固定宽度（窄一点，少遮挡视频）。
    val panelWidthModifier = if (rememberWindowType() == WindowType.COMPACT) {
        Modifier.fillMaxWidth(0.88f)
    } else {
        Modifier.width(320.dp)
    }
    Column(
        modifier = Modifier
            .safeDrawingPadding()
            .padding(12.dp)
            .fillMaxHeight()
            .then(panelWidthModifier)
            .glassSurface(shape = AppleUi.Panel)
            .padding(vertical = 14.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (choosingGroup) "选择分组" else groupLabel ?: "频道列表",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (!choosingGroup) Text(
                "${channels.size} 个频道",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp
            )
            if (!choosingGroup && onNextGroup != null) {
                ToolbarAction(UiIcons.List, "选择分组", onNextGroup, showLabel = false)
            }
            if (choosingGroup) ToolbarAction(UiIcons.ChevronLeft, "返回频道列表", onClose, showLabel = false)
            else ToolbarAction(UiIcons.X, "关闭频道列表", onClose, showLabel = false)
        }
        Spacer(modifier = Modifier.height(6.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            // 频道列表在播放过程中是静态的，用索引做 key 即可，避免重名频道引发冲突。
            if (choosingGroup) itemsIndexed(groupChoices) { index, group ->
                PlaybackOptionRow(PlaybackChoice(index.toString(), group, selected = index == groupSelection)) {
                    onGroupSelected(index)
                }
            }
            else itemsIndexed(channels) { index, channel ->
                val selected = index == selectedIndex
                val playing = index == playingIndex
                // EPG 节目名：面板打开时显示"正在播什么"。
                val nowPlaying = remember(channel, epgRevision) { currentProgrammeTitle(channel) }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable { onChannelSelected(index) }
                        .background(
                            if (selected) SolidColor(UiColors.Info.copy(alpha = 0.08f))
                            else SolidColor(Color.Transparent),
                            MaterialTheme.shapes.small
                        )
                        .border(
                            2.dp,
                            if (selected) UiColors.Info else Color.Transparent,
                            MaterialTheme.shapes.small
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        (index + 1).toString().padStart(3, '0'),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                        modifier = Modifier.width(30.dp)
                    )
                    ChannelLogo(channel, size = 40.dp)
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            channel.name,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (nowPlaying != null) {
                            Text(
                                nowPlaying,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (playing) {
                        Icon(
                            UiIcons.Play,
                            contentDescription = "正在播放",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

private val programmeTimeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

private fun formatProgrammeTime(programme: Programme): String =
    programmeTimeFormat.format(programme.start.toInstant().atZone(ZoneId.systemDefault()))
