package com.lume.app.ui.screens

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lume.app.ui.components.BookmarkNoteDialog
import com.lume.app.ui.components.LocalNavExiting
import com.lume.app.ui.components.PageBookmarkRow
import com.lume.app.ui.components.SheetHeader
import com.lume.app.ui.components.TranslationPickerSheet
import com.lume.app.ui.components.translationLabel
import com.lume.app.ui.nav.openTitleFromReader
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import com.lume.app.domain.page.PageRect
import com.lume.app.domain.page.PanelOrder
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import android.os.Build
import android.util.Log
import com.lume.app.data.prefs.ReaderSettings
import com.lume.app.data.library.ReadingLists
import com.lume.app.ui.components.shareFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.withContext
import java.io.File
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.graphics.luminance
import com.lume.app.ui.theme.LumeTheme
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import com.lume.app.ui.components.LumeBottomSheet
import com.lume.app.ui.components.rememberEasyDismissSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.navigation.NavHostController
import com.lume.app.LocalAppContainer
import com.lume.app.R
import com.lume.app.domain.ReaderMode
import com.lume.app.domain.ReaderTheme
import com.lume.app.ui.components.AnimatedLoadState
import com.lume.app.ui.components.ErrorRetryBox
import com.lume.app.ui.components.LoadState
import com.lume.app.ui.components.LoadingBox
import com.lume.app.ui.components.ReaderDimOverlay
import com.lume.app.ui.components.loadStateOf
import com.lume.app.ui.nav.Routes
import com.lume.app.ui.theme.AppColors
import com.lume.app.ui.theme.Motion
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReaderScreen(
    nav: NavHostController,
    sourceId: String,
    titleId: String,
    chapterId: String,
    page: Int? = null,
    offset: Float? = null,
) {
    val container = LocalAppContainer.current
    val vm: ReaderViewModel = viewModel {
        ReaderViewModel(container, sourceId, titleId, chapterId, page, offset, createSavedStateHandle())
    }
    // Leaving the app or the screen: save now instead of waiting for the debounce.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.flush() }

    val settings = vm.settings
    var chromeVisible by rememberSaveable { mutableStateOf(true) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var bookmarksOpen by rememberSaveable { mutableStateOf(false) }
    var translationsOpen by rememberSaveable { mutableStateOf(false) }
    var noteFor by rememberSaveable { mutableStateOf<Long?>(null) }
    val translations = remember(vm.currentChapterId, vm.chapters) { vm.translations }
    val translationLabelOrNull = vm.currentChapter?.takeIf { translations.isNotEmpty() }?.let(::translationLabel)
    val inLibrary by vm.inLibrary.collectAsState()
    val pageBookmarks by vm.pageBookmarks.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val systemDark = isSystemInDarkTheme()
    /** +1 = next page, -1 = previous; collected by whichever reader mode is active. */
    val pageTurns = remember { MutableSharedFlow<Int>(extraBufferCapacity = 64) }
    /** A page of the current chapter picked on the slider; only the latest one matters. */
    val pageSeeks = remember { MutableSharedFlow<Int>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST) }
    var autoScroll by rememberSaveable { mutableStateOf(false) }
    // Auto-scroll is a webtoon feature; switching to a paged mode turns it off.
    LaunchedEffect(settings.mode) { if (settings.mode != ReaderMode.Webtoon) autoScroll = false }
    LaunchedEffect(settings.guidedPanels) { if (settings.guidedPanels) autoScroll = false }
    val context = LocalContext.current
    val pageSaved = stringResource(R.string.reader_page_saved)
    val pageFailed = stringResource(R.string.reader_page_failed)
    val focusRequester = remember { FocusRequester() }
    val view = LocalView.current
    val bookmarkAdded = stringResource(R.string.reader_bookmark_added)
    val addNote = stringResource(R.string.reader_bookmark_add_note)
    val bookmarkDeleted = stringResource(R.string.bookmark_deleted)
    val undoLabel = stringResource(R.string.action_undo)
    val lastChapterMsg = stringResource(R.string.reader_last_chapter)
    val firstChapterMsg = stringResource(R.string.reader_first_chapter)
    // Running into the end (swipe, tap zone, volume key): say so, at most every few seconds.
    var lastEdgeAt by remember { mutableLongStateOf(0L) }
    val onEdge: (Boolean) -> Unit = { forward ->
        val now = System.currentTimeMillis()
        val missing = !vm.hasChapterBeyondStrip(forward)
        if (missing && vm.currentChapter != null && now - lastEdgeAt > EDGE_NOTICE_GAP_MS) {
            lastEdgeAt = now
            scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(if (forward) lastChapterMsg else firstChapterMsg, duration = SnackbarDuration.Short)
            }
        }
    }
    DisposableEffect(view, settings.keepScreenOn) {
        view.keepScreenOn = settings.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    // Fullscreen: when the controls hide, the status and navigation bars hide with them
    // (a swipe from the edge peeks them; a tap on the page restores everything).
    val activity = LocalActivity.current
    ReaderWindowEffects(activity, settings)
    val window = activity?.window
    val insetsController = remember(window, view) {
        window?.let { WindowCompat.getInsetsController(it, view) }
    }
    // Leaving (Back, or a back gesture in progress): bars come back before the next screen shows,
    // and since the shell no longer pads for them, nothing resizes either way.
    val exiting = LocalNavExiting.current
    val hideSystemBars = settings.immersive && !chromeVisible && !settingsOpen && !bookmarksOpen && !translationsOpen && !exiting
    LaunchedEffect(insetsController, hideSystemBars) {
        insetsController?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hideSystemBars) {
            insetsController?.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    DisposableEffect(insetsController) {
        onDispose { insetsController?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    // The chrome is always dark, so the system bar icons are white while reading.
    DisposableEffect(insetsController) {
        val previousStatus = insetsController?.isAppearanceLightStatusBars
        val previousNav = insetsController?.isAppearanceLightNavigationBars
        insetsController?.isAppearanceLightStatusBars = false
        insetsController?.isAppearanceLightNavigationBars = false
        onDispose {
            previousStatus?.let { insetsController?.isAppearanceLightStatusBars = it }
            previousNav?.let { insetsController?.isAppearanceLightNavigationBars = it }
        }
    }

    // Landscape or a large tablet: room for two-page spreads ("Auto"), and no splitting.
    val windowSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val wideScreen = windowSize.width > windowSize.height || with(density) { windowSize.width.toDp() } >= WIDE_SCREEN_DP.dp
    LaunchedEffect(wideScreen) { vm.onWideScreen(wideScreen) }

    val readerBg = when (settings.theme) {
        ReaderTheme.Light -> Color(0xFFF2F2F2)
        ReaderTheme.Dark -> Color.Black
        ReaderTheme.System -> if (systemDark) Color.Black else Color(0xFFF2F2F2)
    }

    // A chapter whose own source failed came from another one: say which, once.
    val fallbackNotice = vm.fallbackNotice
    LaunchedEffect(fallbackNotice) {
        if (fallbackNotice != null) {
            snackbar.showSnackbar(fallbackNotice, duration = SnackbarDuration.Short)
            vm.clearFallbackNotice()
        }
    }

    /** The current page's bytes, extension and file name; null (with a message) when it can't be read. */
    suspend fun currentPage(): Triple<ByteArray, String, String>? {
        val chapter = vm.currentChapter ?: return null
        val page = vm.loaded.firstOrNull { chapterIdsMatch(it.chapter.id, vm.currentChapterId) }?.pages?.getOrNull(vm.currentPageIndex)
            ?: return null
        return runCatching { readerPageBytes(context, page.imageUrl) }
            .onFailure { snackbar.showSnackbar(pageFailed, duration = SnackbarDuration.Short) }
            .getOrNull()
            ?.let { (bytes, ext) -> Triple(bytes, ext, pageFileName(vm.titleName, chapter.title, vm.currentPageIndex)) }
    }

    val panelCaption = stringResource(R.string.panel_share_text, vm.titleName, vm.currentChapter?.title.orEmpty())

    // Android 9 and older: saving goes through the file picker, so no storage permission is needed.
    var pendingSave by remember { mutableStateOf<ByteArray?>(null) }
    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/*")) { uri ->
        val bytes = pendingSave
        pendingSave = null
        if (uri != null && bytes != null) {
            scope.launch {
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("write")
                    }
                }.isSuccess
                snackbar.showSnackbar(if (ok) pageSaved else pageFailed, duration = SnackbarDuration.Short)
            }
        }
    }

    suspend fun shareImage(bytes: ByteArray, ext: String, name: String, caption: String) {
        val file = runCatching {
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, ReadingLists.SHARED_DIR).apply { mkdirs() }
                File(dir, "page.$ext").apply { writeBytes(bytes) }
            }
        }.getOrNull() ?: return
        // The link lets whoever gets the page find the chapter.
        val link = vm.currentChapter?.url?.takeIf { it.startsWith("http") }
        shareFile(context, file, mimeOf(ext), name, text = listOfNotNull(caption, link).joinToString("\n"))
    }

    suspend fun saveImage(bytes: ByteArray, ext: String, name: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val ok = runCatching { savePageToPictures(context, bytes, ext, name) }.isSuccess
            snackbar.showSnackbar(if (ok) pageSaved else pageFailed, duration = SnackbarDuration.Short)
        } else {
            pendingSave = bytes
            saveAs.launch("$name.$ext")
        }
    }

    fun sharePage() {
        scope.launch {
            val (bytes, ext, name) = currentPage() ?: return@launch
            shareImage(bytes, ext, name, caption = name)
        }
    }

    fun savePage() {
        scope.launch {
            val (bytes, ext, name) = currentPage() ?: return@launch
            saveImage(bytes, ext, name)
        }
    }

    fun sharePanel() {
        scope.launch {
            val url = vm.loaded.firstOrNull { chapterIdsMatch(it.chapter.id, vm.currentChapterId) }
                ?.pages?.getOrNull(vm.currentPageIndex)?.imageUrl ?: return@launch
            val (bytes, ext, name) = currentPage() ?: return@launch
            // Panels are a help, not a must: without them the box is dragged by hand.
            val layout = runCatching { container.pageAnalyzer.analyze(url) }.getOrNull()
            vm.openPanelShare(PanelSharePage(bytes, ext, name, layout))
        }
    }

    fun bookmarkHere() {
        vm.addPageBookmark { id ->
            scope.launch {
                val result = snackbar.showSnackbar(bookmarkAdded, actionLabel = addNote, duration = SnackbarDuration.Short)
                if (result == SnackbarResult.ActionPerformed) noteFor = id
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(readerBg)
            .pauseEnhancingOnTouch(settings.enhancePages)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (!settings.volumeKeys || settingsOpen) return@onPreviewKeyEvent false
                val delta = when (event.nativeKeyEvent.keyCode) {
                    android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> 1
                    android.view.KeyEvent.KEYCODE_VOLUME_UP -> -1
                    else -> return@onPreviewKeyEvent false
                }
                // Consume both down and up so the system volume does not change.
                if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                    pageTurns.tryEmit(delta)
                }
                true
            },
    ) {
        val loading = vm.loading || !vm.settingsReady
        LaunchedEffect(loading, settingsOpen) {
            if (!loading && !settingsOpen) runCatching { focusRequester.requestFocus() }
        }
        AnimatedLoadState(
            state = loadStateOf(loading, vm.error),
            modifier = Modifier.fillMaxSize(),
        ) { pane ->
            when (pane) {
                LoadState.Loading -> ReaderPageTheme(readerBg) {
                    Box(Modifier.fillMaxSize()) {
                        LoadingBox()
                        ReaderBackBar(vm.titleName, vm.currentChapter?.title.orEmpty(), onBack = { nav.popBackStack() }, dark = readerBg.luminance() < 0.5f)
                    }
                }
                LoadState.Error -> ReaderPageTheme(readerBg) {
                    Box(Modifier.fillMaxSize()) {
                        ErrorRetryBox(
                            message = vm.error.orEmpty(),
                            onRetry = vm::retry,
                            onCloudflare = vm.cloudflareUri?.let { { vm.solveChallenge() } },
                        )
                        ReaderBackBar(vm.titleName, vm.currentChapter?.title.orEmpty(), onBack = { nav.popBackStack() }, dark = readerBg.luminance() < 0.5f)
                    }
                }
                else -> Box(Modifier.fillMaxSize()) {
                    val toggleChrome = { chromeVisible = !chromeVisible }
                    val hideChrome = { if (settings.immersive) chromeVisible = false }
                    val colorFilter = remember(settings.colorFilter, settings.eInk) { readerColorFilter(settings) }
                    key(vm.session) {
                      ReaderPageTheme(readerBg) {
                        when (settings.mode) {
                            ReaderMode.Webtoon -> WebtoonReader(
                                vm = vm,
                                pageTurns = pageTurns,
                                pageSeeks = pageSeeks,
                                colorFilter = colorFilter,
                                readerBg = readerBg,
                                autoScroll = autoScroll,
                                onAutoScrollStop = { autoScroll = false },
                                onSingleTap = toggleChrome,
                                onUserScroll = hideChrome,
                                onEdge = onEdge,
                            )
                            ReaderMode.Ltr, ReaderMode.Rtl -> PagedReader(
                                vm = vm,
                                pageTurns = pageTurns,
                                pageSeeks = pageSeeks,
                                colorFilter = colorFilter,
                                readerBg = readerBg,
                                onToggleChrome = toggleChrome,
                                onUserScroll = hideChrome,
                                onEdge = onEdge,
                            )
                        }
                      }
                    }

                    // Night dimming above the pages, below the controls.
                    ReaderDimOverlay(settings.dim)
                    AnimatedVisibility(
                        visible = chromeVisible,
                        modifier = Modifier.align(Alignment.TopCenter),
                        enter = Motion.barEnterFromTop,
                        exit = Motion.barExitToTop,
                    ) {
                        ReaderTopBar(
                            titleName = vm.titleName,
                            chapterTitle = vm.currentChapter?.title.orEmpty(),
                            inLibrary = inLibrary,
                            onBack = { nav.popBackStack() },
                            onOpenTitle = { nav.openTitleFromReader(sourceId, titleId) },
                            onToggleLibrary = vm::toggleLibrary,
                            onSettings = { settingsOpen = true },
                            onSharePage = ::sharePage,
                            onSharePanel = ::sharePanel,
                            onSavePage = ::savePage,
                            guidedPanels = settings.guidedPanels.takeIf { settings.mode != ReaderMode.Webtoon },
                            onToggleGuidedPanels = { vm.updateSettings(settings.copy(guidedPanels = !settings.guidedPanels), commit = true) },
                            translation = translationLabelOrNull,
                            onTranslation = { translationsOpen = true },
                        )
                    }
                    Column(
                        modifier = Modifier.align(Alignment.BottomCenter),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (settings.enhancePages) {
                            EnhancingBadge(
                                pageNumber = { url ->
                                    vm.strip.firstNotNullOfOrNull { item ->
                                        (item as? ReaderStripItem.Page)?.takeIf { it.page.imageUrl == url }?.indexInChapter?.plus(1)
                                    }
                                },
                                modifier = Modifier
                                    .padding(bottom = 8.dp)
                                    .then(if (chromeVisible) Modifier else Modifier.windowInsetsPadding(WindowInsets.navigationBarsIgnoringVisibility)),
                            )
                        }
                        SnackbarHost(
                            snackbar,
                            modifier = if (chromeVisible) Modifier else Modifier.windowInsetsPadding(WindowInsets.navigationBarsIgnoringVisibility),
                        )
                        AnimatedVisibility(
                            visible = chromeVisible,
                            enter = Motion.barEnterFromBottom,
                            exit = Motion.barExitToBottom,
                        ) {
                            ReaderBottomBar(
                                pageLabel = vm.currentChapterPageCount.takeIf { it > 0 && !settings.hidePageNumber }
                                    ?.let { stringResource(R.string.reader_page_position, vm.currentPageIndex + 1, it) },
                                pageIndex = vm.currentPageIndex,
                                pageCount = vm.currentChapterPageCount,
                                reversed = settings.mode == ReaderMode.Rtl,
                                onSeek = { pageSeeks.tryEmit(it) },
                                autoScroll = autoScroll.takeIf { settings.mode == ReaderMode.Webtoon && !settings.guidedPanels },
                                onToggleAutoScroll = {
                                    if (!settings.guidedPanels) {
                                        autoScroll = !autoScroll
                                        if (autoScroll && settings.immersive) chromeVisible = false
                                    }
                                },
                                hasPrev = vm.neighbours.previous != null,
                                hasNext = vm.neighbours.next != null,
                                onPrev = { vm.goChapter(-1) },
                                onNext = { vm.goChapter(1) },
                                onChapters = { nav.navigate(Routes.chapters(sourceId, titleId)) },
                                onBookmark = ::bookmarkHere,
                                onBookmarkList = { bookmarksOpen = true },
                                onSettings = { settingsOpen = true },
                            )
                        }
                    }
                }
            }
        }
    }

    if (translationsOpen) {
        TranslationPickerSheet(
            copies = translations,
            currentId = vm.currentChapterId,
            onPick = vm::switchTranslation,
            onDismiss = { translationsOpen = false },
        )
    }

    if (settingsOpen) {
        val sheetState = rememberEasyDismissSheetState()
        LumeBottomSheet(
            onDismissRequest = { settingsOpen = false },
            sheetState = sheetState,
            containerColor = AppColors.surface,
        ) {
            ReaderSettingsSheet(
                settings = settings,
                onClose = {
                    scope.launch { sheetState.hide() }.invokeOnCompletion { settingsOpen = false }
                },
                onChange = { next -> vm.updateSettings(next, commit = false) },
                onCommit = { next -> vm.updateSettings(next, commit = true) },
                onSaveForTitle = vm::saveSettingsForTitle,
                onReset = vm::resetSettings,
            )
        }
    }

    if (bookmarksOpen) {
        val sheetState = rememberEasyDismissSheetState()
        LumeBottomSheet(
            onDismissRequest = { bookmarksOpen = false },
            sheetState = sheetState,
            containerColor = AppColors.surface,
        ) {
            SheetHeader(
                stringResource(R.string.bookmarks_title),
                Modifier.padding(horizontal = 16.dp),
                onClose = { scope.launch { sheetState.hide() }.invokeOnCompletion { bookmarksOpen = false } },
            )
            if (pageBookmarks.isEmpty()) {
                Text(
                    stringResource(R.string.bookmarks_empty),
                    color = AppColors.textSecondary,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                )
            } else {
                LazyColumn(modifier = Modifier.padding(bottom = 16.dp)) {
                    itemsIndexed(pageBookmarks, key = { _, b -> b.id }) { _, bookmark ->
                        PageBookmarkRow(
                            bookmark = bookmark,
                            onOpen = {
                                scope.launch { sheetState.hide() }.invokeOnCompletion { bookmarksOpen = false }
                                vm.jumpTo(bookmark)
                            },
                            onDelete = {
                                vm.deletePageBookmark(bookmark.id)
                                scope.launch {
                                    snackbar.currentSnackbarData?.dismiss()
                                    val result = snackbar.showSnackbar(
                                        bookmarkDeleted,
                                        actionLabel = undoLabel,
                                        duration = SnackbarDuration.Short,
                                    )
                                    if (result == SnackbarResult.ActionPerformed) vm.restorePageBookmark(bookmark)
                                }
                            },
                            containerColor = AppColors.surface,
                        )
                    }
                }
            }
            // The reader's own host sits behind the sheet; this one shows the same state (Undo) above it.
            SnackbarHost(snackbar)
        }
    }

    vm.panelShare?.let { page ->
        PanelShareDialog(
            page = page,
            onDismiss = { vm.closePanelShare() },
            onShare = { bytes, ext ->
                vm.closePanelShare()
                scope.launch { shareImage(bytes, ext, page.name, caption = panelCaption) }
            },
            onSave = { bytes, ext ->
                vm.closePanelShare()
                scope.launch { saveImage(bytes, ext, "${page.name} - panel") }
            },
        )
    }

    noteFor?.let { id ->
        BookmarkNoteDialog(
            initial = pageBookmarks.firstOrNull { it.id == id }?.note.orEmpty(),
            onDismiss = { noteFor = null },
            onSave = { text ->
                vm.setBookmarkNote(id, text)
                noteFor = null
            },
        )
    }
}

/** Resolves the app colours against the reader background, so text on the pages stays readable. */
@Composable
private fun ReaderPageTheme(readerBg: Color, content: @Composable () -> Unit) {
    val dark = readerBg.luminance() < 0.5f
    LumeTheme(darkTheme = dark, pureBlack = dark, dynamicColor = false, content = content)
}

/** How long to wait for the anchor page's real height before giving up on the fine restore. */
private const val RESTORE_WAIT_MS = 4_000L

/** Shortest gap between two "last / first chapter" notices. */
private const val EDGE_NOTICE_GAP_MS = 3_000L

/** A zoom counts as settled (and sharp detail is decoded) after this long without change. */
private const val DETAIL_SETTLE_MS = 250L

/** A portrait screen at least this wide (large tablets) counts as wide for spreads. */
private const val WIDE_SCREEN_DP = 840

/** Auto-scroll speed: dp per second for each step of the speed setting. */
private const val AUTO_SCROLL_DP_PER_STEP = 18

@Composable
private fun WebtoonReader(
    vm: ReaderViewModel,
    pageTurns: MutableSharedFlow<Int>,
    pageSeeks: MutableSharedFlow<Int>,
    colorFilter: ColorFilter?,
    readerBg: Color,
    autoScroll: Boolean,
    onAutoScrollStop: () -> Unit,
    onSingleTap: () -> Unit,
    onUserScroll: () -> Unit,
    onEdge: (forward: Boolean) -> Unit,
) {
    val settings = vm.settings
    val density = LocalDensity.current
    val containerWidth = LocalWindowInfo.current.containerSize.width
    val containerHeight = LocalWindowInfo.current.containerSize.height
    val sideMarginPx = containerWidth * settings.sidePaddingPercent / 100
    val sideMargin = with(density) { sideMarginPx.toDp() }
    // Keyed to the reader session (and recreated with the mode), never saved on its own: the
    // ViewModel's anchor is the one source of truth, so the two can't fight.
    val session = remember { vm.session }
    val target = remember { vm.anchor }
    // Usually the anchor page's size is known from last time: then the exact spot is part of the
    // initial state and the very first frame is already right.
    val knownAspect = remember { vm.aspectOf(target.chapterId, target.pageIndex) }
    val listState = remember {
        val initialOffset = knownAspect?.let { (target.pageOffset * (containerWidth - 2 * sideMarginPx) / it).roundToInt() }
        LazyListState(
            firstVisibleItemIndex = stripIndexOf(vm.strip, target).coerceAtLeast(0),
            firstVisibleItemScrollOffset = initialOffset ?: 0,
        )
    }
    var restoring by remember { mutableStateOf(true) }
    var guidedCursor by remember(session) { mutableStateOf<WebtoonPanelCursor?>(null) }
    var guidedSpot by remember(session) { mutableStateOf<ReaderAnchor?>(null) }
    var analysisRetryRevision by remember(session) { mutableIntStateOf(0) }
    var guidedMaskSource by remember(session) { mutableStateOf<CameraRect?>(null) }
    val guidedMode by rememberUpdatedState(settings.guidedPanels)
    val persistedGuidedSpot by rememberUpdatedState(guidedSpot)
    val guidedZoom = remember { arrayOfNulls<ReaderZoom>(1) }
    val failedPanelAnalysis = remember { HashMap<String, Long>() }
    val analysisReadyPages = remember(session) { HashSet<String>() }
    val analyzer = LocalAppContainer.current.pageAnalyzer

    suspend fun panelsFor(index: Int): List<PageRect> {
        val item = vm.strip.getOrNull(index) as? ReaderStripItem.Page ?: return emptyList()
        val url = item.page.imageUrl
        val now = System.currentTimeMillis()
        val cached = analyzer.cached(url)
        val retryAt = failedPanelAnalysis[url] ?: Long.MIN_VALUE
        val layout = cached ?: if (now >= retryAt) {
            withTimeoutOrNull(GUIDED_PANEL_ANALYSIS_TIMEOUT_MS) {
                runCatching { analyzer.analyze(url) }.getOrNull()
            }.also {
                if (it == null) failedPanelAnalysis[url] = System.currentTimeMillis() + GUIDED_PANEL_RETRY_DELAY_MS
                else failedPanelAnalysis.remove(url)
            }
        } else {
            null
        }
        val info = listState.layoutInfo
        val viewportWidth = info.viewportSize.width.takeIf { it > 0 } ?: containerWidth
        val viewportHeight = info.viewportSize.height.takeIf { it > 0 } ?: containerHeight
        val itemWidth = (viewportWidth - 2 * sideMarginPx).coerceAtLeast(1).toFloat()
        val measuredHeight = info.visibleItemsInfo.firstOrNull { it.index == index }?.size?.toFloat()
        val aspect = layout?.aspect ?: vm.aspectOf(item.chapter.id, item.indexInChapter)
        val pageHeight = measuredHeight ?: aspect?.takeIf { it > 0f }?.let { itemWidth / it }
            ?: viewportHeight.toFloat().coerceAtLeast(1f)
        val detected = layout?.let {
            preferredWebtoonPanels(
                it.requiredBounds(PanelOrder.LeftToRight),
                it.requiredBounds(PanelOrder.Vertical),
            )
        }.orEmpty()
        val verticalStops = webtoonPanelSequence(detected, pageHeight, viewportHeight.toFloat())
        val readingOrder = if (vm.settings.panelOrder == ReaderSettings.PANELS_LTR) PanelOrder.LeftToRight else PanelOrder.RightToLeft
        return guidedPanelStops(
            panels = verticalStops,
            pageAspect = aspect ?: itemWidth / pageHeight,
            viewportWidthPx = itemWidth,
            viewportHeightPx = viewportHeight.toFloat(),
            order = readingOrder,
            fitToWidth = true,
        )
    }

    suspend fun showGuidedPanel(index: Int, panelIndex: Int, animate: Boolean): Boolean {
        val item = vm.strip.getOrNull(index) as? ReaderStripItem.Page ?: return false
        val panels = panelsFor(index)
        if (panels.isEmpty()) return false
        val actualPanelIndex = panelIndex.coerceIn(panels.indices)
        val panel = panels[actualPanelIndex]
        guidedCursor = WebtoonPanelCursor(item.key(), actualPanelIndex)
        guidedSpot = ReaderAnchor(item.chapter.id, item.indexInChapter, panelProgress(panel))

        val initialInfo = listState.layoutInfo
        val viewportWidth = initialInfo.viewportSize.width.takeIf { it > 0 } ?: containerWidth
        val viewportHeight = initialInfo.viewportSize.height.takeIf { it > 0 } ?: containerHeight
        val itemWidth = (viewportWidth - 2 * sideMarginPx).coerceAtLeast(1).toFloat()
        val aspect = vm.aspectOf(item.chapter.id, item.indexInChapter)
            ?: analyzer.cached(item.page.imageUrl)?.aspect
        val estimatedHeight = initialInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size?.toFloat()
            ?: aspect?.takeIf { it > 0f }?.let { itemWidth / it }
            ?: viewportHeight.toFloat()
        val scrollOffset = (panelProgress(panel) * estimatedHeight - viewportHeight / 2f).roundToInt().coerceAtLeast(0)
        if (animate && !vm.settings.eInk) listState.animateScrollToItem(index, scrollOffset)
        else listState.scrollToItem(index, scrollOffset)
        withFrameNanos { it }

        val info = listState.layoutInfo
        val visible = info.visibleItemsInfo.firstOrNull { it.index == index }
        val pageHeight = visible?.size?.toFloat() ?: estimatedHeight
        val viewportW = info.viewportSize.width.takeIf { it > 0 } ?: viewportWidth
        val viewportH = info.viewportSize.height.takeIf { it > 0 } ?: containerHeight
        val pageWidth = (viewportW - 2 * sideMarginPx).coerceAtLeast(1).toFloat()
        val camera = guidedZoom[0] ?: return false
        val cameraTarget = guidedPanelCamera(
            panel = panel,
            pageLeftPx = sideMarginPx.toFloat(),
            pageTopPx = visible?.offset?.toFloat() ?: 0f,
            pageWidthPx = pageWidth,
            pageHeightPx = pageHeight,
            viewportWidthPx = viewportW.toFloat(),
            viewportHeightPx = viewportH.toFloat(),
        )
        guidedMaskSource = cameraTarget.sourceFrame
        val targetCenterX = (panel.left + panel.right) * 0.5f * pageWidth
        val targetCenterY = (panel.top + panel.bottom) * 0.5f * pageHeight
        Log.d(
            "GuidedPanelCamera",
            "mode=webtoon page=$index stop=${actualPanelIndex + 1}/${panels.size} panel=$panel required=$panel zoomClass=${cameraTarget.zoomClass.name.lowercase()} center=${targetCenterX},${targetCenterY} scale=${cameraTarget.scale} source=${cameraTarget.sourceFrame} screen=${cameraTarget.panelOnScreen} viewport=${viewportW}x${viewportH}",
        )
        camera.animateCameraTo(
            targetScale = cameraTarget.scale,
            targetOffset = Offset(cameraTarget.offset.x, cameraTarget.offset.y),
            animate = animate && !vm.settings.eInk,
        )
        return true
    }

    suspend fun navigateGuided(delta: Int) {
        val cursor = guidedCursor
        val index = cursor?.let { saved -> vm.strip.indexOfFirst { it.key() == saved.key }.takeIf { it >= 0 } }
            ?: stripIndexOf(vm.strip, vm.anchor)
        val currentPanels = panelsFor(index)
        val currentPage = vm.strip.getOrNull(index) as? ReaderStripItem.Page
        if (currentPage == null) {
            onEdge(delta > 0)
            return
        }
        if (currentPanels.isEmpty()) {
            // Analysis failure returns to ordinary continuous webtoon scrolling, not one tiny
            // zoomed-out camera stop for an entire very tall strip.
            val viewport = listState.layoutInfo.viewportSize.height.takeIf { it > 0 } ?: containerHeight
            val canScroll = if (delta > 0) listState.canScrollForward else listState.canScrollBackward
            if (!canScroll) onEdge(delta > 0)
            else if (vm.settings.eInk) listState.scrollBy(delta * viewport * 0.84f)
            else listState.animateScrollBy(
                delta * viewport * 0.84f,
                animationSpec = tween(GUIDED_PANEL_CAMERA_ANIMATION_MS, easing = Motion.EmphasizedDecelerate),
            )
            return
        }
        val currentPanel = cursor?.takeIf { it.key == currentPage.key() }?.panel
            ?: panelIndexForProgress(currentPanels, vm.anchor.pageOffset)
        val nextPanel = currentPanel + delta
        if (nextPanel in currentPanels.indices) {
            showGuidedPanel(index, nextPanel, animate = true)
            return
        }
        var nextIndex = nextGuidedPageIndex(vm.strip, index, delta)
        while (nextIndex != null) {
            val candidateIndex = nextIndex
            val nextPanels = panelsFor(candidateIndex)
            if (nextPanels.isNotEmpty()) {
                showGuidedPanel(candidateIndex, if (delta > 0) 0 else nextPanels.lastIndex, animate = true)
                return
            }
            nextIndex = nextGuidedPageIndex(vm.strip, candidateIndex, delta)
        }
        onEdge(delta > 0)
    }

    // Restore the saved vertical spot to its containing frame once image analysis is available.
    LaunchedEffect(settings.guidedPanels, listState) {
        if (!settings.guidedPanels) return@LaunchedEffect
        snapshotFlow { restoring }.first { !it }
        val index = stripIndexOf(vm.strip, vm.anchor)
        val panels = panelsFor(index)
        if (panels.isNotEmpty()) {
            showGuidedPanel(index, panelIndexForProgress(panels, vm.anchor.pageOffset), animate = true)
        }
    }

    // Otherwise, phase 2: once the anchor page reports its real height, scroll inside it.
    // Saving stays off until this finishes, or until the user drags (which cancels it).
    LaunchedEffect(listState) {
        val index = stripIndexOf(vm.strip, target)
        if (index >= 0 && target.pageOffset > 0f && knownAspect == null) {
            val restore = launch {
                val aspect = withTimeoutOrNull(RESTORE_WAIT_MS) {
                    snapshotFlow { vm.aspectOf(target.chapterId, target.pageIndex) }.filterNotNull().first()
                } ?: return@launch
                val itemWidth = (listState.layoutInfo.viewportSize.width.takeIf { it > 0 } ?: containerWidth) -
                    2 * sideMarginPx
                val height = itemWidth / aspect
                listState.scrollToItem(index, (target.pageOffset * height).roundToInt())
            }
            val cancelOnDrag = launch {
                listState.interactionSource.interactions.first { it is DragInteraction.Start }
                restore.cancel()
            }
            restore.join()
            cancelOnDrag.cancel()
        }
        restoring = false
    }

    LaunchedEffect(listState) {
        snapshotFlow {
            if (restoring) return@snapshotFlow null
            val info = listState.layoutInfo
            val strip = vm.strip
            val visible = info.visibleItemsInfo.map { VisibleItem(it.index, it.offset, it.size) }
            val anchor = anchorFrom(visible, strip) ?: return@snapshotFlow null
            val saveAnchor = persistedGuidedSpot?.takeIf { spot ->
                guidedMode && chapterIdsMatch(spot.chapterId, anchor.chapterId) && spot.pageIndex == anchor.pageIndex
            } ?: anchor
            WebtoonPosition(
                saveAnchor,
                finishedChapters(visible, info.viewportEndOffset, strip),
                visible.firstOrNull()?.index ?: 0,
                visible.lastOrNull()?.index ?: 0,
            )
        }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { p -> vm.onPosition(session, p.anchor, p.finished, p.firstVisible, p.lastVisible) }
    }
    val autoScrolling by rememberUpdatedState(autoScroll)
    val currentOnEdge by rememberUpdatedState(onEdge)
    LaunchedEffect(listState) {
        pageTurns.collect { delta ->
            onUserScroll()
            if (guidedMode) {
                navigateGuided(delta)
                return@collect
            }
            val viewport = listState.layoutInfo.viewportSize.height
            // E-ink panels smear animations: jump instead. So does auto-scroll, whose glide would
            // cancel an animated turn (and the turn the glide) over and over.
            if (vm.settings.eInk || autoScrolling) listState.scrollBy(delta * viewport * 0.85f)
            else listState.animateScrollBy(delta * viewport * 0.85f)
            if (delta > 0 && !listState.canScrollForward) currentOnEdge(true)
            if (delta < 0 && !listState.canScrollBackward) currentOnEdge(false)
        }
    }
    LaunchedEffect(listState) {
        pageSeeks.collect { page ->
            val index = stripIndexOf(vm.strip, vm.currentChapterId, page)
            if (index >= 0) {
                if (guidedMode) showGuidedPanel(index, 0, animate = false)
                else listState.scrollToItem(index)
            }
        }
    }
    // Auto-scroll: a steady glide; a drag by hand or the end of the strip stops it.
    val currentStop by rememberUpdatedState(onAutoScrollStop)
    LaunchedEffect(listState, autoScroll, settings.guidedPanels) {
        if (!autoScroll || settings.guidedPanels) return@LaunchedEffect
        val glide = launch {
            var last = 0L
            while (true) {
                val now = withFrameNanos { it }
                val seconds = if (last == 0L) 0f else (now - last) / 1_000_000_000f
                last = now
                val pxPerSecond = with(density) { (AUTO_SCROLL_DP_PER_STEP * vm.settings.autoScrollSpeed).dp.toPx() }
                if (seconds > 0f) {
                    // A page turn (tap zone, volume key) cancels this scroll; the glide goes on.
                    try {
                        listState.scrollBy(pxPerSecond * seconds)
                    } catch (e: CancellationException) {
                        if (!isActive) throw e
                    }
                }
                if (!listState.canScrollForward) {
                    currentStop()
                    break
                }
            }
        }
        listState.interactionSource.interactions.first { it is DragInteraction.Start }
        glide.cancel()
        currentStop()
    }
    val chromeHider = rememberChromeHider(settings.immersive, onUserScroll)
    val edgeNotifier = rememberEdgeNotifier(
        horizontal = false,
        forwardIsNegative = true,
        canForward = { listState.canScrollForward },
        canBackward = { listState.canScrollBackward },
        onEdge = onEdge,
    )
    ReaderZoomFrame(
        zoomEnabled = settings.doubleTapZoom && !settings.guidedPanels,
        resetKey = vm.session to settings.guidedPanels,
        onSingleTap = { y, height ->
            if (settings.guidedPanels) {
                if (y < height * GUIDED_CHROME_TAP_FRACTION) onSingleTap()
                else pageTurns.tryEmit(1)
            } else {
                val third = height / 3f
                when {
                    !vm.settings.webtoonTapZones -> onSingleTap()
                    y < third -> pageTurns.tryEmit(-1)
                    y > height - third -> pageTurns.tryEmit(1)
                    else -> onSingleTap()
                }
            }
        },
        onGuidedSwipe = if (settings.guidedPanels) { delta ->
            onUserScroll()
            pageTurns.tryEmit(delta)
        } else null,
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(chromeHider)
            .nestedScroll(edgeNotifier),
    ) { zoomModifier, isZoomed, zoom ->
        guidedZoom[0] = zoom
        var previousGuidedViewport by remember(session) { mutableStateOf(IntSize.Zero) }
        LaunchedEffect(zoom.viewport, containerWidth, containerHeight, settings.guidedPanels, guidedCursor?.key, guidedCursor?.panel) {
            val viewport = zoom.viewport
            if (viewport.width <= 0 || viewport.height <= 0) return@LaunchedEffect
            val resized = previousGuidedViewport != IntSize.Zero && previousGuidedViewport != viewport
            previousGuidedViewport = viewport
            if (!settings.guidedPanels || !resized) return@LaunchedEffect
            val cursor = guidedCursor ?: return@LaunchedEffect
            val index = vm.strip.indexOfFirst { it.key() == cursor.key }
            if (index >= 0) {
                val panels = panelsFor(index)
                val progress = guidedSpot?.pageOffset ?: vm.anchor.pageOffset
                showGuidedPanel(index, panelIndexForProgress(panels, progress), animate = false)
            }
        }
        LaunchedEffect(analysisRetryRevision, settings.guidedPanels) {
            if (!settings.guidedPanels || analysisRetryRevision == 0) return@LaunchedEffect
            val cursor = guidedCursor ?: return@LaunchedEffect
            val index = vm.strip.indexOfFirst { it.key() == cursor.key }
            val current = vm.strip.getOrNull(index) as? ReaderStripItem.Page ?: return@LaunchedEffect
            if (current.page.imageUrl !in analysisReadyPages) return@LaunchedEffect
            delay(250)
            if (guidedCursor?.key != cursor.key || guidedCursor?.panel != cursor.panel) return@LaunchedEffect
            failedPanelAnalysis.remove(current.page.imageUrl)
            val panels = panelsFor(index)
            val progress = guidedSpot?.pageOffset ?: vm.anchor.pageOffset
            showGuidedPanel(index, panelIndexForProgress(panels, progress), animate = false)
        }
        LaunchedEffect(settings.guidedPanels) {
            if (!settings.guidedPanels) guidedMaskSource = null
        }
        // Recomposes only when crossing 1x, not on every pinch frame.
        val scrollEnabled by remember { derivedStateOf { !isZoomed() } }
        // Zoomed in and settled: the part of each visible page on screen, decoded again sharply.
        val details = remember { mutableStateMapOf<String, PageRect>() }
        var detailScale by remember { mutableFloatStateOf(1f) }
        LaunchedEffect(listState, zoom) {
            snapshotFlow { Triple(zoom.scale, zoom.offset, listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset) }
                .collectLatest { (scale, offset, _) ->
                    if (scale < DETAIL_MIN_SCALE) {
                        details.clear()
                        return@collectLatest
                    }
                    delay(DETAIL_SETTLE_MS)
                    val info = listState.layoutInfo
                    val viewportW = info.viewportSize.width.toFloat()
                    val viewportH = info.viewportSize.height.toFloat()
                    val itemW = viewportW - 2 * sideMarginPx
                    val sameScale = scale == detailScale
                    val next = HashMap<String, PageRect>()
                    info.visibleItemsInfo.forEach { v ->
                        val item = vm.strip.getOrNull(v.index) as? ReaderStripItem.Page ?: return@forEach
                        val key = item.key()
                        // A small pan inside the detail already decoded keeps it: no new decode,
                        // and nothing on screen changes.
                        val onScreen = zoomedVisibleRegion(
                            sideMarginPx.toFloat(), v.offset.toFloat(), itemW, v.size.toFloat(),
                            viewportW, viewportH, scale, offset.x, offset.y,
                        ) ?: return@forEach
                        val kept = details[key]
                        next[key] = if (sameScale && kept != null && kept.contains(onScreen)) {
                            kept
                        } else {
                            zoomedVisibleRegion(
                                sideMarginPx.toFloat(), v.offset.toFloat(), itemW, v.size.toFloat(),
                                viewportW, viewportH, scale, offset.x, offset.y, DETAIL_MARGIN,
                            ) ?: onScreen
                        }
                    }
                    detailScale = scale
                    details.keys.retainAll(next.keys)
                    details.putAll(next)
                }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .then(zoomModifier),
            verticalArrangement = Arrangement.spacedBy(settings.gap.dp),
            contentPadding = PaddingValues(horizontal = sideMargin),
            userScrollEnabled = scrollEnabled && !guidedMode,
        ) {
            itemsIndexed(vm.strip, key = { _, item -> item.key() }) { _, item ->
                when (item) {
                    is ReaderStripItem.Divider -> ChapterDividerBand(item.chapter.title)
                    is ReaderStripItem.Page -> ReaderPageImage(
                        page = item.page,
                        aspect = vm.aspectOf(item.chapter.id, item.indexInChapter),
                        onAspect = {
                            vm.reportAspect(item.chapter.id, item.indexInChapter, it)
                            if (analysisReadyPages.add(item.page.imageUrl)) {
                                failedPanelAnalysis.remove(item.page.imageUrl)
                                if (settings.guidedPanels && guidedCursor?.key == item.key()) analysisRetryRevision++
                            }
                        },
                        colorFilter = colorFilter,
                        detail = details[item.key()],
                        detailScale = detailScale,
                        enhance = settings.enhancePages,
                        zoomed = !scrollEnabled,
                    )
                    // Webtoon mode never builds spreads.
                    is ReaderStripItem.Spread -> Unit
                }
            }
        }
        if (guidedMode) GuidedPanelMask(guidedMaskSource, zoom, readerBg)
    }
}

@Composable
private fun GuidedPanelMask(source: CameraRect?, zoom: ReaderZoom, background: Color) {
    if (source == null) return
    Canvas(Modifier.fillMaxSize()) {
        val frame = transformCameraRect(
            source,
            zoom.scale,
            CameraOffset(zoom.offset.x, zoom.offset.y),
            size.width,
            size.height,
        )
        val left = frame.left.coerceIn(0f, size.width)
        val top = frame.top.coerceIn(0f, size.height)
        val right = frame.right.coerceIn(left, size.width)
        val bottom = frame.bottom.coerceIn(top, size.height)
        if (top > 0f) drawRect(background, Offset.Zero, Size(size.width, top))
        if (bottom < size.height) drawRect(background, Offset(0f, bottom), Size(size.width, size.height - bottom))
        if (left > 0f && bottom > top) drawRect(background, Offset(0f, top), Size(left, bottom - top))
        if (right < size.width && bottom > top) {
            drawRect(background, Offset(right, top), Size(size.width - right, bottom - top))
        }
    }
}

private data class WebtoonPanelCursor(val key: String, val panel: Int)

/** Inspiration: Mangaka/Kurenai Animated Chapters (gutter-guided camera motion) and Leaf Reader's panel-camera/fallback architecture; this uses Lume's detector and contains no copied third-party implementation. */
private const val GUIDED_CHROME_TAP_FRACTION = 0.16f
private const val GUIDED_PANEL_ANALYSIS_TIMEOUT_MS = 2_500L
private const val GUIDED_PANEL_RETRY_DELAY_MS = 1_500L

private data class WebtoonPosition(
    val anchor: ReaderAnchor,
    val finished: Set<String>,
    val firstVisible: Int,
    val lastVisible: Int,
)

internal fun ReaderStripItem.key(): String = when (this) {
    is ReaderStripItem.Divider -> "div-${chapter.id}"
    is ReaderStripItem.Page -> "p-${chapter.id}-${page.index}-$indexInChapter" + if (secondPart) "-b" else ""
    is ReaderStripItem.Spread -> "s-${chapter.id}-${first.indexInChapter}"
}
