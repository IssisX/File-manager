package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class RecoveryActivity : Activity() {
    internal enum class TaskLane { INDEX, ANALYSIS, MUTATION }

    internal class LaneState {
        var busy: Boolean = false
        var generation: Long = 0L
        var message: String = ""
        var ai: Boolean = false
        var deviceSearch: Boolean = false
        var onCleanup: (() -> Unit)? = null
        @Volatile var cancelled: Boolean = false
        @Volatile var future: java.util.concurrent.Future<*>? = null
        @Volatile var thread: Thread? = null
    }

    private val indexWorker = Executors.newSingleThreadExecutor()
    private val analysisWorker = Executors.newSingleThreadExecutor()
    private val mutationWorker = Executors.newSingleThreadExecutor()
    internal val browseWorker = Executors.newSingleThreadExecutor()
    internal val searchWorker = Executors.newSingleThreadExecutor()
    internal val contentSearchWorker = Executors.newSingleThreadExecutor()
    private val censusWorker = Executors.newSingleThreadExecutor()
    // Catalog summaries and folder sizes. Kept off browseWorker so a slow query never delays opening a folder.
    internal val catalogWorker = Executors.newSingleThreadExecutor()

    internal val lanes = mapOf(
        TaskLane.INDEX to LaneState(),
        TaskLane.ANALYSIS to LaneState(),
        TaskLane.MUTATION to LaneState()
    )

    internal fun laneState(lane: TaskLane): LaneState = lanes.getValue(lane)
    internal fun laneBusy(lane: TaskLane): Boolean = laneState(lane).busy
    private fun anyLaneBusy(): Boolean = lanes.values.any { it.busy }
    private fun laneExecutor(lane: TaskLane) = when (lane) {
        TaskLane.INDEX -> indexWorker
        TaskLane.ANALYSIS -> analysisWorker
        TaskLane.MUTATION -> mutationWorker
    }

    internal var contentSearchJob: java.util.concurrent.Future<*>? = null
    internal var browseJob: java.util.concurrent.Future<*>? = null
    internal var searchJob: java.util.concurrent.Future<*>? = null
    private var censusJob: java.util.concurrent.Future<*>? = null
    internal var automaticIndexJob: java.util.concurrent.Future<*>? = null
    @Volatile private var automaticIndexGeneration = 0L
    private var automaticIndexProgress = ""
    internal var automaticIndexNeeded = false
    private var automaticIndexRequestSeq = 0L
    @Volatile internal var automaticIndexPaused = false
    @Volatile private var tearingDown = false
    private var automaticIndexModelAttempted = false
    private var indexOverviewLoading = false
    private var indexOverviewError: String? = null
    internal var copiesScanning = false
    internal var cleanupAnalyzing = false
    internal var automaticIndexDownloadModelForTest = true
    internal var beforeGoalLocalPlanHookForTest: (() -> Unit)? = null
    internal var duringIndexBatchHookForTest: (() -> Unit)? = null
    internal fun submitIndexWorkerBarrierForTest(action: () -> Unit): java.util.concurrent.Future<*> = indexWorker.submit(action)
    internal fun submitAnalysisWorkerBarrierForTest(action: () -> Unit): java.util.concurrent.Future<*> = analysisWorker.submit(action)

    internal var queryGeneration = 0L
    @Volatile internal var browseGeneration = 0L
    internal var searchGeneration = 0L
    private var censusGeneration = 0L

    internal var contentSearching = false
    internal var searching = false
    @Volatile internal var analyzing = false
    @Volatile internal var findingPaused = false
    /** The scan to run when a paused one resumes: a check or full rescan until it has queued its folders. */
    @Volatile private var findingModePending = ScanMode.CONTINUE
    /** True while launch looks for changed folders, before any are listed. */
    @Volatile private var checkingChanges = false
    private val scanPublishWorker = Executors.newSingleThreadExecutor()
    internal var beforeCensusWorkForTest: (() -> Unit)? = null
    internal var beforeFolderTotalsForTest: (() -> Unit)? = null
    internal fun isFindingPausedForTest(): Boolean = findingPaused
    internal fun isAnalyzingForTest(): Boolean = analyzing
    @Volatile internal var contentSearchNote = ""

    internal var listingPath: String? = null
    internal var listing: Recovery.Directory? = null
    internal var listingError: String? = null
    internal var loadingPath: String? = null

    internal lateinit var files: FileCatalog
    private lateinit var index: Index
    internal lateinit var searchIndex: Index
    internal lateinit var analysisIndex: Index
    internal lateinit var keys: ApiKeyStore
    private lateinit var offloadJournal: OffloadJournal
    internal lateinit var goalStore: GoalPlanStore
    internal var haikuTransportForTest: Haiku.Transport? = null

    private var initializedCatalog = false
    internal var catalogSummary: FileCatalog.Summary? = null
    internal var largestItems = emptyList<Recovery.Item>()
    internal var homeFolders = emptyList<FileCatalog.FolderTotal>()
    internal var browseFolders = emptyMap<String, FileCatalog.FolderTotal>()
    /** Last sizes read for recently opened folders, shown until fresh ones arrive (no "Size unknown" flash). */
    internal val folderTotalsSeen = object : LinkedHashMap<String, Map<String, FileCatalog.FolderTotal>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, FileCatalog.FolderTotal>>?) = size > 24
    }

    private var permissionPrompted = false

    internal fun storageRoot() = Environment.getExternalStorageDirectory()

    // Top-level chrome & containers
    private lateinit var root: LinearLayout
    private lateinit var header: LinearLayout
    private lateinit var searchBar: LinearLayout
    private lateinit var searchToggle: ImageView
    /** Narrow screens keep search behind the header's magnifier until asked for, to give rows the room. */
    private var searchOpen = false
    private var searchOpenPage = ""
    private lateinit var statusStrip: LinearLayout
    private lateinit var statusDivider: View
    private lateinit var statusSpinner: ProgressBar
    private lateinit var statusProgress: ProgressBar
    private lateinit var statusIcon: ImageView
    private lateinit var status: TextView
    private lateinit var statusDetail: TextView
    private var updateActivitySheet: (() -> Unit)? = null
    private lateinit var cancel: Button
    private lateinit var title: TextView
    internal lateinit var claudePill: ClaudeUi.Pill
    internal var updateClaudeSheet: (() -> Unit)? = null
    private val claudeMeterListener: () -> Unit = { ui { refreshClaude() } }
    internal val claudeTicker = object : Runnable {
        override fun run() {
            updateClaudeSheet?.invoke()
            if (updateClaudeSheet != null && claudeState().working) resultHandler.postDelayed(this, 1000L)
        }
    }
    private lateinit var backButton: Button
    internal lateinit var query: EditText
    private lateinit var scroll: ScrollView
    private lateinit var normalContent: LinearLayout
    internal lateinit var content: LinearLayout
    internal lateinit var listPanel: LinearLayout
    private lateinit var listControls: LinearLayout
    internal lateinit var listFooterBar: LinearLayout
    internal var loadingMoreCatalog = false
    internal var revealAfterMore: Set<String>? = null
    internal lateinit var fileList: ListView
    internal lateinit var fileGrid: GridView
    internal lateinit var fileColumns: GridView
    private lateinit var overflowButton: Button
    internal lateinit var fileAdapter: BaseAdapter
    internal lateinit var gridAdapter: BaseAdapter
    internal lateinit var selectionDivider: View
    internal lateinit var selectionBar: LinearLayout
    internal lateinit var selectionLabel: TextView
    private lateinit var navBar: LinearLayout
    private lateinit var liveDriveBanner: DriveFlowUi.LiveBannerHolder
    private var liveDriveCard: DriveFlowUi.LiveCardHolder? = null
    private var lastWideLayout = false
    private var lastHeaderSearch = false
    private var lastTwoColumns = false

    internal var gridMode = false
    internal var listEntries = emptyList<ListEntry>()
    internal var publishedEntries = emptyList<ListEntry>()

    internal sealed interface ListEntry {
        data class Folder(val path: String) : ListEntry
        data class Entry(val match: Match, val showPath: Boolean = true) : ListEntry
    }

    // Active status state
    internal var statusMessage = ""
    private var statusUsesAi = false
    // A finished result ("Deleted 3 of 3 files…") shows in the strip for a moment, then lives on in Activity.
    private var lastResult: Pair<String, Long>? = null
    internal val resultHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val clearResult = Runnable { if (statusMessage.isNotBlank() && statusMessage == lastResult?.first) setStatus("") }

    // Google Drive state (Google Drive v3 REST API is the sole Drive transfer mechanism)
    private var driveContinuation: ((String) -> Unit)? = null
    private var pendingDriveStart: (() -> Unit)? = null
    @Volatile private var activeDriveClient: DriveOffload? = null
    private var driveAccount: DriveOffload.Account? = null
    private var driveTransferState = DriveTransferService.state
    private var handledDriveResultSeq = DriveTransferService.state.resultSequence
    private var notifPermissionAsked = false
    private var inForeground = false
    // Phone status file in the user's Drive: counts only, never names (see PhoneStatus).
    private val phoneStatusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val phoneStatusExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "phone-status").apply { isDaemon = true }
    }
    private val phoneStatusBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val openedAtElapsed = android.os.SystemClock.elapsedRealtime()
    private var lastPhoneStatusAttempt = 0L
    private var phoneStatusSample: Pair<Long, Int>? = null
    private val phoneStatusTick = object : Runnable {
        override fun run() {
            writePhoneStatus()
            scheduleScreenPicture()
            startScreenSet(force = false)
            if (inForeground) phoneStatusHandler.postDelayed(this, PhoneStatus.INTERVAL_MS)
        }
    }
    internal var phoneStatusTokenForTest: (() -> String?)? = null
    internal var phoneStatusClientForTest: ((String) -> DriveOffload)? = null
    // Screen pictures in the same Drive folder: off by default, they show names (see ScreenPictures).
    private val screenPictureBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private var screenPictureScheduled = false
    internal var lastScreenPictureKey: String? = null
    internal var lastScreenPictureAt = 0L
    private val screenPictureRun = Runnable {
        screenPictureScheduled = false
        captureScreenPicture()
    }
    private val screenPictureDialogListener: () -> Unit = { scheduleScreenPicture() }
    /** Tests: receives (slot, Drive file name, JPEG bytes) instead of Drive. */
    internal var screenPictureSinkForTest: ((Int, String, ByteArray) -> Unit)? = null
    internal fun submitPhoneStatusBarrierForTest(action: () -> Unit): java.util.concurrent.Future<*> = phoneStatusExecutor.submit(action)
    // "Every screen" set (see ScreenSet): each screen drawn off-screen while the phone is idle, both sizes.
    private var lastTouchAt = 0L
    private var screenSetRun: ScreenSetRun? = null
    private val screenSetStart = Runnable { startScreenSet(force = false) }
    private val screenSetStep = Runnable { runScreenSetStep() }
    /** Tests: receives the finished set (name, JPEG) instead of Drive. */
    internal var screenSetSinkForTest: ((List<Pair<String, ByteArray>>) -> Unit)? = null
    /** Tests: whether the phone counts as idle (a Robolectric window has no focus or touch history). */
    internal var screenSetIdleForTest: Boolean? = null
    /** Makes the screen with these words (size, screen) fail to draw, as a real drawing error would. */
    internal var screenSetFailForTest: ((String, String) -> Boolean)? = null
    internal fun startScreenSetForTest() = startScreenSet(force = true)
    internal fun screenSetStepsDoneForTest(): Int = screenSetRun?.next ?: 0

    private class ScreenSetRun(val build: Long, val sizes: List<ScreenSet.Size>, var startedAt: Long) {
        var next = 0
        /** When the app was left mid-set (elapsed realtime), or 0 while it is running. */
        var pausedAt = 0L
        var pausedAtUptime = 0L
        var longestMs = 0L
        /** Screens that could not be drawn or encoded; their old pictures in Drive are kept. */
        val failedSteps = java.util.concurrent.atomic.AtomicInteger()
        /** Stopped before every screen was drawn (switched off, app closed, left too long): nothing of it is sent. */
        @Volatile var cancelled = false
        /** Every screen drawn; saving to Drive is under way and finishes even if the app is left. */
        var finished = false
        val pictures: MutableList<Pair<String, ByteArray>> = java.util.Collections.synchronizedList(ArrayList())
        val total: Int get() = sizes.size * ScreenSet.STEPS.size
    }

    /** What a drawn screen changes and must put back exactly. */
    private class SavedScreen(
        val page: String,
        val openedGroup: ReviewGroup?,
        val groupParent: ReviewGroup?,
        val sortMenuOpen: Boolean,
        val folderSortMenuOpen: Boolean,
        val searchOpen: Boolean,
        val searchOpenPage: String,
        val pendingScrollY: Int,
        val pendingListFirst: Int,
        val pendingListOffset: Int,
        val scrollY: Int,
        val showList: Boolean,
        val listFirst: Int,
        val listTop: Int
    )
    private val driveTransferListener: (DriveTransferService.ProgressState) -> Unit = { st -> onDriveServiceState(st) }

    // Catalog, search, index & cleanup state
    internal var largestCategory = StorageToolkit.MediaCategory.ALL
    internal var indexOverview: StorageToolkit.IndexOverview? = null
    /** Why "Making files searchable" stopped, in plain words; shown in Activity, never raw errors. */
    internal var indexPauseReason: String? = null
    private var showIndexIssues = false
    private var safTreeUri: Uri? = null
    private var safIndexReport = ""
    private var safHits = emptyList<Retrieval.Hit>()
    private var safSearchPerformed = false
    internal var cleanupGroups = emptyList<Cleanup.Group>()
    internal var cleanupCoverage = ""

    internal data class CleanupReview(val reviewed: Set<Triple<String, Long, Long>>, val groups: List<ReviewGroup>)
    internal val cleanupReviews = mutableMapOf<String, CleanupReview>()
    internal var receipts = emptyList<OffloadJournal.Entry>()
    private val tabs = linkedMapOf<String, Button>()
    private val taskGatedPages = setOf("Goals", "Copies", "Cleanup", "Index", "Home")
    @Volatile internal var page = "Home"
    internal fun isBusyForTest(): Boolean = anyLaneBusy()
    internal fun isIndexingActiveForTest(): Boolean = isIndexingActive()
    internal fun isAutomaticIndexPausedForTest(): Boolean = automaticIndexPaused
    internal fun isLaneBusyForTest(laneName: String): Boolean = when (laneName.uppercase(Locale.ROOT)) {
        "INDEX" -> laneBusy(TaskLane.INDEX)
        "ANALYSIS" -> laneBusy(TaskLane.ANALYSIS)
        "MUTATION" -> laneBusy(TaskLane.MUTATION)
        else -> anyLaneBusy()
    }
    internal fun currentPageForTest(): String = page
    internal fun openPageForTest(name: String) = switch(name)
    /** Holds the file-change lane busy until [release] returns, as a Drive check or a move would. */
    internal fun holdMutationLaneForTest(release: () -> Unit) = runLaneTask(TaskLane.MUTATION, "Checking Drive account…") { release() }
    internal fun isMutationBusyForTest(): Boolean = laneBusy(TaskLane.MUTATION)
    @Volatile internal var folder = ""
    private var sizeSort = false
    internal var folderSortMenuOpen = false
    internal var folderSort = Recovery.SortOrder.NAME_ASC
    internal var largestSortMenuOpen = false
    internal var largestSort = Recovery.SortOrder.SIZE_DESC
    internal var limit = 80
    internal var localHits = emptyList<Match>()
    internal var searchScope = Recovery.SearchScope()
    internal var resultScope = Recovery.SearchScope()
    internal var searchSort = Recovery.SortOrder.RELEVANCE
    internal var sortMenuOpen = false
    internal var searchTerm = ""
    internal var searchDetail = ""
    @Volatile internal var contentMatches = emptyList<Match>()
    internal var searchWake: java.util.concurrent.Semaphore? = null
    /** The name search's last catalog rows; read and written only on the single search thread. */
    internal var catalogRows: CatalogRows? = null
    internal data class CatalogRows(
        val request: Long,
        val term: String,
        val scope: Recovery.SearchScope,
        val sort: Recovery.SortOrder,
        val revision: Long,
        val result: FileCatalog.Results
    )
    internal var groupParent: ReviewGroup? = null
    internal var aiGroups = emptyList<ReviewGroup>()
    internal var groupDetail = ""
    /** What the last Claude organize attempt ended with, kept on the page (the status strip is often showing indexing). */
    internal var groupsOutcome: GroupsOutcome? = null
    internal var groupsStartedAt = 0L
    internal var groupsLive: GroupsLive? = null
    internal val groupsTicker = object : Runnable {
        override fun run() {
            updateGroupsLive()
            if (groupsLive != null && laneBusy(TaskLane.ANALYSIS)) resultHandler.postDelayed(this, 1_000L)
        }
    }
    internal data class GroupsOutcome(val failed: Boolean, val text: String, val sent: Boolean = false)
    internal class GroupsLive(val title: TextView, val detail: TextView, val bar: ProgressBar)
    internal var openedGroup: ReviewGroup? = null
    internal var duplicates: Recovery.DuplicateScan? = null
    private var deviceIndexReport = ""
    internal val selected = linkedMapOf<String, Recovery.Item>()
    internal val selectedFolders = linkedSetOf<String>()

    private var pendingListFirst = -1
    private var pendingListOffset = 0
    private var pendingScrollY = 0
    private var uiReady = false
    private var draftQuery = ""
    private var renderedPage: String? = null
    /** onCreate drew the page; the onResume that follows it at once need not draw it again. */
    private var drawnInCreate = false
    private var resumeScan = false
    internal var activeGoalPlanId: String? = null
    internal var activeGoalPlan: GoalPlanStore.PlanRecord? = null
    internal var savedGoalPlans: List<GoalPlanStore.PlanRecord> = emptyList()
    /** Storage shows only how many plans are saved, so opening the app counts them instead of loading them. */
    internal var savedGoalPlanCount = 0
    internal var homeLive: HomeLive? = null
    internal var goalIntelCount: Int = 0
    internal var draftGoalText: String = ""
    internal var goalScopeFolder: String = ""

    internal data class Match(
        val item: Recovery.Item,
        val evidence: String = "",
        val part: String = "",
        val semantic: Boolean = false
    )

    internal data class ReviewGroup(
        val name: String,
        val reason: String,
        val members: List<Recovery.Item>,
        val ai: Boolean = false,
        val cleanup: Boolean = false,
        val duplicate: Boolean = false
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashReport.install(applicationContext)
        ClaudeMeter.init(applicationContext)
        index = Index(applicationContext)
        searchIndex = Index(applicationContext)
        analysisIndex = Index(applicationContext)
        keys = ApiKeyStore(this)
        files = FileCatalog.get(applicationContext)
        offloadJournal = OffloadJournal(applicationContext)
        goalStore = GoalPlanStore(applicationContext)
        goalStore.reconcileInterrupted()
        // The Goals page loads plans when it opens; Storage only says how many are saved.
        savedGoalPlanCount = goalStore.planCount(20)
        permissionPrompted = savedInstanceState?.getBoolean("permissionPrompted") ?: false
        val uiPrefs = getSharedPreferences("file_presentation", MODE_PRIVATE)
        gridMode = uiPrefs.getBoolean("grid", false)
        folderSort = Recovery.SortOrder.entries.firstOrNull { it.name == uiPrefs.getString("folder_sort", null) }
            ?: Recovery.SortOrder.NAME_ASC
        largestSort = Recovery.SortOrder.entries.firstOrNull { it.name == uiPrefs.getString("largest_sort", null) }
            ?: Recovery.SortOrder.SIZE_DESC
        automaticIndexPaused = uiPrefs.getBoolean("automatic_index_paused", false)

        val hPad = UiKit.horizontalContentPadding(this, 12)
        lastWideLayout = UiKit.isWideScreen(this)
        lastHeaderSearch = UiKit.headerFitsSearch(this)
        lastTwoColumns = twoColumnList()
        root = UiKit.vertical(this).apply { setBackgroundColor(UiKit.BG) }
        setContentView(root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(sys.left, sys.top, sys.right, maxOf(sys.bottom, ime.bottom))
            insets
        }

        // 1. Clean top header bar (48dp touch targets; file view toggle lives in the file toolbar)
        header = UiKit.horizontal(this).apply {
            setPadding(hPad, 0, hPad, 0)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setBackgroundColor(UiKit.SURFACE)
        }
        backButton = UiKit.button(this, "‹", primary = false) { onBackPressed() }.apply {
            contentDescription = "Back"
            textSize = 20f
            setPadding(0, 0, 0, 0)
        }
        header.addView(backButton, LinearLayout.LayoutParams(dp(UiKit.CONTROL), dp(UiKit.CONTROL)).apply { marginEnd = dp(4) })

        title = UiKit.label(this, "Storage", 17f, UiKit.INK, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            // Long titles ("Search inside files") shrink a little on the cover screen instead of being cut.
            setAutoSizeTextTypeUniformWithConfiguration(14, 17, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        header.addView(title, LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f))
        // Always visible: is Claude (paid) working right now? Tap for what it has cost.
        claudePill = ClaudeUi.Pill(this) { showClaudeSheet() }
        header.addView(claudePill.view, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6); marginEnd = dp(4) })
        ClaudeMeter.addListener(claudeMeterListener)
        searchToggle = ImageView(this).apply {
            setImageResource(R.drawable.ic_search_outline)
            setColorFilter(UiKit.INK)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "Search files"
            background = RippleDrawable(ColorStateList.valueOf(0x24ffffff), null, UiKit.round(this@RecoveryActivity, Color.WHITE, 20))
            isClickable = true
            visibility = View.GONE
            setOnClickListener { openSearchField() }
        }
        header.addView(searchToggle, LinearLayout.LayoutParams(dp(UiKit.CONTROL), dp(UiKit.CONTROL)))
        overflowButton = UiKit.button(this, "⋮", primary = false) { showFilesOverflow() }.apply {
            contentDescription = "Folder actions"
            textSize = 20f
            setPadding(0, 0, 0, 0)
            visibility = View.GONE
        }
        header.addView(overflowButton, LinearLayout.LayoutParams(dp(UiKit.CONTROL), dp(UiKit.CONTROL)))
        header.addView(
            UiKit.button(this, "⚙", primary = false) { preferences() }.apply {
                contentDescription = "Settings"
                textSize = 20f
                setPadding(0, 0, 0, 0)
            },
            LinearLayout.LayoutParams(dp(UiKit.CONTROL), dp(UiKit.CONTROL))
        )
        root.addView(header)

        // 2. Persistent search bar
        searchBar = UiKit.horizontal(this).apply {
            setPadding(hPad, 0, hPad, dp(4))
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiKit.SURFACE)
        }
        query = EditText(this).apply {
            hint = "Search all files"
            setHintTextColor(UiKit.MUTED)
            setTextColor(UiKit.INK)
            textSize = 14f
            minHeight = dp(UiKit.CONTROL)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = android.graphics.drawable.InsetDrawable(
                UiKit.round(this@RecoveryActivity, UiKit.BG, 5, UiKit.LINE),
                0, dp(3), 0, dp(3)
            )
            setPadding(dp(10), 0, dp(10), 0)
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) {
                    find()
                    true
                } else {
                    false
                }
            }
        }
        searchBar.addView(query, LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f))
        searchBar.addView(
            UiKit.button(this, "Find", primary = false, raised = true) { find() },
            LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(6) }
        )
        root.addView(searchBar)
        root.addView(UiKit.divider(this), LinearLayout.LayoutParams(-1, dp(1)))

        // 3. Live Google Drive upload banner (updated in place; shown on non-Transfers pages while uploading)
        liveDriveBanner = DriveFlowUi.LiveBannerHolder(this).apply {
            attachActions(
                onOpenTransfers = { openDrivePage() },
                onPause = { DriveTransferService.requestPause() }
            )
        }
        root.addView(
            liveDriveBanner.root,
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(hPad, dp(8), hPad, dp(2)) }
        )

        // 4. Single consolidated status strip (collapses to GONE when idle — clear active spinner when busy)
        statusStrip = UiKit.horizontal(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(2), 0)
            minimumHeight = dp(36)
            background = UiKit.round(this@RecoveryActivity, UiKit.SURFACE, 6)
            visibility = View.GONE
            contentDescription = "Activity"
            setOnClickListener { showActivitySheet() }
        }
        statusSpinner = ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(UiKit.ACCENT)
            visibility = View.GONE
        }
        statusStrip.addView(statusSpinner, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
        statusIcon = UiKit.icon(this, R.drawable.ic_ai_outline, UiKit.ACCENT).apply {
            visibility = View.GONE
            contentDescription = "Claude is working"
        }
        statusStrip.addView(statusIcon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })
        status = UiKit.label(this, "", 12.5f, UiKit.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusDetail = UiKit.label(this, "", 11.5f, UiKit.MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val statusCopy = UiKit.vertical(this)
        statusCopy.addView(status)
        statusCopy.addView(statusDetail)
        statusStrip.addView(statusCopy, LinearLayout.LayoutParams(0, -2, 1f))
        statusStrip.addView(UiKit.label(this, "›", 18f, UiKit.MUTED).apply {
            setPadding(dp(6), 0, dp(2), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        cancel = UiKit.button(this, "Stop", primary = false) {
            when {
                prioritizedActiveLane() != null || searching || contentSearching -> stopWork()
                analyzing -> pauseFinding()
                automaticIndexJob != null -> pauseDeviceIndexing()
                findingPaused -> resumeFinding()
                else -> indexBatch()
            }
        }.apply {
            visibility = View.GONE
        }
        statusStrip.addView(cancel, LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(6) })
        root.addView(statusStrip, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(hPad, dp(4), hPad, dp(2))
        })
        // Measurable progress (e.g. "1,203 of 24,000 files") gets a thin bar under the status line.
        statusProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
            progressTintList = ColorStateList.valueOf(UiKit.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(UiKit.LINE)
            visibility = View.GONE
        }
        root.addView(statusProgress, LinearLayout.LayoutParams(-1, dp(3)).apply { setMargins(hPad + dp(12), 0, hPad + dp(12), dp(2)) })
        statusDivider = UiKit.divider(this).apply { visibility = View.GONE }
        root.addView(statusDivider, LinearLayout.LayoutParams(-1, dp(1)))

        // 5. Main scrollable page container (responsive horizontal padding)
        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        content = UiKit.vertical(this).apply { setPadding(hPad, dp(10), hPad, dp(16)) }
        normalContent = content
        scroll.addView(normalContent)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // 6. List / Grid panel for Files, Search, Largest, and opened groups
        listPanel = UiKit.vertical(this).apply { visibility = View.GONE }
        listControls = UiKit.vertical(this).apply { setPadding(hPad, dp(6), hPad, dp(2)) }
        listPanel.addView(listControls)

        fun createAutoPaginateListener() = object : AbsListView.OnScrollListener {
            private var userScrolling = false
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                userScrolling = scrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE
            }
            override fun onScroll(view: AbsListView?, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) {
                if (!userScrolling) return
                if (page == "Largest" && !loadingMoreCatalog && visibleItemCount > 0 && totalItemCount > visibleItemCount) {
                    val totalScanned = catalogSummary?.count ?: 0L
                    if (totalScanned > largestItems.size && firstVisibleItem + visibleItemCount >= totalItemCount - 4) {
                        requestMoreLargestFiles()
                    }
                }
            }
        }

        fileList = ListView(this).apply {
            divider = null
            dividerHeight = 0
            setPadding(hPad, dp(2), hPad, dp(8))
            clipToPadding = false
            itemsCanFocus = true
            setOnScrollListener(createAutoPaginateListener())
        }
        fileAdapter = object : BaseAdapter() {
            override fun getCount() = publishedEntries.size
            override fun getItem(position: Int) = publishedEntries[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getViewTypeCount() = 2
            override fun getItemViewType(position: Int) =
                if (publishedEntries[position] is ListEntry.Folder) 0 else 1

            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                return when (val entry = getItem(position)) {
                    is ListEntry.Folder -> {
                        val holder = (convertView?.tag as? FolderRowHolder)?.takeIf { it.table == tableRows() } ?: createFolderRowHolder()
                        bindFolderRowHolder(holder, entry.path, isHome = false, sizeFraction = null, showDivider = position < count - 1)
                        holder.outer
                    }
                    is ListEntry.Entry -> {
                        val holder = (convertView?.tag as? FileRowHolder)?.takeIf { it.table == tableRows() } ?: createFileRowHolder()
                        bindFileRowHolder(holder, entry.match, entry.showPath, showDivider = position < count - 1)
                        holder.outer
                    }
                }
            }
        }
        fileList.adapter = fileAdapter
        listPanel.addView(fileList, LinearLayout.LayoutParams(-1, 0, 1f))

        fileGrid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(if (UiKit.isWideScreen(this@RecoveryActivity)) 196 else 152)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(if (UiKit.isWideScreen(this@RecoveryActivity)) 10 else 8)
            verticalSpacing = dp(8)
            setPadding(hPad, dp(4), hPad, dp(8))
            clipToPadding = false
            visibility = View.GONE
            setOnScrollListener(createAutoPaginateListener())
        }
        gridAdapter = object : BaseAdapter() {
            override fun getCount() = publishedEntries.size
            override fun getItem(position: Int) = publishedEntries[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val holder = (convertView?.tag as? GridTileHolder) ?: createGridTileHolder()
                bindGridTileHolder(holder, getItem(position))
                return holder.tile
            }
        }
        fileGrid.adapter = gridAdapter
        listPanel.addView(fileGrid, LinearLayout.LayoutParams(-1, 0, 1f))

        // Wide Files list: two columns of the same rows, so the inner screen is not one stretched column.
        fileColumns = GridView(this).apply {
            numColumns = 2
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(8)
            verticalSpacing = dp(0)
            setPadding(hPad, dp(2), hPad, dp(8))
            clipToPadding = false
            visibility = View.GONE
            setOnScrollListener(createAutoPaginateListener())
        }
        fileColumns.adapter = fileAdapter
        listPanel.addView(fileColumns, LinearLayout.LayoutParams(-1, 0, 1f))

        listFooterBar = UiKit.vertical(this).apply {
            setPadding(hPad, dp(4), hPad, dp(6))
            setBackgroundColor(UiKit.BG)
            visibility = View.GONE
        }
        listPanel.addView(listFooterBar)
        root.addView(listPanel, LinearLayout.LayoutParams(-1, 0, 1f))

        // 7. Selection action bar (48dp touch targets, direct Google Drive Upload)
        selectionDivider = View(this).apply {
            setBackgroundColor(UiKit.ACCENT)
            visibility = View.GONE
        }
        root.addView(selectionDivider, LinearLayout.LayoutParams(-1, dp(2)))
        selectionBar = UiKit.horizontal(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(hPad, dp(6), hPad, dp(6))
            setBackgroundColor(UiKit.RAISED)
            visibility = View.GONE
        }
        selectionLabel = UiKit.label(this, "", 13f, UiKit.INK, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        selectionBar.addView(selectionLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        selectionBar.addView(
            UiKit.button(this, "×", primary = false) { clearSelection(); render(false) }.apply {
                contentDescription = "Clear selection"
                textSize = 18f
                setPadding(0, 0, 0, 0)
            },
            LinearLayout.LayoutParams(dp(UiKit.CONTROL), dp(UiKit.CONTROL))
        )
        selectionBar.addView(
            UiKit.button(this, "Upload", primary = true) { startOffloadSelection() }.apply {
                contentDescription = "Upload selected items to Google Drive"
            },
            LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(6) }
        )
        selectionBar.addView(
            UiKit.button(this, "More ▾", primary = false) { selectionActions() }.apply {
                contentDescription = "Selected item actions"
            },
            LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(6) }
        )
        root.addView(selectionBar)
        root.addView(UiKit.divider(this), LinearLayout.LayoutParams(-1, dp(1)))

        // 8. Bottom navigation bar (Files / Storage / Transfers)
        navBar = UiKit.horizontal(this).apply {
            setPadding(hPad, dp(6), hPad, dp(6))
            setBackgroundColor(UiKit.SURFACE)
        }
        for (name in listOf("Files", "Home", "Drive")) {
            val navLabel = when (name) {
                "Home" -> "Storage"
                "Drive" -> "Transfers"
                else -> name
            }
            val b = UiKit.button(this, navLabel, primary = false) {
                if (name == "Drive") openDrivePage() else switch(name)
            }
            tabs[name] = b
            b.setPadding(dp(8), 0, dp(8), 0)
            b.textSize = 12.5f
            navBar.addView(
                b,
                LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f).apply {
                    if (name != "Files") marginStart = dp(6)
                }
            )
        }
        root.addView(navBar)
        root.requestApplyInsets()
        uiReady = true
        applyResponsiveMetrics()

        restoreState(savedInstanceState)
        val keepLimit = limit
        val keepFirst = pendingListFirst
        val keepOffset = pendingListOffset
        val keepY = pendingScrollY
        render(false)

        when {
            page == "Largest" -> refreshCatalogView()
            page == "Index" -> refreshIndexOverview()
            savedInstanceState?.getString("page") == "Cleanup" && granted() -> analyzeCleanup()
            page == "Search" && searchTerm.isNotBlank() && granted() -> find()
        }
        loadLocalReceipts(reconcile = !DriveTransferService.isRunning())
        when (intent?.getStringExtra("open_page")) {
            "Drive" -> {
                page = "Drive"
                openedGroup = null
                render(false)
            }
            "Index" -> {
                page = "Index"
                openedGroup = null
                render(false)
                refreshIndexOverview()
            }
        }
        DriveTransferService.addListener(driveTransferListener)
        limit = keepLimit
        pendingListFirst = keepFirst
        pendingListOffset = keepOffset
        pendingScrollY = keepY
        if (page == "Search" && draftQuery != query.text.toString()) query.setText(draftQuery)
        drawnInCreate = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        when (intent.getStringExtra("open_page")) {
            "Drive" -> openDrivePage()
            "Index" -> switch("Index")
        }
    }

    private fun applyResponsiveMetrics() {
        if (!uiReady) return
        val hPad = UiKit.horizontalContentPadding(this, 12)
        val wide = UiKit.isWideScreen(this)
        header.setPadding(hPad, 0, hPad, 0)
        // The search field joins the header once there is room for it beside the title (Fold inner
        // screen at a large display size is ~590dp), instead of costing a row of its own.
        val inlineSearch = UiKit.headerFitsSearch(this)
        if (inlineSearch && searchBar.parent !== header) {
            root.removeView(searchBar)
            header.addView(searchBar, header.indexOfChild(searchToggle), LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1.7f))
        } else if (!inlineSearch && searchBar.parent === header) {
            header.removeView(searchBar)
            root.addView(searchBar, root.indexOfChild(header) + 1, LinearLayout.LayoutParams(-1, -2))
        }
        searchBar.setPadding(if (inlineSearch) dp(8) else hPad, 0, if (inlineSearch) dp(4) else hPad, if (inlineSearch) 0 else dp(4))
        (liveDriveBanner.root.layoutParams as? LinearLayout.LayoutParams)?.apply {
            setMargins(hPad, dp(4), hPad, dp(2))
            liveDriveBanner.root.layoutParams = this
        }
        statusStrip.setPadding(dp(10), 0, dp(2), 0)
        (statusStrip.layoutParams as? LinearLayout.LayoutParams)?.apply {
            setMargins(hPad, dp(4), hPad, dp(2))
            statusStrip.layoutParams = this
        }
        normalContent.setPadding(hPad, dp(6), hPad, dp(12))
        listControls.setPadding(hPad, dp(2), hPad, 0)
        fileList.setPadding(hPad, 0, hPad, dp(8))
        fileColumns.setPadding(hPad, 0, hPad, dp(8))
        fileGrid.columnWidth = dp(if (wide) 196 else 152)
        fileGrid.horizontalSpacing = dp(if (wide) 10 else 8)
        fileGrid.setPadding(hPad, dp(4), hPad, dp(8))
        listFooterBar.setPadding(hPad, dp(4), hPad, dp(6))
        selectionBar.setPadding(hPad, 0, hPad, 0)
        navBar.setPadding(hPad, 0, hPad, 0)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val wideNow = UiKit.isWideScreen(this)
        val headerSearchNow = UiKit.headerFitsSearch(this)
        val twoColumnsNow = twoColumnList()
        applyResponsiveMetrics()
        // Each breakpoint changes the list layout; render(false) keeps the top visible row.
        if (uiReady && (wideNow != lastWideLayout || headerSearchNow != lastHeaderSearch || twoColumnsNow != lastTwoColumns)) {
            lastWideLayout = wideNow
            lastHeaderSearch = headerSearchNow
            lastTwoColumns = twoColumnsNow
            render(false)
        }
    }

    private fun restoreState(state: Bundle?) {
        if (state == null) return
        safTreeUri = state.getString("safTreeUri")?.let(Uri::parse)
        val restoredPage = state.getString("page") ?: "Home"
        page = if (restoredPage in setOf("Files", "Search", "Largest", "Drive", "Index", "Goals")) restoredPage else "Home"
        folder = state.getString("folder") ?: ""
        activeGoalPlanId = state.getString("activeGoalPlanId")
        draftGoalText = state.getString("draftGoalText") ?: ""
        goalScopeFolder = state.getString("goalScopeFolder") ?: ""
        sizeSort = state.getBoolean("sizeSort")
        folderSort = Recovery.SortOrder.entries.firstOrNull { it.name == state.getString("folderSort") }
            ?: if (sizeSort) Recovery.SortOrder.SIZE_DESC else Recovery.SortOrder.NAME_ASC
        limit = state.getInt("limit", 80)
        searchTerm = state.getString("searchTerm") ?: ""
        searchScope = Recovery.SearchScope(state.getString("scopeFolder") ?: "", state.getBoolean("scopeRecursive", true))
        resultScope = Recovery.SearchScope(
            state.getString("resultFolder") ?: searchScope.folder,
            state.getBoolean("resultRecursive", searchScope.recursive)
        )
        searchSort = Recovery.SortOrder.entries.firstOrNull { it.name == state.getString("searchSort") }
            ?: Recovery.SortOrder.RELEVANCE
        draftQuery = state.getString("query") ?: ""
        query.setText(if (page == "Search" && searchTerm.isNotEmpty()) searchTerm else draftQuery)
        loadSelection()
        pendingListFirst = state.getInt("listFirst", -1)
        pendingListOffset = state.getInt("listOffset", 0)
        pendingScrollY = state.getInt("scrollY", 0)
    }

    internal fun captureListScroll() {
        if (!uiReady || listEntries.isEmpty()) return
        val active = activeFileView()
        // A list that has not been laid out reports position 0. Don't let that wipe a saved position.
        if (active.height <= 0 || active.childCount == 0) return
        pendingListFirst = active.firstVisiblePosition
        pendingListOffset = active.getChildAt(0)?.top ?: 0
    }

    private fun selectionFile() = File(filesDir, "selection-state.bin")

    private fun saveSelection() {
        try {
            if (!hasSelection()) {
                selectionFile().delete()
                return
            }
            val tmp = File(filesDir, "selection-state.tmp")
            java.io.DataOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(tmp))).use { out ->
                out.writeInt(selected.size)
                selected.values.forEach { item ->
                    out.writeUTF(item.path)
                    out.writeLong(item.bytes)
                    out.writeLong(item.modified)
                }
                out.writeInt(selectedFolders.size)
                selectedFolders.forEach { rel -> out.writeUTF(rel) }
            }
            if (!tmp.renameTo(selectionFile())) tmp.delete()
        } catch (_: Exception) {
            // Best-effort; never crash on pause.
        }
    }

    private fun loadSelection() {
        try {
            val f = selectionFile()
            if (!f.isFile) return
            java.io.DataInputStream(java.io.BufferedInputStream(java.io.FileInputStream(f))).use { input ->
                repeat(input.readInt()) {
                    val path = input.readUTF()
                    val size = input.readLong()
                    val modified = input.readLong()
                    selected[path] = Recovery.Item(File(storageRoot(), path), path, size, modified)
                }
                try {
                    val folderCount = input.readInt()
                    repeat(folderCount) {
                        val rel = input.readUTF().trim('/')
                        if (rel.isNotEmpty()) selectedFolders.add(rel)
                    }
                } catch (_: java.io.EOFException) {
                    // Legacy selection-state.bin without folder entries.
                }
            }
        } catch (_: Exception) {
            clearSelection()
        }
    }

    override fun onStart() {
        super.onStart()
        inForeground = true
        phoneStatusHandler.removeCallbacks(phoneStatusTick)
        // First status a minute after opening, once the file scan has started; then every 5 minutes.
        phoneStatusHandler.postDelayed(phoneStatusTick, 60_000L)
    }

    override fun onPause() {
        saveSelection()
        super.onPause()
    }

    override fun onStop() {
        inForeground = false
        cancelAutomaticIndex()
        phoneStatusHandler.removeCallbacks(phoneStatusTick)
        phoneStatusHandler.removeCallbacks(screenPictureRun)
        screenPictureScheduled = false
        if (UiKit.onDialogStyled === screenPictureDialogListener) UiKit.onDialogStyled = null
        pauseScreenSet() // a set only draws while the app is open; the next open carries on where it stopped
        writePhoneStatus() // what the app was doing when it was left
        super.onStop()
    }

    /** The phone status text, built from counts and yes/no state only. */
    internal fun phoneStatusText(): String {
        val pkg = packageManager.getPackageInfo(packageName, 0)
        val lane = prioritizedActiveLane()
        val active = lane?.let(::laneState)
        val indexing = (laneBusy(TaskLane.INDEX) && laneState(TaskLane.INDEX).deviceSearch) || automaticIndexJob != null
        val work = buildList {
            if (analyzing) add(PhoneStatus.Work.FINDING_FILES)
            if (indexing) add(PhoneStatus.Work.MAKING_SEARCHABLE)
            if (lane != null && active != null && !(lane == TaskLane.INDEX && active.deviceSearch)) add(
                when {
                    active.ai -> PhoneStatus.Work.CLAUDE
                    lane == TaskLane.MUTATION -> PhoneStatus.Work.CHANGING_FILES
                    else -> PhoneStatus.Work.OTHER_TASK
                }
            )
            if (DriveTransferService.isRunning()) add(PhoneStatus.Work.DRIVE_TRANSFER)
            if (searching || contentSearching) add(PhoneStatus.Work.SEARCH)
        }
        val ov = indexOverview
        val searchable = ov?.indexedFiles
        val now = android.os.SystemClock.elapsedRealtime()
        val sample = phoneStatusSample
        val gained = if (searchable != null && sample != null) searchable - sample.second else null
        val minutes = sample?.let { (now - it.first) / 60_000.0 }
        if (searchable != null) phoneStatusSample = now to searchable
        val (plans, batches) = runCatching { goalStore.stats() }.getOrDefault(0 to 0)
        val summary = catalogSummary
        val crash = CrashReport.last(this)
        return PhoneStatus.render(
            PhoneStatus.Facts(
                writtenAtMillis = System.currentTimeMillis(),
                appVersion = pkg.versionName.orEmpty(),
                appBuild = pkg.longVersionCode,
                androidSdk = android.os.Build.VERSION.SDK_INT,
                deviceModel = android.os.Build.MODEL.orEmpty(),
                foreground = inForeground,
                appOpenMinutes = (now - openedAtElapsed) / 60_000L,
                work = work,
                filesFound = summary?.count,
                foldersLeft = summary?.pending,
                filesSkipped = summary?.skipped,
                filesUnconfirmed = summary?.provisional,
                scanFinishedAtMillis = summary?.completedAt,
                scanRunning = analyzing,
                scanPaused = findingPaused,
                scanChecking = checkingChanges,
                checkMs = files.lastCheck?.ms,
                checkFolders = files.lastCheck?.folders,
                checkChanged = files.lastCheck?.changedFolders,
                checkEdited = files.lastCheck?.editedFiles,
                checkRelisted = files.lastCheck?.relisted,
                listedFolders = files.lastWalk?.folders,
                listedMs = files.lastWalk?.ms,
                searchableFiles = searchable,
                indexEntries = ov?.totalEntries,
                textParts = ov?.chunks,
                smartParts = ov?.embeddedChunks,
                smartSearchReady = ov?.neuralReady,
                indexProblems = ov?.issues?.size,
                indexRunning = indexing,
                indexPaused = !indexing && (automaticIndexPaused || indexPauseReason != null),
                indexQueued = automaticIndexNeeded,
                searchableGained = gained,
                minutesSinceLastSample = minutes,
                driveTransferRunning = DriveTransferService.isRunning(),
                goalPlans = plans,
                claudeBatchesDone = batches,
                claudeKeySaved = keys.configured(),
                lastCrashTypes = PhoneStatus.crashTypes(crash),
                lastCrashAtMillis = CrashReport.lastAt(this),
                lastCrashFrames = PhoneStatus.crashFrames(crash),
                lastCrashBuild = PhoneStatus.crashBuild(crash),
                lastCrashDuring = PhoneStatus.crashScreen(crash),
                claudeSpend = runCatching { ClaudeMeter.statusLine(ClaudeMeter.totals(), claudeState().working) }.getOrNull(),
                screenPicturesOn = ScreenPictures.enabled(this),
                screenPicturesWords = ScreenSet.statusWords(this)
            )
        )
    }

    /** Saves the phone status file to Drive in the background, at most once a minute, only with an existing Drive sign-in. */
    internal fun writePhoneStatus() {
        if (!PhoneStatus.enabled(this)) return
        val tokenSource = phoneStatusTokenForTest
        // Unit tests have no Google sign-in; only run there when a test supplies one.
        if (tokenSource == null && android.os.Build.FINGERPRINT == "robolectric") return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastPhoneStatusAttempt != 0L && now - lastPhoneStatusAttempt < 60_000L) return
        if (!phoneStatusBusy.compareAndSet(false, true)) return
        lastPhoneStatusAttempt = now
        val text = try {
            phoneStatusText()
        } catch (_: Exception) {
            phoneStatusBusy.set(false)
            return
        }
        val ctx = applicationContext
        val clientFactory = phoneStatusClientForTest
        val journal = offloadJournal
        try {
            phoneStatusExecutor.execute {
                val at = System.currentTimeMillis()
                try {
                    // Silent: never shows a sign-in screen. Without an earlier Drive sign-in nothing is written.
                    val token = if (tokenSource != null) tokenSource() else refreshDriveTokenSync()
                    if (token.isNullOrBlank()) {
                        PhoneStatus.recordResult(ctx, at, saved = false, problem = "Connect Google Drive in Transfers first")
                    } else {
                        val client = clientFactory?.invoke(token)
                            ?: DriveOffload(token, journal, tokenRefresher = { refreshDriveTokenSync() })
                        client.writeStatusFile(text)
                        // Which Google account it went to, shown in Settings (never in the file).
                        val account = runCatching { client.account().email }.getOrNull()
                        PhoneStatus.recordResult(ctx, at, saved = true, problem = null, account = account)
                    }
                } catch (e: DriveOffload.DriveException) {
                    PhoneStatus.recordResult(ctx, at, saved = false, problem = "Drive error (${e.kind.name.lowercase(Locale.US)})")
                } catch (t: Throwable) {
                    PhoneStatus.recordResult(ctx, at, saved = false, problem = "Could not save (${t.javaClass.simpleName})")
                } finally {
                    phoneStatusBusy.set(false)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            phoneStatusBusy.set(false)
        }
    }

    /** Takes a screen picture once the screen settles, if they are switched on. Cheap to call often. */
    internal fun scheduleScreenPicture() {
        if (screenPictureScheduled || !inForeground || !ScreenPictures.enabled(this)) return
        screenPictureScheduled = true
        phoneStatusHandler.postDelayed(screenPictureRun, ScreenPictures.SETTLE_MS)
    }

    /**
     * Copies this window (plus the dialog on top, if any) into a small JPEG and saves it to Drive in the
     * background, replacing the oldest of the kept pictures. Pictures show names, so they only ever go to
     * the user's own Drive: never to logs, the status file or anywhere else.
     */
    internal fun captureScreenPicture() {
        if (!inForeground || isFinishing || !ScreenPictures.enabled(this)) return
        val sink = screenPictureSinkForTest
        if (sink == null && android.os.Build.FINGERPRINT == "robolectric") return
        val dialog = UiKit.topDialog()
        val cover = resources.configuration.screenWidthDp < 500
        val screen = ScreenPictures.screenWord(page, openedGroup != null, dialog != null)
        // Local only (never uploaded): the folder or group shown, so moving between folders counts as a new screen.
        val key = "$screen|$cover|${dialog?.let { System.identityHashCode(it) } ?: 0}|${folder.hashCode()}|" +
            "${openedGroup?.let { System.identityHashCode(it) } ?: 0}"
        val now = android.os.SystemClock.elapsedRealtime()
        if (!ScreenPictures.due(lastScreenPictureKey, lastScreenPictureAt, key, now)) {
            // A new screen too soon after the last picture: try again when the gap is over (if still open).
            if (key != lastScreenPictureKey && !screenPictureScheduled) {
                screenPictureScheduled = true
                phoneStatusHandler.postDelayed(screenPictureRun, ScreenPictures.NEW_SCREEN_GAP_MS - (now - lastScreenPictureAt))
            }
            return
        }
        val decor = window?.decorView ?: return
        if (decor.width <= 0 || decor.height <= 0) return
        if (!screenPictureBusy.compareAndSet(false, true)) return
        lastScreenPictureKey = key
        lastScreenPictureAt = now
        val scale = ScreenPictures.scaleFor(decor.width)
        val base = try {
            android.graphics.Bitmap.createBitmap(
                maxOf(1, (decor.width * scale).toInt()), maxOf(1, (decor.height * scale).toInt()), android.graphics.Bitmap.Config.ARGB_8888
            )
        } catch (_: Throwable) {
            screenPictureBusy.set(false)
            return
        }
        val at = System.currentTimeMillis()
        copyWindowInto(window, decor, base, scale) {
            val dWindow = dialog?.window
            val dDecor = dWindow?.decorView
            if (dialog == null || !dialog.isShowing || dDecor == null || dDecor.width <= 0 || dDecor.height <= 0) {
                saveScreenPicture(base, at, screen, cover, sink)
                return@copyWindowInto
            }
            val over = try {
                android.graphics.Bitmap.createBitmap(
                    maxOf(1, (dDecor.width * scale).toInt()), maxOf(1, (dDecor.height * scale).toInt()), android.graphics.Bitmap.Config.ARGB_8888
                )
            } catch (_: Throwable) {
                null
            }
            if (over == null) {
                saveScreenPicture(base, at, screen, cover, sink)
                return@copyWindowInto
            }
            copyWindowInto(dWindow, dDecor, over, scale) {
                val mine = IntArray(2).also { decor.getLocationOnScreen(it) }
                val theirs = IntArray(2).also { dDecor.getLocationOnScreen(it) }
                val canvas = android.graphics.Canvas(base)
                canvas.drawColor(0x99000000.toInt()) // the dim behind a dialog
                canvas.drawBitmap(over, (theirs[0] - mine[0]) * scale, (theirs[1] - mine[1]) * scale, null)
                over.recycle()
                saveScreenPicture(base, at, screen, cover, sink)
            }
        }
    }

    /** PixelCopy of a window (sees hardware-drawn content); falls back to drawing its views. Calls [done] on the main thread. */
    private fun copyWindowInto(win: android.view.Window, decor: View, into: android.graphics.Bitmap, scale: Float, done: () -> Unit) {
        fun drawViews() {
            try {
                val c = android.graphics.Canvas(into)
                c.scale(scale, scale)
                decor.draw(c)
            } catch (_: Throwable) {
            }
        }
        if (android.os.Build.FINGERPRINT == "robolectric") {
            drawViews()
            done()
            return
        }
        try {
            android.view.PixelCopy.request(win, into, { result ->
                if (result != android.view.PixelCopy.SUCCESS) drawViews()
                done()
            }, phoneStatusHandler)
        } catch (_: Throwable) {
            drawViews()
            done()
        }
    }

    private fun saveScreenPicture(bitmap: android.graphics.Bitmap, at: Long, screen: String, cover: Boolean, sink: ((Int, String, ByteArray) -> Unit)?) {
        val ctx = applicationContext
        val journal = offloadJournal
        val tokenSource = phoneStatusTokenForTest
        val clientFactory = phoneStatusClientForTest
        try {
            // Same single thread as the status file, so the two never race to create the Drive folder.
            phoneStatusExecutor.execute {
                try {
                    // Switched off after the capture: drop it unsent.
                    if (!ScreenPictures.enabled(ctx)) {
                        bitmap.recycle()
                        return@execute
                    }
                    val jpeg = java.io.ByteArrayOutputStream().use { out ->
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, ScreenPictures.JPEG_QUALITY, out)
                        out.toByteArray()
                    }
                    bitmap.recycle()
                    val name = ScreenPictures.fileName(at, screen, cover)
                    if (sink != null) {
                        sink(ScreenPictures.takeSlot(ctx), name, jpeg)
                        ScreenPictures.recordResult(ctx, at, saved = true, problem = null)
                        return@execute
                    }
                    val token = if (tokenSource != null) tokenSource() else refreshDriveTokenSync()
                    if (token.isNullOrBlank()) {
                        ScreenPictures.recordResult(ctx, at, saved = false, problem = "Connect Google Drive in Transfers first")
                    } else {
                        val client = clientFactory?.invoke(token)
                            ?: DriveOffload(token, journal, tokenRefresher = { refreshDriveTokenSync() })
                        // Switched off while this one waited: drop it unsent.
                        if (!ScreenPictures.enabled(ctx)) return@execute
                        client.writeScreenPicture(ScreenPictures.takeSlot(ctx), name, jpeg) { ScreenPictures.enabled(ctx) }
                        ScreenPictures.recordResult(ctx, at, saved = true, problem = null)
                    }
                } catch (_: DriveOffload.ScreenPicturesOffException) {
                    // Switched off mid-save: nothing was sent, nothing to report.
                } catch (_: DriveOffload.SharedDestinationException) {
                    ScreenPictures.recordResult(ctx, at, saved = false, problem = "Not sent: the Drive folder or a picture is shared")
                } catch (e: DriveOffload.DriveException) {
                    ScreenPictures.recordResult(ctx, at, saved = false, problem = "Drive error (${e.kind.name.lowercase(Locale.US)})")
                } catch (t: Throwable) {
                    ScreenPictures.recordResult(ctx, at, saved = false, problem = "Could not save (${t.javaClass.simpleName})")
                } finally {
                    screenPictureBusy.set(false)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            bitmap.recycle()
            screenPictureBusy.set(false)
        }
    }

    // --- "Every screen" set -------------------------------------------------------------------------

    private fun appBuild(): Long = try {
        packageManager.getPackageInfo(packageName, 0).longVersionCode
    } catch (_: Exception) {
        0L
    }

    /** Starts a set when one is due (new build, switched on, or [ScreenSet.INTERVAL_MS] since the last). */
    internal fun startScreenSet(force: Boolean) {
        if (screenSetRun != null || !inForeground || !uiReady || isFinishing || !granted()) return
        val build = appBuild()
        val now = System.currentTimeMillis()
        if (!ScreenSet.due(this, build, now, force)) return
        val decor = window?.decorView ?: return
        if (decor.width <= 0 || decor.height <= 0) return
        ScreenSet.recordStart(this, build, now)
        screenSetRun = ScreenSetRun(build, ScreenSet.sizes(this, decor.width, decor.height), android.os.SystemClock.uptimeMillis())
        // Ask every screen's data to load (as opening it would), then draw once it has had time to arrive.
        if (largestItems.isEmpty()) refreshCatalogView()
        loadLocalReceipts(reconcile = false)
        refreshIndexOverview()
        reloadGoalPlans()
        if (listingPath != folder && loadingPath != folder) loadDirectory(folder)
        phoneStatusHandler.removeCallbacks(screenSetStep)
        phoneStatusHandler.postDelayed(screenSetStep, ScreenSet.PRIME_MS)
    }

    /** Left the app mid-set: keep what is drawn so far and carry on at the next open (Cory often opens it briefly). */
    private fun pauseScreenSet() {
        phoneStatusHandler.removeCallbacks(screenSetStart)
        phoneStatusHandler.removeCallbacks(screenSetStep)
        val run = screenSetRun ?: return
        if (run.finished || run.pausedAt != 0L) return
        run.pausedAt = android.os.SystemClock.elapsedRealtime()
        run.pausedAtUptime = android.os.SystemClock.uptimeMillis()
    }

    /** True when a paused set carries on; false when there is none (or it is too old and is dropped). */
    private fun resumeScreenSet(): Boolean {
        val run = screenSetRun ?: return false
        if (run.finished || run.pausedAt == 0L) return false
        if (android.os.SystemClock.elapsedRealtime() - run.pausedAt > ScreenSet.RESUME_WITHIN_MS ||
            run.build != appBuild() || !ScreenPictures.enabled(this)
        ) {
            cancelScreenSet()
            return false
        }
        // Time away doesn't count toward the run's limit.
        run.startedAt += android.os.SystemClock.uptimeMillis() - run.pausedAtUptime
        run.pausedAt = 0L
        run.pausedAtUptime = 0L
        phoneStatusHandler.removeCallbacks(screenSetStep)
        phoneStatusHandler.postDelayed(screenSetStep, ScreenSet.START_DELAY_MS)
        return true
    }

    internal fun cancelScreenSet() {
        phoneStatusHandler.removeCallbacks(screenSetStart)
        phoneStatusHandler.removeCallbacks(screenSetStep)
        val run = screenSetRun ?: return
        if (run.finished) return // already drawn; the save checks the switch before every picture it sends
        run.cancelled = true
        screenSetRun = null
    }

    /** Only while nobody is using the phone: no touch for a moment, no dialog, no keyboard, window in front. */
    private fun screenSetIdle(): Boolean {
        screenSetIdleForTest?.let { return it }
        if (!hasWindowFocus() || UiKit.topDialog() != null) return false
        if (window?.decorView?.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) return false
        return android.os.SystemClock.uptimeMillis() - lastTouchAt >= ScreenSet.IDLE_MS
    }

    private fun runScreenSetStep() {
        val run = screenSetRun ?: return
        if (!inForeground || run.pausedAt != 0L) return // carries on from resumeScreenSet()
        if (!ScreenPictures.enabled(this) || isFinishing) {
            cancelScreenSet()
            return
        }
        if (android.os.SystemClock.uptimeMillis() - run.startedAt > ScreenSet.RUN_TIMEOUT_MS) {
            cancelScreenSet()
            ScreenSet.recordResult(this, System.currentTimeMillis(), 0, emptyList(), "Not finished: the app was in use", run.longestMs)
            return
        }
        if (!screenSetIdle()) {
            phoneStatusHandler.postDelayed(screenSetStep, 1_000L)
            return
        }
        val step = ScreenSet.STEPS[run.next % ScreenSet.STEPS.size]
        val size = run.sizes[run.next / ScreenSet.STEPS.size]
        val started = android.os.SystemClock.uptimeMillis()
        val parts = try {
            check(screenSetFailForTest?.invoke(size.word, step.word) != true) { "Drawing failed (test)" }
            captureSetStep(step, size)
        } catch (_: Throwable) {
            null
        }
        run.longestMs = maxOf(run.longestMs, android.os.SystemClock.uptimeMillis() - started)
        run.next++
        if (parts.isNullOrEmpty()) run.failedSteps.incrementAndGet() else encodeSetParts(run, size, step, parts)
        if (run.next < run.total) phoneStatusHandler.postDelayed(screenSetStep, ScreenSet.STEP_GAP_MS)
        else finishScreenSet(run)
    }

    /**
     * Draws one screen at [size], top to bottom, into screen-sized pictures, then puts the real screen
     * back exactly as it was. All of it happens inside this one main-thread step, so no frame of the
     * drawn screen ever reaches the display.
     */
    private fun captureSetStep(step: ScreenSet.Step, size: ScreenSet.Size): List<android.graphics.Bitmap> {
        val decor = window.decorView
        val realW = decor.width
        val realH = decor.height
        val list = activeFileView()
        val showList = listPanel.visibility == View.VISIBLE
        val saved = SavedScreen(
            page, openedGroup, groupParent, sortMenuOpen, folderSortMenuOpen, searchOpen, searchOpenPage,
            pendingScrollY, pendingListFirst, pendingListOffset, scroll.scrollY, showList,
            list.firstVisiblePosition, list.getChildAt(0)?.top ?: 0
        )
        val scale = ScreenSet.scaleFor(size.widthPx)
        // The search box moves between rows at the other size, which drops focus: give it back after.
        val focused = currentFocus
        try {
            return ScreenSet.withScreenSize(resources, size.widthDp, size.heightDp) {
                applyResponsiveMetrics()
                val pageName = step.page
                if (pageName != null) drawSetPage(pageName, size, decor, scale)
                else drawSetDialog(
                    when (step.word) {
                        "Settings" -> preferences(snapshot = true)
                        ClaudeUi.SHEET_WORD -> showClaudeSheet(snapshot = true)
                        else -> showActivitySheet(snapshot = true)
                    },
                    size, scale
                )
            }
        } finally {
            applyResponsiveMetrics()
            restoreScreen(saved, decor, realW, realH, rerender = step.page != null)
            if (focused != null && focused.isAttachedToWindow && !focused.isFocused) focused.requestFocus()
        }
    }

    private fun drawSetPage(pageName: String, size: ScreenSet.Size, decor: View, scale: Float): List<android.graphics.Bitmap> {
        page = pageName
        openedGroup = null
        groupParent = null
        sortMenuOpen = false
        folderSortMenuOpen = false
        render(resetScroll = false, snapshot = true)
        val showList = listPanel.visibility == View.VISIBLE
        if (showList) activeFileView().setSelection(0) else scroll.scrollTo(0, 0)
        ScreenSet.layoutExactly(decor, size.widthPx, size.heightPx)
        var total = size.heightPx
        if (showList) {
            // A list of thousands has no bottom to reach: its first screens, with the bar below it.
            val lv = activeFileView()
            val n = lv.adapter?.count ?: 0
            if (n > 0 && lv.lastVisiblePosition < n - 1) total = size.heightPx * ScreenSet.LIST_SCREENS
        } else {
            val child = scroll.getChildAt(0)
            if (child != null) total = size.heightPx + maxOf(0, child.measuredHeight - scroll.height)
        }
        total = minOf(total, size.heightPx * ScreenSet.MAX_PARTS)
        if (total != size.heightPx) ScreenSet.layoutExactly(decor, size.widthPx, total)
        return ScreenSet.drawParts(decor, size.widthPx, total, size.heightPx, scale)
    }

    /** A dialog built but never shown: drawn full length on the dimmed backdrop a real one has. */
    private fun drawSetDialog(dialog: AlertDialog, size: ScreenSet.Size, scale: Float): List<android.graphics.Bitmap> {
        val d = dialog.window?.decorView ?: return emptyList()
        val margin = dp(16)
        val width = if (UiKit.isWideScreen(this)) dp(minOf(560, size.widthDp - 48)) else size.widthPx - 2 * margin
        d.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        d.layout(0, 0, d.measuredWidth, d.measuredHeight)
        // Never shown, so tick boxes are still mid-animation from unticked: finish them so the picture is true.
        d.jumpDrawablesToCurrentState()
        val dh = d.measuredHeight
        val fits = dh + 2 * margin <= size.heightPx
        val total = if (fits) size.heightPx else dh + 2 * margin
        val top = if (fits) (size.heightPx - dh) / 2 else margin
        return ScreenSet.drawParts(d, size.widthPx, total, size.heightPx, scale, SET_BACKDROP, (size.widthPx - width) / 2, top)
    }

    private fun restoreScreen(saved: SavedScreen, decor: View, width: Int, height: Int, rerender: Boolean) {
        page = saved.page
        openedGroup = saved.openedGroup
        groupParent = saved.groupParent
        sortMenuOpen = saved.sortMenuOpen
        folderSortMenuOpen = saved.folderSortMenuOpen
        searchOpen = saved.searchOpen
        searchOpenPage = saved.searchOpenPage
        if (rerender) render(resetScroll = false, snapshot = true)
        pendingScrollY = saved.pendingScrollY
        pendingListFirst = saved.pendingListFirst
        pendingListOffset = saved.pendingListOffset
        if (width <= 0 || height <= 0) return
        ScreenSet.layoutExactly(decor, width, height)
        if (saved.showList) {
            val lv = activeFileView()
            if (lv is ListView) lv.setSelectionFromTop(saved.listFirst, saved.listTop) else lv.setSelection(saved.listFirst)
            ScreenSet.layoutExactly(decor, width, height)
        } else {
            scroll.scrollTo(0, saved.scrollY)
        }
        decor.requestLayout()
        decor.invalidate()
    }

    /** JPEGs are made on the status thread, off the main thread; the bitmaps are freed as they go. */
    private fun encodeSetParts(run: ScreenSetRun, size: ScreenSet.Size, step: ScreenSet.Step, parts: List<android.graphics.Bitmap>) {
        try {
            phoneStatusExecutor.execute {
                try {
                    if (run.cancelled || !ScreenPictures.enabled(applicationContext)) return@execute
                    // All parts of a screen or none: a half-encoded screen counts as not drawn.
                    val encoded = parts.mapIndexed { i, bmp ->
                        val jpeg = java.io.ByteArrayOutputStream().use { out ->
                            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, ScreenPictures.JPEG_QUALITY, out)
                            out.toByteArray()
                        }
                        check(jpeg.isNotEmpty()) { "JPEG encode failed" }
                        ScreenSet.fileName(size.word, step, i + 1, parts.size) to jpeg
                    }
                    run.pictures.addAll(encoded)
                } catch (_: Throwable) {
                    run.failedSteps.incrementAndGet()
                } finally {
                    parts.forEach { it.recycle() }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            parts.forEach { it.recycle() }
        }
    }

    private fun finishScreenSet(run: ScreenSetRun) {
        run.finished = true
        val ctx = applicationContext
        val sink = screenSetSinkForTest
        val tokenSource = phoneStatusTokenForTest
        val clientFactory = phoneStatusClientForTest
        val journal = offloadJournal
        val sizes = run.sizes.map { it.word }
        try {
            // Queued after every picture's JPEG on the same thread, so the set is complete here.
            phoneStatusExecutor.execute {
                val at = System.currentTimeMillis()
                try {
                    if (!ScreenPictures.enabled(ctx)) return@execute
                    val pictures = synchronized(run.pictures) { run.pictures.toList() }
                    if (pictures.isEmpty()) {
                        ScreenSet.recordResult(ctx, at, 0, sizes, "No screen could be drawn", run.longestMs)
                        return@execute
                    }
                    val hashes = pictures.associate { (name, bytes) -> name to ScreenSet.hash(bytes) }
                    val failed = run.failedSteps.get()
                    val before = ScreenSet.savedHashes(ctx)
                    val result = if (sink != null) {
                        sink(pictures)
                        DriveOffload.ScreenSetResult(pictures.size, 0, 0, 0, hashes.keys)
                    } else {
                        val token = if (tokenSource != null) tokenSource() else refreshDriveTokenSync()
                        if (token.isNullOrBlank()) {
                            ScreenSet.recordResult(ctx, at, 0, sizes, "Connect Google Drive in Transfers first", run.longestMs)
                            return@execute
                        }
                        val client = clientFactory?.invoke(token)
                            ?: DriveOffload(token, journal, tokenRefresher = { refreshDriveTokenSync() })
                        val unchanged = hashes.filter { (name, h) -> before[name] == h }.keys
                        // Only a full set may tidy away screens it has no picture of; a partial one keeps them.
                        client.writeScreenSet(pictures, sizes.toSet(), unchanged, complete = failed == 0) { ScreenPictures.enabled(ctx) }
                    }
                    // Remember only what Drive really holds now: a skipped (shared) picture is not "unchanged" next time.
                    val notSaved = hashes.keys - result.savedNames
                    ScreenSet.saveHashes(ctx, before - notSaved + hashes.filterKeys { it in result.savedNames })
                    val problems = listOfNotNull(
                        if (failed > 0) "$failed of ${run.total} screens could not be drawn" else null,
                        if (result.skippedShared > 0) "${result.skippedShared} picture${if (result.skippedShared == 1) "" else "s"} not sent: shared in Drive" else null
                    )
                    ScreenSet.recordResult(ctx, at, result.savedNames.size, sizes, problems.joinToString("; ").ifEmpty { null }, run.longestMs)
                } catch (_: DriveOffload.ScreenPicturesOffException) {
                    // Switched off mid-save: nothing more was sent.
                } catch (_: DriveOffload.SharedDestinationException) {
                    ScreenSet.recordResult(ctx, at, 0, sizes, "Not sent: the Drive folder is shared", run.longestMs)
                } catch (e: DriveOffload.DriveException) {
                    ScreenSet.recordResult(ctx, at, 0, sizes, "Drive error (${e.kind.name.lowercase(Locale.US)})", run.longestMs)
                } catch (t: Throwable) {
                    ScreenSet.recordResult(ctx, at, 0, sizes, "Could not save (${t.javaClass.simpleName})", run.longestMs)
                } finally {
                    ui { if (screenSetRun === run) screenSetRun = null }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            screenSetRun = null
        }
    }

    internal fun dp(value: Int) = UiKit.dp(this, value)
    internal fun bytes(n: Long) = UiKit.formatBytes(this, n)
    internal fun granted() = Environment.isExternalStorageManager()

    @JvmName("setStatus")
    internal fun setStatus(msg: String, ai: Boolean = false) {
        statusMessage = msg
        statusUsesAi = ai
        refreshWork()
    }

    /** A finished move, delete or plan: shown briefly in the strip, kept under Activity. */
    @JvmName("showResult")
    internal fun showResult(msg: String) {
        lastResult = msg to System.currentTimeMillis()
        setStatus(msg)
        resultHandler.removeCallbacks(clearResult)
        resultHandler.postDelayed(clearResult, RESULT_LINGER_MS)
    }

    internal fun allowed(): Boolean {
        if (granted()) return true
        setStatus("Allow all-files access in Android Settings to browse your device.")
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
        return false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("permissionPrompted", permissionPrompted)
        outState.putString("page", page)
        outState.putString("folder", folder)
        outState.putBoolean("sizeSort", folderSort == Recovery.SortOrder.SIZE_DESC)
        outState.putString("folderSort", folderSort.name)
        outState.putInt("limit", limit)
        outState.putString("searchTerm", searchTerm)
        outState.putString("query", if (uiReady) query.text.toString() else "")
        outState.putString("scopeFolder", searchScope.folder)
        outState.putBoolean("scopeRecursive", searchScope.recursive)
        outState.putString("resultFolder", resultScope.folder)
        outState.putBoolean("resultRecursive", resultScope.recursive)
        outState.putString("searchSort", searchSort.name)
        outState.putString("safTreeUri", safTreeUri?.toString())
        outState.putString("activeGoalPlanId", activeGoalPlanId)
        outState.putString("draftGoalText", draftGoalText)
        outState.putString("goalScopeFolder", goalScopeFolder)
        saveSelection()
        if (uiReady) {
            val active = activeFileView()
            outState.putInt("listFirst", active.firstVisiblePosition)
            outState.putInt("listOffset", active.getChildAt(0)?.top ?: 0)
            outState.putInt("scrollY", scroll.scrollY)
        }
        super.onSaveInstanceState(outState)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        lastTouchAt = android.os.SystemClock.uptimeMillis()
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        val justCreated = drawnInCreate
        drawnInCreate = false
        inForeground = true
        UiKit.onDialogStyled = screenPictureDialogListener
        phoneStatusHandler.removeCallbacks(screenSetStart)
        if (!resumeScreenSet()) phoneStatusHandler.postDelayed(screenSetStart, ScreenSet.START_DELAY_MS)
        if (!::content.isInitialized) return
        if (!granted()) {
            if (analyzing) resumeScan = true
            initializedCatalog = false
            stopAll()
            driveContinuation = null
            pendingDriveStart = null
            setStatus("File access required.")
            render(false)
            if (!permissionPrompted) {
                permissionPrompted = true
                root.post { if (!isFinishing && !granted()) allowed() }
            }
        } else {
            // Right after onCreate the page was just drawn and receipts are loading: drawing it again here
            // doubled the work before the first frame. Coming back to the app still refreshes both.
            if (!justCreated || statusMessage == "File access required." || statusMessage.startsWith("Allow all-files")) {
                if (page == "Files") {
                    captureListScroll()
                    invalidateBrowse()
                }
                if (statusMessage == "File access required." || statusMessage.startsWith("Allow all-files")) {
                    setStatus("")
                }
                loadLocalReceipts(reconcile = false)
                render(false)
            }
            if (!initializedCatalog) {
                initializedCatalog = true
                resumeScan = false
                // A completed catalog is not a current one: look for what changed since it was saved.
                scan(ScanMode.CHECK)
            } else if (resumeScan) {
                resumeScan = false
                scan(ScanMode.CHECK)
            }
            pendingDriveStart?.let { deferred ->
                pendingDriveStart = null
                deferred()
            }
            scheduleAutomaticIndex()
        }
    }

    internal fun switch(name: String) {
        // An idle one-off message belongs to the page it came from. Pause and finish notices stay:
        // they describe the whole app and the pause one carries Resume.
        if (name != page && !anyLaneBusy() && !searching && !contentSearching && !analyzing &&
            !statusMessage.startsWith(WorkStatus.PAUSED) && !statusMessage.startsWith(WorkStatus.FINISHED)) {
            statusMessage = ""
            statusUsesAi = false
        }
        page = name
        limit = 80
        openedGroup = null
        groupParent = null
        sortMenuOpen = false
        folderSortMenuOpen = false
        render()
        if (name == "Largest") refreshCatalogView()
        if (name == "Drive") loadLocalReceipts(reconcile = false)
        if (name == "Index") refreshIndexOverview()
    }

    private fun prioritizedActiveLane(): TaskLane? {
        val order = when (page) {
            "Index" -> listOf(TaskLane.INDEX, TaskLane.MUTATION, TaskLane.ANALYSIS)
            "Goals", "Copies", "Cleanup", "Groups" -> listOf(TaskLane.ANALYSIS, TaskLane.MUTATION, TaskLane.INDEX)
            else -> listOf(TaskLane.MUTATION, TaskLane.ANALYSIS, TaskLane.INDEX)
        }
        return order.firstOrNull { laneBusy(it) }
    }

    internal fun cancelLane(lane: TaskLane, updateUi: Boolean = true) {
        val state = laneState(lane)
        val clearedBeforeStart: Boolean
        var cleanup: (() -> Unit)? = null
        synchronized(state) {
            if (!state.busy) return
            state.cancelled = true
            val f = state.future
            val t = state.thread
            f?.cancel(true)
            t?.interrupt()
            // Reading files only adds to the search index, so a pause takes effect at once even if
            // the worker is inside a slow step (a download, a big photo). Whatever it was doing is
            // discarded by generation; the single index thread keeps writers in order. File moves
            // and deletes (other lanes) still wait until they are safely finished.
            clearedBeforeStart = (t == null) || lane == TaskLane.INDEX
            if (clearedBeforeStart) {
                state.generation++
                state.busy = false
                state.future = null
                state.message = ""
                state.ai = false
                cleanup = state.onCleanup
                state.onCleanup = null
            }
        }
        cleanup?.invoke()
        if (updateUi && clearedBeforeStart) {
            setStatus(if (lane == TaskLane.INDEX) WorkStatus.PAUSED else "Stopped")
            refreshWork()
            if (page in taskGatedPages || (page == "Groups" && lane == TaskLane.ANALYSIS)) render(false)
        }
    }

    private fun stopAll() {
        cancelAutomaticIndex()
        browseGeneration++
        censusGeneration++
        cancelSearch()
        browseJob?.cancel(true)
        loadingPath = null
        censusJob?.cancel(true)
        activeDriveClient?.cancel()
        TaskLane.entries.forEach { cancelLane(it, updateUi = false) }
        searching = false
        analyzing = false
        refreshWork()
    }

    internal fun isIndexingActive(): Boolean = laneBusy(TaskLane.INDEX) || automaticIndexJob != null

    @JvmName("setAutomaticIndexPaused")
    internal fun setAutomaticIndexPaused(paused: Boolean) {
        automaticIndexPaused = paused
        getSharedPreferences("file_presentation", MODE_PRIVATE)
            .edit()
            .putBoolean("automatic_index_paused", paused)
            .apply()
    }

    internal fun requestAutomaticIndex() {
        automaticIndexRequestSeq++
        automaticIndexNeeded = true
        scheduleAutomaticIndex()
    }

    internal fun pauseDeviceIndexing() {
        setAutomaticIndexPaused(true)
        val hadAuto = automaticIndexJob != null
        val hadLane = laneBusy(TaskLane.INDEX) && laneState(TaskLane.INDEX).deviceSearch
        cancelAutomaticIndex()
        if (hadLane) cancelLane(TaskLane.INDEX)
        if (hadAuto || !hadLane) {
            setStatus(WorkStatus.PAUSED)
        }
        if (page == "Home") refreshHome() else if (page == "Index") render(false)
    }

    private fun stopWork() {
        // Hitting Stop or Pause on any task must keep background auto-indexing paused so it never auto-restarts right behind the user's Stop tap.
        setAutomaticIndexPaused(true)
        val activeLane = prioritizedActiveLane()
        when {
            activeLane != null -> {
                cancelAutomaticIndex()
                if (activeLane == TaskLane.MUTATION) activeDriveClient?.cancel()
                cancelLane(activeLane)
            }
            searching || contentSearching -> {
                cancelAutomaticIndex()
                cancelSearch()
                searchDetail = "Search stopped · ${localHits.size} matches kept"
                setStatus(searchDetail)
                if (page == "Search") render(false)
            }
        }
        refreshWork()
    }

    internal fun refreshWork() {
        if (!::statusStrip.isInitialized) return
        val driveRunning = DriveTransferService.isRunning()
        val activeLane = prioritizedActiveLane()
        val activeState = activeLane?.let(::laneState)
        val hasStoppable = activeState != null || searching || contentSearching || analyzing || (!driveRunning && automaticIndexJob != null)
        val hideIdleIndexCompletion = !hasStoppable && page != "Home" && statusMessage.startsWith(WorkStatus.FINISHED)
        val discovering = activeState == null && !searching && !contentSearching && analyzing
        val autoReading = activeState == null && !searching && !contentSearching && !analyzing &&
            !driveRunning && automaticIndexJob != null
        val work: WorkStatus.Line = when {
            activeState != null && activeState.message.isNotBlank() ->
                if (activeLane == TaskLane.INDEX && activeState.deviceSearch)
                    WorkStatus.localProgress(activeState.message)
                else WorkStatus.Line(activeState.message)
            activeState != null -> WorkStatus.Line("Working…")
            searching || contentSearching -> WorkStatus.Line(searchDetail.ifBlank { "Searching…" })
            discovering -> WorkStatus.Line(WorkStatus.FINDING,
                if (automaticIndexPaused) "On device · Text search paused"
                else "Automatic · On device · No Claude")
            autoReading -> WorkStatus.localProgress(automaticIndexProgress)
            !driveRunning && findingPaused && granted() -> WorkStatus.Line("Paused finding your files",
                statusMessage.substringAfter("Paused finding your files: ", "Resume to check for changes"))
            !driveRunning && page == "Home" && granted() &&
                (automaticIndexPaused || indexPauseReason != null) &&
                (statusMessage.isBlank() || statusMessage == WorkStatus.PAUSED || statusMessage.startsWith(WorkStatus.FINISHED)) ->
                WorkStatus.Line(WorkStatus.PAUSED, indexPauseReason ?: "Saved results are still available")
            !driveRunning && !hideIdleIndexCompletion && statusMessage.isNotBlank() -> WorkStatus.Line(statusMessage)
            else -> WorkStatus.Line("")
        }
        val line = work.text
        // A paused search setup offers Resume right where the pause is reported.
        val offerResume = !hasStoppable && !driveRunning && (findingPaused || line.startsWith(WorkStatus.PAUSED)) && granted()
        cancel.visibility = if (hasStoppable || offerResume) View.VISIBLE else View.GONE
        cancel.text = when {
            offerResume -> WorkStatus.RESUME
            activeState != null -> "Stop"
            searching || contentSearching -> "Stop"
            else -> "Pause"
        }
        val headline = when {
            discovering && checkingChanges -> WorkStatus.CHECKING
            discovering -> catalogSummary?.let { "${WorkStatus.FINDING} · ${WorkStatus.count(it.count)}" } ?: WorkStatus.FINDING + "…"
            else -> work.headline.substringBefore('\n')
        }
        if (status.text.toString() != headline) status.text = headline
        val detail = work.detail.ifBlank { work.headline.substringAfter('\n', "") }
        if (statusDetail.text.toString() != detail) statusDetail.text = detail
        statusDetail.visibility = if (detail.isBlank()) View.GONE else View.VISIBLE
        status.maxLines = 1 // one line always; the Activity sheet (tap) has the full text
        status.setTextColor(if (hasStoppable) UiKit.INK else UiKit.MUTED)
        status.setTypeface(null, if (hasStoppable) Typeface.BOLD else Typeface.NORMAL)
        val percent = work.percent
        if (percent != null) statusProgress.progress = percent
        statusSpinner.visibility = if (hasStoppable && percent == null) View.VISIBLE else View.GONE
        val showAi = activeState?.ai == true || (!hasStoppable && statusUsesAi && work.headline == statusMessage)
        statusIcon.visibility = if (showAi && line.isNotBlank()) View.VISIBLE else View.GONE
        // The Search inside files page shows indexing progress and its own Pause in its header;
        // repeating both in the strip above it read as two separate jobs.
        val indexOnly = !driveRunning && !searching && !contentSearching && !analyzing &&
            ((activeLane == TaskLane.INDEX && activeState?.deviceSearch == true) || (activeState == null && automaticIndexJob != null))
        updateGroupsLive()
        val indexPageShowsIt = page == "Index" && (indexOnly || offerResume)
        if (indexPageShowsIt && ::content.isInitialized) {
            content.findViewWithTag<TextView>(IndexUi.PROGRESS_TAG)?.text = work.text
        }
        val stripVis = if (!indexPageShowsIt && (line.isNotBlank() || hasStoppable)) View.VISIBLE else View.GONE
        statusProgress.visibility = if (!indexPageShowsIt && hasStoppable && percent != null) View.VISIBLE else View.GONE
        statusStrip.visibility = stripVis
        statusDivider.visibility = stripVis
        updateActivitySheet?.invoke()
        refreshClaude()
    }

    internal var claudeTaskStartedAt: Long? = null

    private fun pauseFinding() {
        if (!analyzing) return
        censusGeneration++
        censusJob?.cancel(true)
        analyzing = false
        findingPaused = true
        setStatus("Paused finding your files")
        if (page == "Home") refreshHome() else if (page == "Index") render(false)
    }

    private fun resumeFinding() {
        if (!findingPaused || analyzing) return
        if (statusMessage.startsWith("Paused finding")) setStatus("")
        val mode = findingModePending
        findingPaused = false
        scan(mode)
    }

    private data class ActivityJob(
        val title: String,
        val detail: String,
        val actionLabel: String?,
        val action: (() -> Unit)?
    )

    private fun activityJobs(): List<ActivityJob> {
        val findingDetail = when {
            analyzing && checkingChanges -> "Checking for changes" + (catalogSummary?.let {
                if (it.pending > 0) " · " + WorkStatus.count(it.pending) + " folders left" else " · " + WorkStatus.count(it.count) + " files saved"
            } ?: "")
            analyzing -> catalogSummary?.let { summary ->
                WorkStatus.count(summary.count) + " files listed · " + WorkStatus.count(summary.pending) + " folders pending"
            } ?: "Checking names, sizes and dates"
            findingPaused -> "Paused finding your files"
            else -> catalogSummary?.let { summary ->
                WorkStatus.count(summary.count) + " files found" +
                    (if (summary.skipped > 0) " · ${summary.skipped} skipped" else "")
            } ?: "Waiting for file access"
        }
        val findingLabel = when {
            analyzing -> "Pause"
            findingPaused -> "Resume"
            else -> null
        }
        val findingAction: (() -> Unit)? = when {
            analyzing -> { { pauseFinding() } }
            findingPaused -> { { resumeFinding() } }
            else -> null
        }
        val indexing = (laneBusy(TaskLane.INDEX) && laneState(TaskLane.INDEX).deviceSearch) || automaticIndexJob != null
        val indexPaused = !indexing && (automaticIndexPaused || indexPauseReason != null)
        val searchable = indexOverview?.indexedFiles
        val indexDetail = when {
            indexing -> {
                val raw = automaticIndexProgress.ifBlank { laneState(TaskLane.INDEX).message }
                WorkStatus.activityDetail(raw)
            }
            indexPaused -> "Paused" + (indexPauseReason?.let { " · $it" } ?: "")
            findingPaused && !catalogComplete() -> "Waiting for file discovery to resume"
            analyzing && !catalogComplete() -> "Starts automatically after the file scan"
            automaticIndexNeeded -> "Queued · starts when the app is free"
            indexOverviewError != null -> "Search details unavailable"
            searchable != null -> "${WorkStatus.count(searchable.toLong())} files with searchable text"
            else -> "No results reported yet"
        }
        val indexLabel = when {
            indexing -> "Pause"
            indexPaused && !analyzing && !findingPaused && !laneBusy(TaskLane.INDEX) -> "Resume"
            else -> null
        }
        val indexAction: (() -> Unit)? = when {
            indexing -> { { pauseDeviceIndexing() } }
            indexPaused -> { { indexPauseReason = null; indexBatch() } }
            else -> null
        }
        return listOfNotNull(
            activeTaskJob(),
            ActivityJob("Finding your files", findingDetail, findingLabel, findingAction),
            ActivityJob("Making files searchable", indexDetail, indexLabel, indexAction),
            // The strip shows one line; an idle message (an error, a notice) is readable in full here.
            statusMessage.takeIf { it.isNotBlank() && it != lastResult?.first }?.let { ActivityJob("Message", it, null, null) },
            lastResult?.let { (text, at) ->
                ActivityJob("Last result", text + " · " + android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(at)), null, null)
            }
        )
    }

    /** The task the status strip is showing (e.g. Claude refining a plan), so tapping the strip shows it first. */
    private fun activeTaskJob(): ActivityJob? {
        val lane = prioritizedActiveLane() ?: return null
        val state = laneState(lane)
        if (lane == TaskLane.INDEX && state.deviceSearch) return null // has its own row below
        val title = when {
            state.ai -> "Claude (paid)"
            lane == TaskLane.MUTATION -> "Changing files"
            else -> "Working on this phone"
        }
        val detail = state.message.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "Working…"
        return ActivityJob(title, detail, "Stop") { stopWork() }
    }

    private fun showActivitySheet(snapshot: Boolean = false): AlertDialog {
        val sheet = UiKit.vertical(this).apply { setPadding(dp(16), dp(4), dp(16), dp(8)) }
        val paidRunning = prioritizedActiveLane()?.let { laneState(it).ai } == true
        sheet.addView(
            if (paidRunning) UiKit.label(this, "Claude is paid · the rest runs on this phone for free", UiKit.TEXT_BODY, UiKit.ACCENT, bold = true)
            else UiKit.label(this, "On device · Free", UiKit.TEXT_BODY, UiKit.SUCCESS, bold = true)
        )
        val rows = UiKit.vertical(this)
        sheet.addView(rows)
        sheet.addView(UiKit.label(this, WorkStatus.ACTIVITY_FOOTNOTE, UiKit.TEXT_META, UiKit.MUTED).apply {
            setPadding(0, dp(8), 0, 0)
        })
        var dialog: AlertDialog? = null
        var previous = emptyList<Pair<String, String?>>()
        val update: () -> Unit = {
            val jobs = activityJobs()
            val actions = jobs.map { it.title to it.actionLabel }
            if (actions != previous) {
                previous = actions
                rows.removeAllViews()
                jobs.forEach { job -> rows.addView(activityJobRow(job) { dialog?.dismiss() }) }
            } else {
                jobs.forEach { job ->
                    rows.findViewWithTag<TextView>(job.title)?.let { if (it.text != job.detail) it.text = job.detail }
                }
            }
        }
        update()
        val built = UiKit.dialogBuilder(this)
            .setTitle("Activity")
            .setNeutralButton("Search details") { _, _ -> switch("Index") }
            .setView(ScrollView(this).apply { addView(sheet) })
            .setPositiveButton("Close", null)
            .create()
        dialog = built
        if (snapshot) {
            // Drawn off-screen for the "every screen" set: never shown, never live-updated.
            built.create()
            return UiKit.styleDialog(this, built, track = false)
        }
        updateActivitySheet = update
        built.setOnDismissListener { if (updateActivitySheet === update) updateActivitySheet = null }
        built.show()
        return UiKit.styleDialog(this, built)
    }

    private fun activityJobRow(job: ActivityJob, onDone: () -> Unit): LinearLayout {
        val row = UiKit.horizontal(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(UiKit.CONTROL)
            setPadding(0, dp(8), 0, dp(8))
        }
        val text = UiKit.vertical(this)
        text.addView(UiKit.label(this, job.title, UiKit.TEXT_BODY, UiKit.INK, bold = true))
        text.addView(UiKit.label(this, job.detail, UiKit.TEXT_META, UiKit.MUTED).apply { tag = job.title; maxLines = 6 })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        if (job.actionLabel != null && job.action != null) {
            row.addView(
                UiKit.button(this, job.actionLabel, primary = false, raised = true) {
                    job.action.invoke()
                    onDone()
                },
                LinearLayout.LayoutParams(-2, dp(UiKit.CONTROL)).apply { marginStart = dp(8) }
            )
        }
        return row
    }

    internal fun invalidateBrowse() {
        browseGeneration++
        browseJob?.cancel(true)
        listingPath = null
        listing = null
        loadingPath = null
        listingError = null
        browseFolders = emptyMap()
    }

    private fun refreshLiveDriveBanner() {
        if (!::liveDriveBanner.isInitialized) return
        liveDriveBanner.bind(driveTransferState, visibleOnCurrentPage = page != "Drive")
    }

    private fun openSearchField() {
        searchOpen = true
        searchOpenPage = page
        searchBar.visibility = View.VISIBLE
        searchToggle.visibility = View.GONE
        query.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.showSoftInput(query, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    /**
     * [snapshot]: drawing a screen for the "every screen" set (see [captureSetStep]). It leaves scroll
     * positions, the crash-report screen and screen-picture timing alone; everything else is as usual.
     */
    internal fun render(resetScroll: Boolean = true, snapshot: Boolean = false) {
        if (!snapshot) {
            scheduleScreenPicture()
            CrashReport.operation = page + if (page == "Search") " / ${searchSort.name}" else ""
        }
        title.text = openedGroup?.name ?: when (page) {
            "Files" -> "Files"
            "Search" -> "Search"
            "Groups" -> "Claude groups"
            "Largest" -> "Largest files"
            "Copies" -> "Duplicate files"
            "Cleanup" -> "Cleanup"
            "Drive" -> "Transfers"
            "Index" -> "Search inside files"
            "Goals" -> "Goal planner"
            else -> "Storage"
        }
        // List pages that already filter one set of files give that room to the list instead.
        val pageHasSearch = openedGroup == null && page !in setOf("Drive", "Index", "Goals", "Largest", "Copies", "Cleanup")
        if (searchOpenPage != page) { searchOpen = false; searchOpenPage = page }
        // Typed words belong to the page they were typed on. Leaving it clears the box, so an old search
        // word doesn't sit on Storage or become what Claude groups organizes.
        // Drawing other pages for the "every screen" set is not leaving this one.
        if (!snapshot) {
            if (renderedPage != null && renderedPage != page && page != "Search" && query.text.isNotEmpty()) {
                query.text.clear()
                draftQuery = ""
            }
            renderedPage = page
        }
        val inlineSearch = UiKit.headerFitsSearch(this)
        val showField = pageHasSearch && (inlineSearch || searchOpen || page == "Search" || query.text.isNotEmpty())
        searchBar.visibility = if (showField) View.VISIBLE else View.GONE
        searchToggle.visibility = if (pageHasSearch && !showField) View.VISIBLE else View.GONE
        query.hint = when {
            page == "Files" && folder.isNotEmpty() -> "Search ${folder.substringAfterLast('/')}"
            page == "Groups" -> "Describe files to organize"
            else -> "Search all files"
        }
        tabs.forEach { (name, b) ->
            val active = when (name) {
                "Files" -> page in setOf("Files", "Search")
                "Drive" -> page == "Drive"
                else -> page !in setOf("Files", "Search", "Drive")
            }
            val indicator = if (active) android.graphics.drawable.LayerDrawable(
                arrayOf(android.graphics.drawable.ColorDrawable(UiKit.ACCENT))
            ).apply {
                setLayerHeight(0, dp(2))
                setLayerGravity(0, Gravity.TOP)
            } else null
            b.background = RippleDrawable(
                ColorStateList.valueOf(0x24ffffff), indicator, UiKit.round(this, Color.WHITE, 0)
            )
            b.setTextColor(if (active) UiKit.ACCENT else UiKit.MUTED)
            b.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            b.isSelected = active
        }
        updateSelectionBar()
        refreshLiveDriveBanner()
        refreshWork()

        val showList = openedGroup != null || page in setOf("Files", "Search", "Largest")
        if (!resetScroll && !snapshot) {
            if (!showList && pendingScrollY == 0 && scroll.scrollY > 0) {
                pendingScrollY = scroll.scrollY
            } else if (showList && pendingListFirst < 0 && listEntries.isNotEmpty()) {
                captureListScroll()
            }
        }
        scroll.visibility = if (showList) View.GONE else View.VISIBLE
        listPanel.visibility = if (showList) View.VISIBLE else View.GONE
        // Two columns only on tablet widths; the Fold inner screen gets one column of table rows.
        val wideList = showList && !gridMode && twoColumnList()
        fileList.visibility = if (gridMode || wideList) View.GONE else View.VISIBLE
        fileGrid.visibility = if (gridMode) View.VISIBLE else View.GONE
        if (::fileColumns.isInitialized) fileColumns.visibility = if (wideList) View.VISIBLE else View.GONE
        backButton.visibility = if (openedGroup != null || page !in setOf("Home", "Files") || (folder.isNotEmpty() && page == "Files")) View.VISIBLE else View.GONE
        if (::overflowButton.isInitialized) {
            overflowButton.visibility = if (page == "Files" && openedGroup == null) View.VISIBLE else View.GONE
        }

        listFooterBar.removeAllViews()
        listFooterBar.visibility = View.GONE
        content = if (showList) listControls else normalContent
        listEntries = emptyList()
        liveDriveCard = null
        homeLive = null
        content.removeAllViews()

        if (!granted() && page != "Home") {
            content.addView(
                UiKit.emptyCard(
                    this,
                    R.drawable.ic_storage_outline,
                    "File access required",
                    "Allow all-files access in Android Settings to view and manage your files.",
                    ctaLabel = "Allow file access",
                    onCta = { allowed() }
                )
            )
        } else if (openedGroup != null) {
            groupsPage()
        } else {
            when (page) {
                "Files" -> browse()
                "Search" -> searchPage()
                "Groups" -> groupsPage()
                "Largest" -> largestPage()
                "Copies" -> copiesPage()
                "Cleanup" -> cleanupPage()
                "Drive" -> drivePage()
                "Index" -> indexPage()
                "Goals" -> goalsPage()
                else -> home()
            }
        }
        publishFileEntries()

        if (snapshot) return
        if (resetScroll) {
            pendingListFirst = -1
            pendingScrollY = 0
            if (showList) activeFileView().setSelection(0) else scroll.post { scroll.scrollTo(0, 0) }
        } else if (showList && pendingListFirst >= 0 && listEntries.isNotEmpty()) {
            val first = pendingListFirst
            val offset = pendingListOffset
            val active = activeFileView()
            val position = first.coerceIn(0, listEntries.lastIndex)
            fun restoreSelection() {
                if (listEntries.isNotEmpty() && active === activeFileView()) {
                    if (active is ListView) active.setSelectionFromTop(position, offset) else active.setSelection(position)
                }
            }
            // Apply before any later rebuild can recapture the old top row.
            restoreSelection()
            pendingListFirst = -1
            active.post { restoreSelection() }
        } else if (!showList && pendingScrollY > 0) {
            val y = pendingScrollY
            scroll.post {
                val child = scroll.getChildAt(0)
                if (child != null) {
                    val maxScroll = (child.height - scroll.height).coerceAtLeast(0)
                    pendingScrollY = 0
                    if (maxScroll > 0) scroll.scrollTo(0, y.coerceAtMost(maxScroll))
                }
            }
        }
    }

    internal fun row(vararg actions: Pair<String, () -> Unit>, primary: Boolean = false) {
        val bar = UiKit.horizontal(this)
        actions.forEachIndexed { i, (name, action) ->
            val b = UiKit.button(this, name, primary = primary && i == 0, action = action)
            bar.addView(
                b,
                LinearLayout.LayoutParams(0, dp(UiKit.CONTROL), 1f).apply { if (i > 0) marginStart = dp(8) }
            )
        }
        content.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }

    internal fun card(): LinearLayout = UiKit.card(this).also {
        content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    /** Returns the description line, if there is one, so a page can update it in place. */
    internal fun section(name: String, description: String? = null, target: LinearLayout = content): TextView? {
        target.addView(UiKit.label(this, name, 14.5f, UiKit.INK, bold = true).apply {
            setPadding(dp(2), dp(8), 0, dp(4))
        })
        if (description.isNullOrBlank()) return null
        val line = UiKit.label(this, description, 12f, UiKit.MUTED).apply {
            setPadding(dp(2), 0, 0, dp(8))
        }
        target.addView(line)
        return line
    }

    /** What Storage shows that the file scan and text search change, kept so their updates change these views instead of the page. */
    internal class HomeLive(
        val wide: Boolean,
        val indexPaused: Boolean,
        val space: HomeSpace?,
        val folderDescription: TextView?,
        val foldersCard: LinearLayout,
        val foundLabel: TextView,
        val rescan: Button,
        val largestValue: TextView?,
        val searchValue: TextView?
    ) {
        val folderRows = ArrayList<FolderRowHolder>()
        var placeholder: View? = null
        /** 0: folder rows, 1: "Calculating folder sizes…", 2: "No folders found yet." */
        var placeholderKind = -1
    }

    /** The free-space headline, its percent, the used / total line and the meter. */
    internal class HomeSpace(val free: TextView, val percent: TextView, val usedTotal: TextView, val bar: ProgressBar)

    internal val shortDateFormat = java.text.SimpleDateFormat("MMM d, yyyy", Locale.US)

    internal class FolderRowHolder(
        val outer: LinearLayout,
        val row: LinearLayout,
        val checkbox: CheckBox,
        val nameLabel: TextView,
        val countLabel: TextView,
        val sizeLabel: TextView,
        val meter: ProgressBar,
        val divider: View,
        val table: Boolean
    )

    internal class FileRowHolder(
        val outer: LinearLayout,
        val row: LinearLayout,
        val checkbox: CheckBox,
        val iconBadge: ImageView,
        val nameLabel: TextView,
        val pathLabel: TextView,
        val sizeLabel: TextView,
        val typeTag: TextView,
        val matchHeader: TextView,
        val matchBody: TextView,
        val divider: View,
        val table: Boolean
    )

    internal class GridTileHolder(
        val tile: LinearLayout,
        val typeLabel: TextView,
        val checkbox: CheckBox,
        val iconView: ImageView,
        val nameLabel: TextView,
        val sizeLabel: TextView,
        val subLabel: TextView,
        val matchLabel: TextView
    )

    /** Name medium weight, like a desktop file list; bold everywhere read as a toy. */
    internal val rowNameFace: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }

    internal fun counted(n: Long, singular: String): String {
        val word = if (n == 1L) singular else "${singular}s"
        return "${WorkStatus.count(n)} $word"
    }

    internal fun counted(n: Int, singular: String): String = counted(n.toLong(), singular)

    internal fun refreshCatalogView() {
        if (!granted()) {
            loadingMoreCatalog = false
            return
        }
        val count = maxOf(160, limit + 80)
        // Only the load "Show more" asked for scrolls to its new rows, not one already on its way.
        val reveal = revealAfterMore
        revealAfterMore = null
        catalogWorker.submit {
            try {
                val summary = files.summary()
                val largest = files.largest(count)
                val folders = files.folderTotals("")
                ui {
                    loadingMoreCatalog = false
                    if (granted()) {
                        catalogSummary = summary
                        largestItems = largest
                        homeFolders = folders
                        val revealAt = if (reveal != null) newLargestRowsTop(reveal, largest) else -1
                        if (revealAt >= 0) {
                            pendingListFirst = revealAt
                            pendingListOffset = 0
                        }
                        if (page == "Home") refreshHome() else if (page == "Largest") render(false)
                        if (revealAt >= 0) scrollListAfterLayout(revealAt)
                    }
                }
            } catch (e: Exception) {
                ui { loadingMoreCatalog = false }
                update("Could not read file catalog: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /**
     * How a file scan starts. Launch only checks for changes: listing all ~18k folders of a big phone again
     * on every open took many minutes, started over each time the app was reopened, and held text search
     * back the whole time.
     */
    internal enum class ScanMode {
        /** List only folders already queued: an interrupted scan, or folders the app itself changed. */
        CONTINUE,
        /** Queue only folders that changed since the saved list was made, then list those. */
        CHECK,
        /** List every folder again (Rescan storage). */
        FULL
    }

    /** A complete file list has been saved once, so text search can work from it while a scan runs. */
    private fun catalogComplete(): Boolean = (catalogSummary?.completedAt ?: 0L) > 0L

    internal fun scan(mode: ScanMode) {
        if (!allowed()) return
        if (analyzing) return
        // Text search keeps going: it reads each file as it is on disk now, and a scan that adds files
        // queues another pass when this one ends. Stopping it here restarted it from the beginning.
        findingPaused = false
        findingModePending = mode
        checkingChanges = mode == ScanMode.CHECK
        analyzing = true
        val generation = ++censusGeneration
        if (statusMessage.startsWith("Paused finding")) statusMessage = ""
        refreshWork()
        if (page == "Index") render(false)
        else if (page == "Home" && homeLive != null) refreshHome()
        censusJob = censusWorker.submit {
            var lastPublish = 0L
            val scanStarted = System.nanoTime()
            android.util.Log.i("FmScan", "start mode=$mode")
            fun publish(force: Boolean = false): FileCatalog.Summary? {
                val now = System.nanoTime()
                if (!force && now - lastPublish < 1_500_000_000L) return null
                lastPublish = now
                val summary = files.summary()
                android.util.Log.i("FmScan", "progress ms=${(now - scanStarted) / 1_000_000} files=${summary.count} pending=${summary.pending}")
                val visible = page
                val largest = if (force || visible == "Home" || visible == "Largest") files.largest(160) else null
                val folders = if (force || visible == "Home") files.folderTotals("") else null
                val visibleFolder = if (page == "Files") folder else null
                val visibleTotals = visibleFolder?.let { p ->
                    files.folderTotals(p, includeCompletedZero = true).associateBy { it.path }
                }
                ui {
                    if (generation == censusGeneration && granted()) {
                        val summaryChanged = catalogSummary != summary
                        val foldersChanged = folders != null && homeFolders != folders
                        val largestChanged = largest != null && limit <= 160 && largestItems != largest
                        catalogSummary = summary
                        if (folders != null) homeFolders = folders
                        if (largest != null && limit <= 160) largestItems = largest
                        refreshWork()
                        if (page == "Home" && (summaryChanged || foldersChanged || largestChanged)) refreshHome()
                        else if (page == "Largest" && (summaryChanged || largestChanged)) render(false)
                        else if (page == "Files" && visibleFolder == folder && listingPath == folder && visibleTotals != null && visibleTotals != browseFolders) {
                            browseFolders = visibleTotals
                            render(false)
                        }
                    }
                }
                return summary
            }
            // Counts and folder sizes are read on their own thread: on the census thread these whole-catalog
            // queries paused the scan every 1.5 s. One at a time; a refresh still running is not doubled.
            var pendingPublish: java.util.concurrent.Future<*>? = null
            fun publishSoon() {
                if (pendingPublish?.isDone == false) return
                pendingPublish = try { scanPublishWorker.submit { publish() } } catch (_: java.util.concurrent.RejectedExecutionException) { null }
            }
            try {
                beforeCensusWorkForTest?.invoke()
                val first = publish(true)
                var byTurn = 0L
                when (mode) {
                    ScanMode.FULL -> files.requestRefresh()
                    ScanMode.CHECK -> {
                        val check = files.checkForChanges()
                        byTurn = check.relisted.toLong()
                        android.util.Log.i("FmScan", "check ms=${check.ms} folders=${check.folders} changed=${check.changedFolders} edited=${check.editedFiles} relisted=${check.relisted} media=${check.mediaReported}")
                    }
                    ScanMode.CONTINUE -> {}
                }
                findingModePending = ScanMode.CONTINUE
                val queued = files.pending(Recovery.SearchScope())
                // With a saved list, text search needn't wait for a long listing (an update's one-time
                // re-check, a full rescan). A short one (changes plus the folders whose turn came) ends in
                // seconds, so it starts after that instead of making two passes.
                if (queued - byTurn >= EARLY_INDEX_FOLDERS && (first?.completedAt ?: 0L) > 0L) {
                    ui { if (generation == censusGeneration) requestAutomaticIndex() }
                }
                if (queued > 0) {
                    ui { if (generation == censusGeneration) refreshWork() }
                    files.populate({}, { publishSoon() })
                    files.lastWalk?.let { w ->
                        android.util.Log.i("FmScan", "walk ms=${w.ms} folders=${w.folders} readMs=${w.readMs} saveMs=${w.saveMs}")
                    }
                }
                checkingChanges = false
                // The last counts must land after any still on their way.
                try { pendingPublish?.get() } catch (_: java.util.concurrent.ExecutionException) {} catch (_: java.util.concurrent.CancellationException) {}
                val final = checkNotNull(publish(true))
                android.util.Log.i("FmScan", "done ms=${(System.nanoTime() - scanStarted) / 1_000_000} files=${final.count} pending=${final.pending} skipped=${final.skipped}")
                ui {
                    if (generation == censusGeneration && granted()) {
                        catalogSummary = final
                        analyzing = false
                        refreshWork()
                        if (page == "Largest" && limit > 160) refreshCatalogView()
                        if (final.pending > 0) scan(ScanMode.CONTINUE)
                        else {
                            requestAutomaticIndex()
                            if (page == "Home") refreshHome()
                            else if (page == "Largest" || (page == "Index" && automaticIndexJob == null)) render(false)
                        }
                    }
                }
            } catch (e: Exception) {
                ui {
                    if (generation == censusGeneration) {
                        analyzing = false
                        checkingChanges = false
                        findingPaused = true
                        setStatus("Paused finding your files: ${e.message ?: e.javaClass.simpleName}")
                        if (page in setOf("Home", "Largest", "Index")) render(false)
                    }
                }
            }
        }
    }

    private fun cancelAutomaticIndex() {
        automaticIndexGeneration++
        automaticIndexJob?.cancel(true)
        automaticIndexJob = null
        automaticIndexProgress = ""
        refreshWork()
    }

    /** Run only while the app is usable and idle; interactive index work preempts the index worker without blocking file actions or goal planning. */
    private fun scheduleAutomaticIndex() {
        if (!automaticIndexNeeded || automaticIndexPaused || automaticIndexJob != null ||
            ((analyzing || findingPaused) && !catalogComplete()) ||
            anyLaneBusy() || !inForeground || !granted() || isFinishing || isDestroyed) return
        indexPauseReason = null
        val generation = ++automaticIndexGeneration
        val requestSeqAtStart = automaticIndexRequestSeq
        val prepareModel = !automaticIndexModelAttempted && automaticIndexDownloadModelForTest
        automaticIndexProgress = ""
        automaticIndexJob = indexWorker.submit {
            if (generation != automaticIndexGeneration) return@submit
            val updates = WorkStatus.ProgressGate()
            try {
                if (automaticIndexPaused || Thread.currentThread().isInterrupted) throw InterruptedException()
                val startRevision = files.revision()
                val snapshot = files.snapshot()
                val batch = if (snapshot.items.isEmpty()) null else
                    // A single incremental pass avoids repeatedly walking the whole catalog.
                    // Each file is committed independently; interactive work cancels this Future.
                    index.scanSharedBatch(snapshot, Int.MAX_VALUE, prepareModel, automaticModel = true) { message ->
                        if (updates.accept(message)) {
                            ui {
                                if (generation == automaticIndexGeneration) {
                                    automaticIndexProgress = message
                                    refreshWork()
                                }
                            }
                        }
                    }
                val ov = StorageToolkit.readSharedIndexOverview(index, storageRoot())
                val catalogAdvanced = files.revision() != startRevision
                ui {
                    if (generation == automaticIndexGeneration) {
                        automaticIndexJob = null
                        automaticIndexModelAttempted = true
                        automaticIndexNeeded = (batch?.hasMore == true) ||
                            automaticIndexRequestSeq != requestSeqAtStart ||
                            catalogAdvanced
                        automaticIndexProgress = ""
                        indexOverview = ov
                        indexOverviewError = null
                        val autoRep = batch?.report.orEmpty()
                        if (autoRep.isNotBlank() && !autoRep.startsWith("Processed 0 · reused 0 · removed 0")) {
                            deviceIndexReport = autoRep
                        }
                        // An empty file list means nothing was checked yet, so claim nothing.
                        if (batch != null || automaticIndexNeeded) {
                            setStatus(WorkStatus.finished(automaticIndexNeeded, ov.indexedFiles))
                        }
                        if (page == "Home") refreshHome() else if (page == "Index") render(false)
                        scheduleAutomaticIndex()
                    }
                }
            } catch (_: InterruptedException) {
                // Explicit cancellation invalidates the generation. Unexpected interruption
                // must also clear the running indicator, without discarding committed entries.
                ui {
                    if (generation == automaticIndexGeneration) {
                        automaticIndexJob = null
                        automaticIndexProgress = ""
                        setAutomaticIndexPaused(true)
                        setStatus(WorkStatus.PAUSED)
                        if (page == "Home") refreshHome() else if (page == "Index") render(false)
                    }
                }
            } catch (e: Throwable) {
                // Errors too (a native library that fails to load, out of memory): anything that
                // escapes here would otherwise leave "Making files searchable" showing forever.
                ui {
                    if (generation == automaticIndexGeneration) {
                        automaticIndexJob = null
                        automaticIndexNeeded = false
                        automaticIndexProgress = ""
                        // An Error's message is a stack-level detail (e.g. a missing native method); keep it out of the UI.
                        indexPauseReason = WorkStatus.pauseReason(e)
                        setStatus(WorkStatus.PAUSED)
                        if (page == "Home") refreshHome() else if (page == "Index") render(false)
                    }
                }
            }
        }
        refreshWork()
        if (page == "Index") render(false)
        else if (page == "Home" && homeLive != null) refreshHome()
    }

    private fun refreshIndexOverview() {
        if (!granted() || indexOverviewLoading) return
        indexOverviewLoading = true
        indexOverviewError = null
        // Read through the search worker's independent Index instance, not the active writer.
        contentSearchWorker.submit {
            try {
                val ov = StorageToolkit.readSharedIndexOverview(searchIndex, storageRoot())
                ui {
                    indexOverview = ov
                    indexOverviewLoading = false
                    indexOverviewError = null
                    if (page == "Home") refreshHome() else if (page == "Index") render(false)
                }
            } catch (e: Exception) {
                ui {
                    indexOverviewLoading = false
                    indexOverviewError = e.message?.takeIf { it.isNotBlank() } ?: "Could not load search index"
                    if (page == "Index") render(false)
                }
            }
        }
    }

    /** Single unified on-device indexer: resumes incremental indexing across device storage without spawning duplicate follow-up jobs. */
    private fun indexBatch(scopeFolder: String? = null) {
        if (laneBusy(TaskLane.INDEX) || !allowed()) return
        setAutomaticIndexPaused(false)
        indexPauseReason = null
        cancelAutomaticIndex()
        val requestSeqAtStart = automaticIndexRequestSeq
        val suffix = if (scopeFolder.isNullOrEmpty()) "" else " (/$scopeFolder)"
        runLaneTaskWithNext(TaskLane.INDEX, "${WorkStatus.SEARCHABLE}$suffix…", deviceSearch = true) { progress ->
            val startRevision = files.revision()
            val full = files.snapshot()
            duringIndexBatchHookForTest?.let { hook ->
                duringIndexBatchHookForTest = null
                hook()
            }
            require(full.items.isNotEmpty()) { "Wait for folder scan to finish first" }
            val targetSnapshot = if (scopeFolder.isNullOrEmpty()) full else {
                val scope = Recovery.SearchScope(scopeFolder, true)
                val subset = full.items.filter { scope.includes(it.path) }
                require(subset.isNotEmpty()) { "No scanned files in /$scopeFolder yet" }
                full.copy(items = subset)
            }
            // Same time-limited, interruptible model setup as the automatic pass: a slow download
            // must never hold the pass (or its Pause button) hostage.
            val updates = WorkStatus.ProgressGate()
            val batch = index.scanSharedBatch(targetSnapshot, Int.MAX_VALUE, prepareModel = true, automaticModel = true) { message ->
                if (updates.accept(message)) progress(message)
            }
            val ov = StorageToolkit.readSharedIndexOverview(index, storageRoot())
            val catalogAdvanced = files.revision() != startRevision
            return@runLaneTaskWithNext {
                automaticIndexModelAttempted = true
                if (scopeFolder.isNullOrEmpty()) {
                    automaticIndexNeeded = batch.hasMore ||
                        automaticIndexRequestSeq != requestSeqAtStart ||
                        catalogAdvanced
                }
                indexOverview = ov
                indexOverviewError = null
                deviceIndexReport = batch.report
                setStatus(WorkStatus.finished(automaticIndexNeeded, ov.indexedFiles))
            }
        }
    }

    private fun indexPage() {
        val indexBusy = isIndexingActive()
        val externalBusy = laneBusy(TaskLane.INDEX) && !laneState(TaskLane.INDEX).deviceSearch
        val activeMsg = laneState(TaskLane.INDEX).message.takeIf { laneBusy(TaskLane.INDEX) && it.isNotBlank() }
            ?: automaticIndexProgress
        IndexUi.renderIndexPage(
            activity = this,
            parent = content,
            overview = indexOverview,
            overviewLoading = indexOverviewLoading,
            overviewError = indexOverviewError,
            busy = indexBusy,
            latestReport = deviceIndexReport,
            externalReport = safIndexReport,
            showIssues = showIndexIssues,
            safTreeUri = safTreeUri,
            safHits = safHits,
            safSearchPerformed = safSearchPerformed,
            onRefreshOverview = { refreshIndexOverview() },
            onIndexDeviceFiles = { indexBatch() },
            onToggleIssues = { showIndexIssues = !showIndexIssues; render(false) },
            onChooseExternalFolder = {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    ),
                    975
                )
            },
            onIndexExternalFolder = { tree, fullRescan ->
                if (!isIndexingActive()) {
                    runLaneTaskWithNext(TaskLane.INDEX, if (fullRescan) "Rescanning external folder…" else "Indexing external folder…") { progress ->
                        val rep = index.scan(tree, fullRescan) { progress(it) }
                        return@runLaneTaskWithNext {
                            safIndexReport = rep
                            setStatus("External folder indexed")
                        }
                    }
                }
            },
            onSearchExternalFolder = { tree ->
                if (!laneBusy(TaskLane.INDEX)) {
                    IndexUi.showExternalSearchDialog(this, query.text.toString().trim()) { term, semantic ->
                        cancelAutomaticIndex()
                        runLaneTaskWithNext(TaskLane.INDEX, "Searching attached folder…") { _ ->
                            val hits = index.search(tree, term, semantic)
                            return@runLaneTaskWithNext {
                                if (safTreeUri == tree) {
                                    safHits = hits
                                    safSearchPerformed = true
                                }
                            }
                        }
                    }
                }
            },
            onCompareExternalModes = { tree ->
                if (!laneBusy(TaskLane.INDEX)) {
                    IndexUi.showCompareModesDialog(this, query.text.toString().trim()) { qText, pText ->
                        cancelAutomaticIndex()
                        runLaneTaskWithNext(TaskLane.INDEX, "Comparing search modes…") { _ ->
                            val trials = index.compare(tree, qText, pText)
                            val summary = trials.joinToString("\n") { t ->
                                "${t.mode}: ${t.millis} ms · " + (t.rank?.let { "rank #$it" } ?: "not in top 20")
                            }
                            return@runLaneTaskWithNext {
                                safIndexReport = "Comparison for '$qText' → $pText\n$summary"
                            }
                        }
                    }
                }
            },
            onOpenExternalHit = { tree, hit ->
                IndexUi.openExternalDocument(this, tree, hit) { err -> setStatus(err) }
            },
            paused = automaticIndexPaused || indexPauseReason != null,
            activeProgress = activeMsg,
            externalBusy = externalBusy,
            discovering = analyzing,
            discoveryPaused = findingPaused,
            onResumeDiscovery = { resumeFinding() },
            onPauseIndexing = { pauseDeviceIndexing() }
        )
    }

    // -------------------------------------------------------------------------
    // Google Drive v3 REST API (sole Google Drive transfer mechanism)
    // -------------------------------------------------------------------------

    private fun driveAuthRequest() = com.google.android.gms.auth.api.identity.AuthorizationRequest.builder()
        .setRequestedScopes(listOf(com.google.android.gms.common.api.Scope(DriveOffload.SCOPE)))
        .build()

    private fun describeAuthFailure(error: Exception): String {
        val api = error as? com.google.android.gms.common.api.ApiException
        return when (api?.statusCode) {
            com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR ->
                "Google Drive sign-in needs app OAuth registration in Google Cloud Console."
            com.google.android.gms.common.api.CommonStatusCodes.NETWORK_ERROR ->
                "Could not connect to Google Drive. Check your internet connection."
            com.google.android.gms.common.api.CommonStatusCodes.SIGN_IN_REQUIRED ->
                "Sign in to a Google account on this device first."
            com.google.android.gms.common.api.CommonStatusCodes.CANCELED ->
                "Google Drive sign-in cancelled."
            com.google.android.gms.common.api.CommonStatusCodes.SERVICE_DISABLED,
            com.google.android.gms.common.api.CommonStatusCodes.SERVICE_VERSION_UPDATE_REQUIRED ->
                "Google Play Services needs to be enabled or updated."
            else -> "Could not connect to Google Drive. Try again."
        }
    }

    private fun handleDriveError(e: Exception) {
        val plain = e.message ?: "Could not complete Google Drive request."
        setStatus(plain)
        val de = e as? DriveOffload.DriveException
        val api = e as? com.google.android.gms.common.api.ApiException
        val sha1 = StorageToolkit.apkSigningSha1(this)
        if (de != null && (de.isApiNotEnabled || de.kind == DriveOffload.ErrorKind.PERMISSION_DENIED)) {
            val headline = if (de.isApiNotEnabled) "Google Drive API needs to be enabled" else "Google Drive declined access"
            val tech = buildString {
                if (de.technicalDetail.isNotBlank()) append(de.technicalDetail).append('\n')
                append("Package: ").append(packageName)
                if (sha1 != null) append("\nSigning SHA-1: ").append(sha1)
            }
            DriveFlowUi.showDriveSetupErrorDialog(
                activity = this,
                headline = headline,
                plainMessage = plain,
                technicalDetails = tech,
                activationUrl = de.activationUrl ?: "https://console.cloud.google.com/apis/library/drive.googleapis.com"
            )
        } else if (api?.statusCode == com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR) {
            val tech = buildString {
                append("Google Play Services status: DEVELOPER_ERROR (${api.statusCode})\n")
                append("Package: ").append(packageName)
                if (sha1 != null) append("\nSigning SHA-1: ").append(sha1)
            }
            DriveFlowUi.showDriveSetupErrorDialog(
                activity = this,
                headline = "App OAuth client not registered",
                plainMessage = "This build's package name and signing certificate need to be registered on an Android OAuth Client in Google Cloud Console.",
                technicalDetails = tech
            )
        } else {
            val tech = de?.technicalDetail?.takeIf { it.isNotBlank() }
                ?: api?.let { "Google Play Services status code: ${it.statusCode}" }
            UiKit.showPlainDialog(
                context = this,
                title = "Google Drive",
                summary = plain,
                details = tech,
                positiveLabel = "OK"
            )
        }
    }

    private fun refreshDriveTokenSync(): String? {
        return try {
            val result = com.google.android.gms.tasks.Tasks.await(
                com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).authorize(driveAuthRequest()),
                20,
                java.util.concurrent.TimeUnit.SECONDS
            )
            if (result.hasResolution()) null
            else result.accessToken?.takeIf { it.isNotBlank() && (result.grantedScopes.isEmpty() || DriveOffload.SCOPE in result.grantedScopes) }
        } catch (_: Exception) {
            null
        }
    }

    internal var driveAuthOverrideForTest: (((String) -> Unit) -> Unit)? = null
    internal var driveClientFactoryForTest: ((String) -> DriveOffload)? = null

    private fun driveAuthorize(next: (String) -> Unit) {
        if (!allowed()) return
        if (laneBusy(TaskLane.MUTATION)) {
            setStatus("Wait for the current file operation to finish first")
            Toast.makeText(this, "Please wait for the current file operation to finish", Toast.LENGTH_SHORT).show()
            return
        }
        if (driveContinuation != null) {
            setStatus("Connecting to Google Drive…")
            return
        }
        driveAuthOverrideForTest?.let { override ->
            driveContinuation = next
            setStatus("Connecting to Google Drive…")
            override { token -> acceptDrive(token) }
            return
        }
        driveContinuation = next
        setStatus("Connecting to Google Drive…")
        try {
            com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this)
                .authorize(driveAuthRequest())
                .addOnSuccessListener(this) { result ->
                    if (result.hasResolution()) {
                        val sender = result.pendingIntent?.intentSender
                        if (sender == null) {
                            driveContinuation = null
                            setStatus("Could not open Google sign-in")
                        } else {
                            try {
                                startIntentSenderForResult(sender, 971, null, 0, 0, 0)
                            } catch (e: Exception) {
                                driveContinuation = null
                                setStatus("Could not open Google sign-in: ${e.message ?: e.javaClass.simpleName}")
                            }
                        }
                    } else {
                        acceptDrive(result.accessToken, result.grantedScopes)
                    }
                }
                .addOnFailureListener(this) { e ->
                    driveContinuation = null
                    setStatus(describeAuthFailure(e))
                    if (e is com.google.android.gms.common.api.ApiException &&
                        e.statusCode == com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR
                    ) {
                        handleDriveError(e)
                    }
                }
        } catch (e: Exception) {
            driveContinuation = null
            setStatus("Google Drive sign-in unavailable: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun acceptDrive(token: String?, grantedScopes: List<String> = emptyList()) {
        val next = driveContinuation
        driveContinuation = null
        if (token.isNullOrBlank() || next == null) {
            setStatus("Google Drive sign-in cancelled")
            return
        }
        if (grantedScopes.isNotEmpty() && DriveOffload.SCOPE !in grantedScopes) {
            setStatus("Google Drive file access was not granted")
            return
        }
        next(token)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            971 -> {
                if (resultCode != RESULT_OK) {
                    driveContinuation = null
                    setStatus("Google Drive sign-in cancelled")
                    return
                }
                try {
                    val auth = com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this)
                        .getAuthorizationResultFromIntent(data)
                    acceptDrive(auth.accessToken, auth.grantedScopes)
                } catch (e: Exception) {
                    driveContinuation = null
                    setStatus(describeAuthFailure(e))
                    if (e is com.google.android.gms.common.api.ApiException &&
                        e.statusCode == com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR
                    ) {
                        handleDriveError(e)
                    }
                }
            }
            975 -> {
                val tree = data?.data
                if (resultCode == RESULT_OK && tree != null) {
                    try {
                        contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Exception) {
                    }
                    safTreeUri = tree
                    safIndexReport = ""
                    safHits = emptyList()
                    safSearchPerformed = false
                    setStatus("External folder attached for search")
                    if (page == "Index") render(false)
                }
            }
        }
    }

    private fun loadLocalReceipts(reconcile: Boolean) {
        browseWorker.submit {
            try {
                if (reconcile) offloadJournal.reconcileInterrupted()
                val saved = offloadJournal.allReceipts()
                ui {
                    receipts = saved
                    if (page == "Drive") render(false)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun openDrivePage() {
        page = "Drive"
        openedGroup = null
        groupParent = null
        limit = 80
        render()
        loadLocalReceipts(reconcile = false)
    }

    private fun preflightForDrive(items: List<Recovery.Item>): Triple<List<Recovery.Item>, List<String>, Int> {
        val valid = ArrayList<Recovery.Item>()
        val rejected = ArrayList<String>()
        var rounded = 0
        for (item in items.distinctBy { it.path }) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            try {
                val current = FileActions.currentSource(storageRoot(), item)
                if (current.bytes == item.bytes && current.modified == item.modified) {
                    valid.add(current)
                } else if (current.bytes == item.bytes &&
                    item.modified > 0L &&
                    item.modified % 1000L == 0L &&
                    current.modified / 1000L == item.modified / 1000L &&
                    files.isProvisional(item)
                ) {
                    valid.add(current)
                    rounded++
                } else {
                    rejected.add("${item.path} · File changed; refresh and select again")
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                rejected.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
            }
        }
        return Triple(valid, rejected, rounded)
    }

    private fun startOffloadSelection() {
        if (!hasSelection()) return
        if (selectedFolders.isEmpty()) {
            startOffload(selected.values.toList(), fromSelection = true)
            return
        }
        if (!mutationReady()) return
        if (DriveTransferService.isRunning()) {
            setStatus("An upload is already running")
            openDrivePage()
            return
        }
        val foldersSnapshot = selectedFolders.toList()
        val filesSnapshot = selected.values.toList()
        runLaneTaskWithNext(TaskLane.MUTATION, "Inspecting selected folders…") { progress ->
            val (dedupedFolders, dedupedFiles) = FileActions.dedupeSelection(foldersSnapshot, filesSnapshot)
            val expanded = ArrayList<Recovery.Item>()
            val rejected = ArrayList<String>()
            for ((idx, rel) in dedupedFolders.withIndex()) {
                progress("Inspecting folder ${idx + 1} of ${dedupedFolders.size}…")
                try {
                    val info = FileActions.inspectFolder(storageRoot(), rel)
                    expanded.addAll(info.files)
                    rejected.addAll(info.skipped)
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    rejected.add("$rel · ${e.message ?: e.javaClass.simpleName}")
                }
            }
            val (validFiles, fileRejected, _) = preflightForDrive(dedupedFiles)
            rejected.addAll(fileRejected)
            val combined = (expanded + validFiles).distinctBy { it.path }
            return@runLaneTaskWithNext {
                if (granted()) {
                    if (combined.isEmpty()) {
                        UiKit.showPlainDialog(
                            context = this,
                            title = "No files ready to upload",
                            summary = "The selected folders contain no regular files ready to upload.",
                            details = rejected.take(25).joinToString("\n").ifBlank { null },
                            positiveLabel = "OK"
                        )
                    } else {
                        driveAuthorize { token ->
                            openDriveDestinationBrowser(token, combined, rejected, null, selectionFolders = foldersSnapshot)
                        }
                    }
                }
            }
        }
    }

    /** [fromSelection]: these are the selected files, so a started upload clears them from the selection. */
    internal fun startOffload(
        items: List<Recovery.Item>,
        goalHandoff: DriveTransferService.GoalHandoff? = null,
        fromSelection: Boolean = false
    ) {
        if (!mutationReady() || items.isEmpty()) return
        if (DriveTransferService.isRunning()) {
            setStatus("An upload is already running")
            openDrivePage()
            return
        }
        runLaneTaskWithNext(TaskLane.MUTATION, "Checking selected files…") { _ ->
            val (valid, rejected, _) = preflightForDrive(items)
            return@runLaneTaskWithNext {
                if (granted()) {
                    if (valid.isEmpty()) {
                        UiKit.showPlainDialog(
                            context = this,
                            title = "No files ready to upload",
                            summary = "The selected files changed or are no longer available.",
                            details = rejected.take(25).joinToString("\n").ifBlank { null },
                            positiveLabel = "OK"
                        )
                    } else {
                        driveAuthorize { token ->
                            openDriveDestinationBrowser(token, valid, rejected, goalHandoff, selectionFolders = if (fromSelection) emptyList() else null)
                        }
                    }
                }
            }
        }
    }

    private fun openDriveDestinationBrowser(
        token: String,
        items: List<Recovery.Item>,
        extraNotes: List<String>,
        goalHandoff: DriveTransferService.GoalHandoff? = null,
        selectionFolders: List<String>? = null
    ) {
        runLaneTask(TaskLane.MUTATION, "Checking Google Drive account…") { _ ->
            val client = driveClientFactoryForTest?.invoke(token)
                ?: DriveOffload(token, offloadJournal, tokenRefresher = { refreshDriveTokenSync() })
            activeDriveClient = client
            try {
                val account = client.account()
                offloadJournal.saveAccount(account)
                ui {
                    driveAccount = account
                    setStatus("")
                    DriveFlowUi.showDestinationBrowserDialog(
                        activity = this,
                        account = account,
                        items = items,
                        extraNotes = extraNotes,
                        client = client,
                        journal = offloadJournal,
                        ioExecutor = browseWorker,
                        initialMirror = DriveDestinationStore.mirrorFolders(this),
                        initialPromptDelete = DriveDestinationStore.promptDeleteAfterVerify(this)
                    ) { destId, destName, mirrorFolders, promptDelete ->
                        val targets = items.map {
                            DriveOffload.TransferTarget(
                                item = it,
                                destinationFolderId = destId,
                                destinationFolderName = destName,
                                mirrorFolders = mirrorFolders
                            )
                        }
                        uploadDriveTargets(token, account, targets, extraNotes, promptDelete, goalHandoff, selectionFolders)
                    }
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                ui { handleDriveError(e) }
            } finally {
                activeDriveClient = null
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (notifPermissionAsked) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notifPermissionAsked = true
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 972)
        }
    }

    private fun uploadDriveTargets(
        token: String,
        account: DriveOffload.Account,
        targets: List<DriveOffload.TransferTarget>,
        extraNotes: List<String> = emptyList(),
        promptDelete: Boolean = DriveDestinationStore.promptDeleteAfterVerify(this),
        goalHandoff: DriveTransferService.GoalHandoff? = null,
        /** Non-null when the upload came from the selection bar: the selected folders it covered. */
        selectionFolders: List<String>? = null
    ) {
        if (DriveTransferService.isRunning()) {
            setStatus("An upload is already running")
            openDrivePage()
            return
        }
        if (isFinishing || isDestroyed) return
        if (!inForeground) {
            // Returning from OAuth consent can fire onActivityResult right before onResume.
            pendingDriveStart = { uploadDriveTargets(token, account, targets, extraNotes, promptDelete, goalHandoff, selectionFolders) }
            return
        }
        requestNotificationPermissionIfNeeded()
        val started = DriveTransferService.startBatch(
            this,
            DriveTransferService.JobRequest(
                token = token,
                account = account,
                root = storageRoot().canonicalFile,
                targets = targets,
                extraNotes = extraNotes,
                tokenRefresher = { refreshDriveTokenSync() },
                promptDeleteAfterVerify = promptDelete,
                goalHandoff = goalHandoff
            )
        )
        if (!started) {
            setStatus(DriveTransferService.lastStartError ?: "Could not start upload")
        } else if (selectionFolders != null) {
            // The selection was handed to the upload, so it leaves the selection; otherwise the bar
            // follows you into Files and the next tap adds to an upload that already started.
            // Other uploads (Resume, goal handoff, Upload all shown) leave the selection alone.
            targets.forEach { selected.remove(it.item.path) }
            selectedFolders.removeAll(selectionFolders.toSet())
        }
        openDrivePage()
    }

    /** Updates live banner and Transfers live card IN PLACE without destroying/rebuilding views on progress ticks. */
    private fun onDriveServiceState(next: DriveTransferService.ProgressState) {
        if (isDestroyed || isFinishing) return
        val prevRunning = driveTransferState.running
        val prevIndex = driveTransferState.currentIndex
        driveTransferState = next
        next.lastAccount?.let { driveAccount = it }
        refreshLiveDriveBanner()

        if (next.running) {
            // Uploads wait on the network and indexing reads on the CPU, so both keep going.
            if (page == "Drive") {
                val cardHolder = liveDriveCard
                if (cardHolder != null && prevRunning) {
                    // In-place update: zero layout rebuilds, zero scroll jump, zero flicker!
                    cardHolder.bind(next)
                    // A new file starting changes which row reads "Uploading" and the last one is now
                    // backed up, so re-read the rows from the journal then (once per file, not per tick).
                    if (next.currentIndex != prevIndex) loadLocalReceipts(reconcile = false)
                } else {
                    // Transition from idle -> running while on Transfers page: render once to attach LiveCardHolder.
                    render(false)
                }
            }
            refreshWork()
        } else if (prevRunning || next.resultSequence > handledDriveResultSeq) {
            val showDialog = next.resultSequence > handledDriveResultSeq && next.lastResult != null
            handledDriveResultSeq = next.resultSequence
            setStatus(next.stage)
            browseWorker.submit {
                val saved = try { offloadJournal.allReceipts() } catch (_: Exception) { receipts }
                ui {
                    receipts = saved
                    if (page == "Drive") render(false)
                    if (showDialog) {
                        DriveFlowUi.showCompletionDialog(this, next, saved) { newlyVerified ->
                            confirmDriveRemoval(newlyVerified)
                        }
                    }
                    scheduleAutomaticIndex()
                }
            }
        }
    }

    private fun isDirectDriveReceipt(entry: OffloadJournal.Entry): Boolean =
        entry.account != "saf_copy_only" &&
            entry.account != "android_document_provider" &&
            !entry.remote.startsWith("content://")

    private fun resumePendingEntries(entries: List<OffloadJournal.Entry>) {
        if (DriveTransferService.isRunning()) {
            setStatus("An upload is already running")
            openDrivePage()
            return
        }
        val apiPending = entries.filter { it.isPending && isDirectDriveReceipt(it) }
        if (apiPending.isEmpty()) {
            setStatus("No pending uploads to resume")
            return
        }
        if (!mutationReady()) return
        driveAuthorize { token ->
            runLaneTask(TaskLane.MUTATION, "Preparing resume…") { _ ->
                val client = DriveOffload(token, offloadJournal, tokenRefresher = { refreshDriveTokenSync() })
                activeDriveClient = client
                try {
                    val account = client.account()
                    offloadJournal.saveAccount(account)
                    val matching = apiPending.filter { it.account == account.id }
                    require(matching.isNotEmpty()) {
                        "Pending uploads belong to another Google account. Switch account or start a new upload."
                    }
                    val base = storageRoot().canonicalFile
                    val validTargets = ArrayList<DriveOffload.TransferTarget>()
                    val rejected = ArrayList<String>()
                    for (entry in matching) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val rawItem = Recovery.Item(File(base, entry.path), entry.path, entry.bytes, entry.modified)
                        val (okItems, errs, _) = preflightForDrive(listOf(rawItem))
                        if (okItems.isNotEmpty()) {
                            // Preserve each entry's exact persisted destination and subfolder setting!
                            validTargets.add(
                                DriveOffload.TransferTarget(
                                    item = okItems.first(),
                                    destinationFolderId = entry.destFolderId,
                                    destinationFolderName = entry.destFolderName,
                                    mirrorFolders = entry.mirrorFolders
                                )
                            )
                        } else {
                            val errMsg = errs.firstOrNull()?.substringAfter(" · ") ?: "File changed or missing"
                            rejected.add("${entry.path} · $errMsg")
                            offloadJournal.save(
                                entry.copy(
                                    status = OffloadJournal.Status.FAILED,
                                    lastError = errMsg,
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                    val updated = offloadJournal.allReceipts()
                    ui {
                        driveAccount = account
                        receipts = updated
                        if (validTargets.isEmpty()) {
                            render(false)
                            setStatus("No unchanged local files to resume")
                            UiKit.showPlainDialog(
                                context = this,
                                title = "Cannot resume",
                                summary = "The files in this queue changed or are no longer on this device.",
                                details = rejected.take(20).joinToString("\n").ifBlank { null },
                                positiveLabel = "OK"
                            )
                        } else {
                            uploadDriveTargets(
                                token = token,
                                account = account,
                                targets = validTargets,
                                extraNotes = rejected,
                                promptDelete = DriveDestinationStore.promptDeleteAfterVerify(this)
                            )
                        }
                    }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    ui { handleDriveError(e) }
                } finally {
                    activeDriveClient = null
                }
            }
        }
    }

    private fun connectDriveAccount() {
        driveAuthorize { token ->
            runLaneTask(TaskLane.MUTATION, "Connecting Google Drive…") { _ ->
                val client = DriveOffload(token, offloadJournal, tokenRefresher = { refreshDriveTokenSync() })
                activeDriveClient = client
                try {
                    val account = client.account()
                    offloadJournal.saveAccount(account)
                    val saved = offloadJournal.allReceipts()
                    ui {
                        driveAccount = account
                        receipts = saved
                        page = "Drive"
                        limit = 80
                        render()
                        val avail = account.quotaAvailable?.let { " · ${bytes(it)} free" } ?: ""
                        setStatus("Connected as ${account.email}$avail")
                    }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    ui { handleDriveError(e) }
                } finally {
                    activeDriveClient = null
                }
            }
        }
    }

    private fun openRemoteReceiptCopy(entry: OffloadJournal.Entry) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/open?id=" + Uri.encode(entry.remote))))
        } catch (_: Exception) {
            setStatus("Could not open link directly; check Google Drive")
        }
    }

    private fun drivePage() {
        val directReceipts = receipts.filter(::isDirectDriveReceipt)
        liveDriveCard = DriveFlowUi.renderTransfersPage(
            activity = this,
            parent = content,
            live = driveTransferState,
            driveAccount = driveAccount,
            receipts = directReceipts,
            selectedCount = selected.size + selectedFolders.size,
            limit = limit,
            onConnectAccount = { connectDriveAccount() },
            onUploadSelected = { startOffloadSelection() },
            onResumeEntries = { resumePendingEntries(it) },
            onRemovePending = { entry ->
                if (DriveTransferService.isRunning()) {
                    setStatus("Pause the active upload before editing the queue")
                } else {
                    browseWorker.submit {
                        offloadJournal.removePending(entry)
                        loadLocalReceipts(false)
                    }
                }
            },
            onConfirmRemoval = { confirmDriveRemoval(it) },
            onOpenInDrive = { openRemoteReceiptCopy(it) },
            onClearRemoved = { count ->
                val d = UiKit.dialogBuilder(this)
                    .setTitle("Clear history")
                    .setMessage("Remove ${UiKit.plural(count, "already-freed entry", "already-freed entries")} from this list? Your backups on Google Drive stay untouched.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Clear") { _, _ ->
                        browseWorker.submit {
                            offloadJournal.clearRemoved()
                            loadLocalReceipts(false)
                        }
                    }
                    .create()
                d.show()
                UiKit.styleDialog(this, d)
            },
            onLoadMore = { limit += 80; render(false) }
        )
    }

    private fun confirmDriveRemoval(entries: List<OffloadJournal.Entry>) {
        if (!mutationReady()) return
        val eligible = entries.filter { it.isReadyForRemoval && isDirectDriveReceipt(it) }
        if (eligible.isEmpty()) {
            setStatus("No verified backups ready for local deletion")
            return
        }
        val totalBytes = eligible.sumOf { it.bytes }
        val summary = "Delete ${UiKit.plural(eligible.size, "local file")} (${bytes(totalBytes)}) from this device?\n\n" +
            "Each file is verified again against Google Drive before its local copy is permanently removed."
        val listDetail = eligible.take(100).joinToString("\n") { "${it.path} · ${bytes(it.bytes)} → ${it.destinationSummary()}" } +
            if (eligible.size > 100) "\n+${eligible.size - 100} more" else ""
        UiKit.showPlainDialog(
            context = this,
            title = "Delete local copies",
            summary = summary,
            details = listDetail,
            positiveLabel = "Verify & delete local",
            onPositive = {
                driveAuthorize { token -> removeVerifiedReceipts(token, eligible) }
            },
            negativeLabel = "Keep local copies",
            dangerPositive = true
        )
    }

    private fun removeVerifiedReceipts(token: String, entries: List<OffloadJournal.Entry>) {
        runLaneTask(TaskLane.MUTATION, "Verifying backups on Google Drive…") { progress ->
            val apiEntries = entries.filter(::isDirectDriveReceipt)
            require(apiEntries.isNotEmpty()) { "No verified Google Drive backups selected" }
            val apiClient = DriveOffload(token, offloadJournal, tokenRefresher = { refreshDriveTokenSync() })
            activeDriveClient = apiClient
            try {
                val connectedAccount = apiClient.account()
                offloadJournal.saveAccount(connectedAccount)
                val matchingApi = apiEntries.filter { it.account == connectedAccount.id }
                if (matchingApi.isEmpty()) {
                    error("Signed in as ${connectedAccount.email}, which does not match these backups. Local files were kept.")
                }

                val skippedAccount = apiEntries.size - matchingApi.size
                val removed = HashSet<String>()
                val errors = ArrayList<String>()
                var freedBytes = 0L
                var attempted = 0
                if (skippedAccount > 0) errors.add("$skippedAccount backup(s) belong to another Google account and were skipped.")

                for (entry in matchingApi) {
                    if (Thread.currentThread().isInterrupted || !granted()) break
                    attempted++
                    progress("Verifying $attempted of ${matchingApi.size} · ${entry.path.substringAfterLast('/')}")
                    try {
                        val base = storageRoot().canonicalFile
                        val item = Recovery.Item(File(base, entry.path), entry.path, entry.bytes, entry.modified)
                        val change = apiClient.removeVerified(base, connectedAccount, item, entry)
                        removed.add(entry.path)
                        freedBytes += entry.bytes
                        val interrupted = Thread.interrupted()
                        try {
                            try {
                                offloadJournal.save(
                                    entry.copy(
                                        removed = true,
                                        status = OffloadJournal.Status.REMOVED,
                                        lastError = "",
                                        updatedAt = System.currentTimeMillis()
                                    )
                                )
                            } finally {
                                files.recordChange(change)
                            }
                        } finally {
                            if (interrupted) Thread.currentThread().interrupt()
                        }
                        android.media.MediaScannerConnection.scanFile(this, arrayOf(item.file.absolutePath), null, null)
                    } catch (_: InterruptedException) {
                        break
                    } catch (e: Exception) {
                        val detail = if (entry.path in removed) "Deleted locally; history update failed"
                        else (e.message ?: "Verification failed; local file kept").take(220)
                        errors.add("${entry.path} · $detail")
                        if (e is DriveOffload.DriveException && e.stopsBatch) break
                    }
                }
                Thread.interrupted()
                val saved = offloadJournal.allReceipts()
                ui {
                    driveAccount = connectedAccount
                    cancelSearch()
                    removed.forEach { selected.remove(it) }
                    localHits = localHits.filterNot { it.item.path in removed }
                    contentMatches = contentMatches.filterNot { it.item.path in removed }
                    aiGroups = emptyList()
                    cleanupGroups = emptyList()
                    cleanupReviews.clear()
                    openedGroup = null
                    duplicates = null
                    receipts = saved
                    invalidateBrowse()
                    refreshCatalogView()
                    if (removed.isNotEmpty() && !analyzing) scan(if (errors.isNotEmpty()) ScanMode.CHECK else ScanMode.CONTINUE)
                    val headline = "Deleted ${removed.size} local ${if (removed.size == 1) "file" else "files"} · ${bytes(freedBytes)} freed"
                    showResult(headline)
                    render(false)
                    val summary = buildString {
                        append(headline)
                        append("\nGoogle Drive account: ").append(connectedAccount.email)
                        val notAttempted = matchingApi.size - attempted
                        if (notAttempted > 0) append("\nNot checked: ").append(notAttempted)
                        if (errors.isNotEmpty()) append("\nKept locally (${errors.size}): open Details to review.")
                    }
                    UiKit.showPlainDialog(
                        context = this,
                        title = "Local cleanup complete",
                        summary = summary,
                        details = errors.take(100).joinToString("\n").ifBlank { null },
                        positiveLabel = "Done"
                    )
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                ui { handleDriveError(e) }
            } finally {
                activeDriveClient = null
            }
        }
    }

    // -------------------------------------------------------------------------
    // Local file management & ordinary Android sharing
    // -------------------------------------------------------------------------

    internal fun promptCreateFolder(parentRel: String, onCreated: (String) -> Unit) {
        if (!mutationReady()) return
        val box = UiKit.vertical(this).apply {
            setPadding(dp(16), dp(12), dp(16), dp(8))
            setBackgroundColor(UiKit.SURFACE)
        }
        box.addView(UiKit.label(this, "Location: ${if (parentRel.isEmpty()) "Internal storage" else "/$parentRel"}", 12f, UiKit.MUTED).apply {
            setPadding(0, 0, 0, dp(8))
        })
        val nameIn = UiKit.styledInput(this, "New folder name")
        box.addView(nameIn)
        val dlg = UiKit.dialogBuilder(this)
            .setTitle("New folder")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Create", null)
            .create()
        dlg.show()
        UiKit.styleDialog(this, dlg)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                val created = StorageToolkit.createFolder(storageRoot(), parentRel, nameIn.text.toString())
                dlg.dismiss()
                setStatus("Created folder /$created")
                invalidateBrowse()
                onCreated(created)
            } catch (e: Exception) {
                nameIn.error = e.message ?: "Could not create folder"
            }
        }
    }

    internal fun promptRenameFile(item: Recovery.Item) {
        if (!mutationReady()) return
        val box = UiKit.vertical(this).apply {
            setPadding(dp(16), dp(12), dp(16), dp(8))
            setBackgroundColor(UiKit.SURFACE)
        }
        box.addView(UiKit.label(this, "/${item.path}", 12f, UiKit.MUTED).apply { setPadding(0, 0, 0, dp(8)) })
        val nameIn = UiKit.styledInput(this, "File name", item.file.name)
        box.addView(nameIn)
        val dlg = UiKit.dialogBuilder(this)
            .setTitle("Rename file")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename", null)
            .create()
        dlg.show()
        UiKit.styleDialog(this, dlg)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val newName = nameIn.text.toString()
            try {
                StorageToolkit.validateSingleName(newName, "File name")
            } catch (e: Exception) {
                nameIn.error = e.message
                return@setOnClickListener
            }
            dlg.dismiss()
            runLaneTask(TaskLane.MUTATION, "Renaming file…") { _ ->
                val change = StorageToolkit.renameFile(storageRoot(), item, newName)
                val dest = requireNotNull(change.destination)
                val interrupted = Thread.interrupted()
                try {
                    files.recordChange(change)
                    goalStore.recordFileMutation(change)
                } finally {
                    if (interrupted) Thread.currentThread().interrupt()
                }
                try {
                    android.media.MediaScannerConnection.scanFile(this, arrayOf(change.source.file.absolutePath, dest.file.absolutePath), null, null)
                } catch (_: Exception) {
                }
                ui {
                    if (selected.remove(item.path) != null) selected[dest.path] = dest
                    localHits = localHits.map { if (it.item.path == item.path) it.copy(item = dest) else it }
                    contentMatches = contentMatches.map { if (it.item.path == item.path) it.copy(item = dest) else it }
                    invalidateBrowse()
                    refreshCatalogView()
                    setStatus("Renamed to ${dest.file.name}")
                    render(false)
                }
            }
        }
    }

    internal fun promptRenameFolder(relPath: String) {
        if (!mutationReady() || relPath.isBlank()) return
        val box = UiKit.vertical(this).apply {
            setPadding(dp(16), dp(12), dp(16), dp(8))
            setBackgroundColor(UiKit.SURFACE)
        }
        box.addView(UiKit.label(this, "/$relPath", 12f, UiKit.MUTED).apply { setPadding(0, 0, 0, dp(8)) })
        val nameIn = UiKit.styledInput(this, "Folder name", relPath.substringAfterLast('/'))
        box.addView(nameIn)
        val dlg = UiKit.dialogBuilder(this)
            .setTitle("Rename folder")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename", null)
            .create()
        dlg.show()
        UiKit.styleDialog(this, dlg)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val newName = nameIn.text.toString()
            try {
                StorageToolkit.validateSingleName(newName, "Folder name")
            } catch (e: Exception) {
                nameIn.error = e.message
                return@setOnClickListener
            }
            dlg.dismiss()
            runLaneTask(TaskLane.MUTATION, "Renaming folder…") { _ ->
                val base = storageRoot().canonicalFile
                val newRel = StorageToolkit.renameFolder(base, relPath, newName)
                val interrupted = Thread.interrupted()
                try {
                    files.recordFolderMoved(relPath, newRel)
                    goalStore.recordFolderMutation(relPath, newRel)
                } finally {
                    if (interrupted) Thread.currentThread().interrupt()
                }
                try {
                    MediaScannerConnection.scanFile(
                        this,
                        arrayOf(File(base, relPath).absolutePath, File(base, newRel).absolutePath),
                        null,
                        null
                    )
                } catch (_: Exception) {
                }
                ui {
                    if (selectedFolders.remove(relPath)) selectedFolders.add(newRel)
                    remapSelectedInsideFolder(relPath, newRel)
                    if (folder == relPath) folder = newRel
                    else if (folder.startsWith("$relPath/")) folder = newRel + folder.removePrefix(relPath)
                    invalidateBrowse()
                    refreshCatalogView()
                    setStatus("Renamed folder to ${newRel.substringAfterLast('/')}")
                    render(false)
                }
            }
        }
    }

    internal fun mutationReady(): Boolean {
        if (!allowed()) return false
        if (laneBusy(TaskLane.MUTATION)) {
            setStatus("Wait for the current file operation to finish first")
            Toast.makeText(this, "Please wait for the current file operation to finish", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    /**
     * [keepInside], when set, names a file in a folder's live contents that must not go with it; such a
     * folder is skipped with that reason instead of being offered whole.
     */
    internal fun confirmSelectionMutation(
        folders: List<String>,
        items: List<Recovery.Item>,
        destination: String?,
        keepInside: ((List<Recovery.Item>) -> Recovery.Item?)? = null,
        strictMove: Boolean = false
    ) {
        if (folders.isEmpty()) {
            confirmMutation(items, destination)
            return
        }
        if (!mutationReady()) return
        val deleting = destination == null
        runLaneTaskWithNext(TaskLane.MUTATION, "Inspecting selected folders…") { progress ->
            val base = storageRoot().canonicalFile
            val (dedupedFolders, dedupedFiles) = FileActions.dedupeSelection(folders, items)
            val inspected = ArrayList<FileActions.FolderInspection>()
            val rejected = ArrayList<String>()
            for ((idx, rel) in dedupedFolders.withIndex()) {
                progress("Inspecting folder ${idx + 1} of ${dedupedFolders.size}…")
                try {
                    if (destination != null) {
                        val destClean = destination.trim('/')
                        val parentRel = rel.substringBeforeLast('/', "")
                        val targetRel = if (destClean.isEmpty()) rel.substringAfterLast('/') else "$destClean/${rel.substringAfterLast('/')}"
                        when {
                            destClean == rel || destClean.startsWith("$rel/") -> {
                                rejected.add("$rel · Cannot move a folder into itself")
                                continue
                            }
                            destClean == parentRel -> {
                                rejected.add("$rel · Already in that folder")
                                continue
                            }
                            File(base, targetRel).exists() -> {
                                rejected.add("$rel · A folder named ${rel.substringAfterLast('/')} already exists there")
                                continue
                            }
                        }
                    }
                    val info = FileActions.inspectFolder(base, rel, includeDigests = deleting)
                    val kept = keepInside?.invoke(info.files)
                    if (kept != null) {
                        rejected.add("$rel · holds ${kept.path.removePrefix("$rel/")}, which your goal says to keep")
                        continue
                    }
                    if (keepInside != null && info.skipped.isNotEmpty()) {
                        rejected.add("$rel · has items that can't be checked against your goal")
                        continue
                    }
                    if (deleting && info.files.isEmpty() && info.skipped.isNotEmpty() && info.nestedFolders == 0) {
                        rejected.addAll(info.skipped)
                        continue
                    }
                    inspected.add(info)
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    rejected.add("$rel · ${e.message ?: e.javaClass.simpleName}")
                }
            }
            val (validFiles, fileRejected, _) = preflightForDrive(dedupedFiles)
            rejected.addAll(fileRejected)
            return@runLaneTaskWithNext {
                if (granted()) showSelectionMutationReview(inspected, validFiles, rejected, destination, keepInside, strictMove)
            }
        }
    }

    private fun showSelectionMutationReview(
        folders: List<FileActions.FolderInspection>,
        items: List<Recovery.Item>,
        rejected: List<String>,
        destination: String?,
        keepInside: ((List<Recovery.Item>) -> Recovery.Item?)? = null,
        strictMove: Boolean = false
    ) {
        val deleting = destination == null
        val nestedFiles = folders.sumOf { it.files.size }
        val totalFiles = nestedFiles + items.size
        val totalBytes = folders.sumOf { it.totalBytes } + items.sumOf { it.bytes }
        val body = UiKit.vertical(this).apply {
            setPadding(dp(16), dp(10), dp(16), dp(8))
            setBackgroundColor(UiKit.SURFACE)
        }
        val headline = buildString {
            append(UiKit.plural(folders.size, "folder"))
            if (items.isNotEmpty()) append(", ").append(UiKit.plural(items.size, "file"))
            append(" · ").append(UiKit.plural(totalFiles, "file")).append(" total")
            if (totalBytes > 0L) append(" · ").append(bytes(totalBytes))
        }
        body.addView(UiKit.label(this, headline, 15f, UiKit.INK, bold = true))
        body.addView(
            UiKit.label(
                this,
                if (deleting) "Permanently delete these folders and all files inside them from your device? This cannot be undone."
                else "Move to ${if (destination!!.isEmpty()) "Internal storage" else "/$destination"}. Existing files and folders will not be overwritten.",
                13f,
                UiKit.MUTED
            ).apply { setPadding(0, dp(4), 0, dp(8)) }
        )
        if (rejected.isNotEmpty()) {
            body.addView(UiKit.label(this, "${UiKit.plural(rejected.size, "unavailable or conflicting item")} skipped.", 12.5f, UiKit.DANGER).apply {
                setPadding(0, 0, 0, dp(6))
            })
        }
        val entries = folders.map { f ->
            buildString {
                append("/").append(f.path).append("/ · ").append(UiKit.plural(f.files.size, "file"))
                if (f.totalBytes > 0L) append(" · ").append(bytes(f.totalBytes))
                if (f.skipped.isNotEmpty()) append(" · ${f.skipped.size} restricted/skipped")
            }
        } + items.map { "${it.path} · ${bytes(it.bytes)}" } + rejected.map { "Skipped: $it" }
        val list = object : ListView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = dp(minOf(260, resources.configuration.screenHeightDp / 3))
                val height = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) {
                    limit
                } else {
                    minOf(limit, View.MeasureSpec.getSize(heightMeasureSpec))
                }
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            background = UiKit.round(this@RecoveryActivity, UiKit.BG, 10, UiKit.LINE)
            adapter = object : ArrayAdapter<String>(this@RecoveryActivity, android.R.layout.simple_list_item_1, entries) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    val tv = (convertView as? TextView) ?: UiKit.label(this@RecoveryActivity, "", 12.5f, UiKit.INK).apply {
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    val text = getItem(position).orEmpty()
                    tv.text = text
                    tv.setTextColor(if (text.startsWith("Skipped:")) UiKit.DANGER else UiKit.INK)
                    return tv
                }
            }
            divider = android.graphics.drawable.ColorDrawable(UiKit.LINE)
            dividerHeight = dp(1)
            isNestedScrollingEnabled = true
        }
        body.addView(list, LinearLayout.LayoutParams(-1, -2))
        val hasActionable = folders.isNotEmpty() || items.isNotEmpty()
        val builder = UiKit.dialogBuilder(this)
            .setTitle(if (deleting) "Delete folders" else "Move folders")
            .setView(body)
            .setNegativeButton("Cancel", null)
        if (hasActionable) {
            builder.setPositiveButton(if (deleting) "Delete permanently" else "Move") { _, _ ->
                mutateSelection(folders, items, destination, keepInside, strictMove)
            }
        } else {
            builder.setPositiveButton("OK", null)
        }
        val dlg = builder.create()
        dlg.show()
        UiKit.styleDialog(this, dlg, dangerPositive = deleting && hasActionable)
    }

    private fun mutateSelection(
        folders: List<FileActions.FolderInspection>,
        items: List<Recovery.Item>,
        destination: String?,
        keepInside: ((List<Recovery.Item>) -> Recovery.Item?)? = null,
        strictMove: Boolean = false
    ) {
        if (!mutationReady()) return
        cancelSearch()
        val deleting = destination == null
        runLaneTask(TaskLane.MUTATION, if (deleting) "Deleting folders…" else "Moving folders…") { progress ->
            val base = storageRoot().canonicalFile
            var completedFolders = 0
            var completedFolderFiles = 0
            var totalBytes = 0L
            val completedFolderPaths = HashSet<String>()
            val movedFolderDestinations = HashMap<String, String>()
            val doneItemChanges = ArrayList<FileActions.Change>()
            val allProcessedChanges = ArrayList<FileActions.Change>()
            val errors = ArrayList<String>()
            val catalogErrors = ArrayList<String>()
            val mediaPaths = ArrayList<String>()
            var stopped = false

            for ((idx, f) in folders.withIndex()) {
                if (Thread.currentThread().isInterrupted || !granted()) {
                    stopped = true
                    break
                }
                val label = f.path.substringAfterLast('/')
                progress("${if (deleting) "Deleting" else "Moving"} folder ${idx + 1} of ${folders.size} · $label")
                try {
                    if (deleting) {
                        val live = try { FileActions.inspectFolder(base, f.path, includeDigests = true) } catch (e: Exception) { null }
                        val liveKey = live?.files?.map { Triple(it.path, it.bytes, it.modified) }?.toSet()
                        val expectedKey = f.files.map { Triple(it.path, it.bytes, it.modified) }.toSet()
                        val allDigestsValid = live != null &&
                            f.files.all { !f.digests[it.path].isNullOrEmpty() } &&
                            live.files.all { !live.digests[it.path].isNullOrEmpty() }
                        if (live == null || !allDigestsValid || liveKey != expectedKey || live.digests != f.digests || live.nestedFolders != f.nestedFolders || live.skipped.toSet() != f.skipped.toSet()) {
                            errors.add("${f.path} · Folder contents changed after review; review again")
                            continue
                        }
                        val res = FileActions.deleteFolder(base, f.path, expectedFiles = f.files, expectedDigests = f.digests) { count ->
                            progress("Deleting $label ($count files removed)…")
                        }
                        completedFolderFiles += res.deletedFiles
                        totalBytes += res.deletedBytes
                        mediaPaths.addAll(res.mediaScanPaths)
                        if (res.skipped.isNotEmpty()) errors.addAll(res.skipped)
                        val folderDeleted = !File(base, f.path).exists()
                        if (folderDeleted) {
                            completedFolders++
                            completedFolderPaths.add(f.path)
                            allProcessedChanges.addAll(res.deletedChanges)
                            val interrupted = Thread.interrupted()
                            try {
                                files.recordFolderDeleted(f.path)
                                goalStore.recordFolderMutation(f.path, null)
                            } catch (e: Exception) {
                                catalogErrors.add("${f.path} · ${e.message ?: e.javaClass.simpleName}")
                            } finally {
                                if (interrupted) Thread.currentThread().interrupt()
                            }
                        } else {
                            val interrupted = Thread.interrupted()
                            try {
                                res.deletedChanges.forEach { change ->
                                    allProcessedChanges.add(change)
                                    files.recordChange(change)
                                    goalStore.recordFileMutation(change)
                                }
                                files.requestRefresh(Recovery.SearchScope(f.path, true))
                            } catch (e: Exception) {
                                catalogErrors.add("${f.path} · ${e.message ?: e.javaClass.simpleName}")
                            } finally {
                                if (interrupted) Thread.currentThread().interrupt()
                            }
                        }
                        if (Thread.currentThread().isInterrupted) {
                            stopped = true
                            break
                        }
                    } else {
                        // A folder from a goal with exclusions is checked again right before it moves:
                        // a file to keep may have arrived while the review was open.
                        // A folder from a goal plan moves only as it was reviewed: same files, sizes and times,
                        // and nothing the goal says to keep. Anything new or gone since then asks for a fresh review.
                        if (strictMove || keepInside != null) {
                            val live = FileActions.inspectFolder(base, f.path)
                            val kept = keepInside?.invoke(live.files)
                            val problem = when {
                                kept != null -> "holds ${kept.path.removePrefix("${f.path}/")}, which your goal says to keep"
                                keepInside != null && live.skipped.isNotEmpty() -> "has items that can't be checked; not moved"
                                strictMove && !FileActions.sameInventory(f, live) -> "Folder contents changed after review; review again"
                                else -> null
                            }
                            if (problem != null) {
                                errors.add("${f.path} · $problem")
                                continue
                            }
                        }
                        val res = FileActions.moveFolder(base, f.path, destination!!)
                        completedFolders++
                        completedFolderPaths.add(f.path)
                        movedFolderDestinations[f.path] = res.destinationPath
                        completedFolderFiles += f.files.size
                        totalBytes += f.totalBytes
                        mediaPaths.addAll(res.mediaScanPaths)
                        val interrupted = Thread.interrupted()
                        try {
                            files.recordFolderMoved(f.path, res.destinationPath)
                            goalStore.recordFolderMutation(f.path, res.destinationPath)
                        } catch (e: Exception) {
                            catalogErrors.add("${f.path} · ${e.message ?: e.javaClass.simpleName}")
                        } finally {
                            if (interrupted) Thread.currentThread().interrupt()
                        }
                    }
                } catch (_: InterruptedException) {
                    stopped = true
                    break
                } catch (e: Exception) {
                    errors.add("${f.path} · ${e.message ?: e.javaClass.simpleName}")
                }
            }

            for ((idx, item) in items.withIndex()) {
                if (Thread.currentThread().isInterrupted || !granted()) {
                    stopped = true
                    break
                }
                progress("${if (deleting) "Deleting" else "Moving"} file ${idx + 1} of ${items.size}…")
                val change = try {
                    if (deleting) FileActions.delete(base, item) else FileActions.move(base, item, destination!!)
                } catch (_: InterruptedException) {
                    stopped = true
                    break
                } catch (e: Exception) {
                    errors.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
                    continue
                }
                doneItemChanges.add(change)
                allProcessedChanges.add(change)
                totalBytes += change.source.bytes
                mediaPaths.add(change.source.file.absolutePath)
                change.destination?.let { mediaPaths.add(it.file.absolutePath) }
                val interrupted = Thread.interrupted()
                try {
                    files.recordChange(change)
                    goalStore.recordFileMutation(change)
                } catch (e: Exception) {
                    catalogErrors.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    if (interrupted) Thread.currentThread().interrupt()
                }
            }

            mediaPaths.distinct().chunked(200).forEach { paths ->
                try {
                    MediaScannerConnection.scanFile(this, paths.toTypedArray(), null, null)
                } catch (_: Exception) {
                }
            }

            val affectedFiles = allProcessedChanges.mapTo(HashSet()) { it.source.path }
            val report = buildString {
                append(if (deleting) "Deleted " else "Moved ")
                append("$completedFolders of ${folders.size} ")
                append(if (folders.size == 1) "folder" else "folders")
                if (items.isNotEmpty()) append(", ${doneItemChanges.size} of ${items.size} files")
                if (completedFolderFiles > 0) append(" (${UiKit.plural(completedFolderFiles, "nested file")})")
                if (totalBytes > 0L) append(" · ${bytes(totalBytes)}")
                if (stopped) append(" · stopped")
            }
            ui {
                if (completedFolders > 0 || allProcessedChanges.isNotEmpty()) cancelSearch()
                completedFolderPaths.forEach { rel ->
                    selectedFolders.remove(rel)
                    selectedFolders.removeAll { it.startsWith("$rel/") }
                    remapSelectedInsideFolder(rel, null)
                    if (folder == rel || folder.startsWith("$rel/")) {
                        folder = rel.substringBeforeLast('/', "")
                    }
                }
                affectedFiles.forEach { selected.remove(it) }
                fun pathRemoved(p: String) = p in affectedFiles || completedFolderPaths.any { fp -> p == fp || p.startsWith("$fp/") }
                localHits = localHits.filterNot { pathRemoved(it.item.path) }
                contentMatches = contentMatches.filterNot { pathRemoved(it.item.path) }
                aiGroups = aiGroups.map { it.copy(members = it.members.filterNot { f -> pathRemoved(f.path) }) }.filter { it.members.isNotEmpty() }
                openedGroup = null
                groupParent = null
                duplicates = null
                cleanupGroups = emptyList()
                cleanupReviews.clear()
                invalidateBrowse()
                showResult(report)
                if ((completedFolders > 0 || allProcessedChanges.isNotEmpty()) && searchTerm.isNotEmpty()) {
                    searchDetail = "Files changed · refresh search"
                }
                render(false)
                refreshCatalogView()
                if ((completedFolders > 0 || allProcessedChanges.isNotEmpty()) && !analyzing) scan(if (catalogErrors.isNotEmpty()) ScanMode.CHECK else ScanMode.CONTINUE)

                val details = buildString {
                    if (errors.isNotEmpty()) {
                        append("Could not complete (${errors.size}):\n")
                        append(errors.take(100).joinToString("\n"))
                        if (errors.size > 100) append("\n+${errors.size - 100} more")
                    }
                    if (catalogErrors.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append("Index refresh needed (${catalogErrors.size}):\n")
                        append(catalogErrors.take(100).joinToString("\n"))
                    }
                }
                UiKit.showPlainDialog(
                    context = this,
                    title = if (deleting) "Delete complete" else "Move complete",
                    summary = report,
                    details = details.ifBlank { null },
                    positiveLabel = "Done"
                )
            }
        }
    }

    private fun confirmMutation(items: List<Recovery.Item>, destination: String?) {
        if (!mutationReady() || items.isEmpty()) return
        val requested = items.distinctBy { it.path }
        runLaneTaskWithNext(TaskLane.MUTATION, "Checking selected files…") { _ ->
            val (valid, rejected, _) = preflightForDrive(requested)
            return@runLaneTaskWithNext { if (granted()) showMutationReview(valid, rejected, destination) }
        }
    }

    private fun showMutationReview(items: List<Recovery.Item>, rejected: List<String>, destination: String?) {
        val deleting = destination == null
        val body = UiKit.vertical(this).apply {
            setPadding(dp(16), dp(10), dp(16), dp(8))
            setBackgroundColor(UiKit.SURFACE)
        }
        body.addView(UiKit.label(this, "${UiKit.plural(items.size, "file")} · ${bytes(items.sumOf { it.bytes })}", 15f, UiKit.INK, bold = true))
        body.addView(
            UiKit.label(
                this,
                if (deleting) "Permanently delete these files from your device? This cannot be undone."
                else "Move to ${if (destination!!.isEmpty()) "Internal storage" else "/$destination"}. Existing files will not be overwritten.",
                13f,
                UiKit.MUTED
            ).apply { setPadding(0, dp(4), 0, dp(8)) }
        )
        if (rejected.isNotEmpty()) {
            body.addView(UiKit.label(this, "${UiKit.plural(rejected.size, "changed or unavailable file")} skipped.", 12.5f, UiKit.DANGER).apply {
                setPadding(0, 0, 0, dp(6))
            })
        }
        val entries = items.map { "${it.path} · ${bytes(it.bytes)}" } + rejected.map { "Skipped: $it" }
        val list = ListView(this).apply {
            background = UiKit.round(this@RecoveryActivity, UiKit.BG, 10, UiKit.LINE)
            adapter = object : ArrayAdapter<String>(this@RecoveryActivity, android.R.layout.simple_list_item_1, entries) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    val tv = (convertView as? TextView) ?: UiKit.label(this@RecoveryActivity, "", 12.5f, UiKit.INK).apply {
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    val text = getItem(position).orEmpty()
                    tv.text = text
                    tv.setTextColor(if (text.startsWith("Skipped:")) UiKit.DANGER else UiKit.INK)
                    return tv
                }
            }
            divider = android.graphics.drawable.ColorDrawable(UiKit.LINE)
            dividerHeight = dp(1)
            isNestedScrollingEnabled = true
        }
        body.addView(list, LinearLayout.LayoutParams(-1, dp(minOf(300, maxOf(120, resources.configuration.screenHeightDp / 3)))))
        val builder = UiKit.dialogBuilder(this)
            .setTitle(if (deleting) "Delete files" else "Move files")
            .setView(body)
            .setNegativeButton("Cancel", null)
        if (items.isNotEmpty()) {
            builder.setPositiveButton(if (deleting) "Delete permanently" else "Move") { _, _ -> mutate(items, destination) }
        } else {
            builder.setPositiveButton("OK", null)
        }
        val dlg = builder.create()
        dlg.show()
        UiKit.styleDialog(this, dlg, dangerPositive = deleting && items.isNotEmpty())
    }

    private fun mutate(items: List<Recovery.Item>, destination: String?) {
        if (!mutationReady()) return
        cancelSearch()
        runLaneTask(TaskLane.MUTATION, if (destination == null) "Deleting files…" else "Moving files…") { progress ->
            val done = ArrayList<FileActions.Change>()
            val errors = ArrayList<String>()
            val catalogErrors = ArrayList<String>()
            var stopped = false
            var lastProgress = 0L
            for ((i, item) in items.withIndex()) {
                if (Thread.currentThread().isInterrupted || !granted()) {
                    stopped = true
                    break
                }
                val now = System.nanoTime()
                if (now - lastProgress >= 150_000_000L) {
                    progress((if (destination == null) "Deleting " else "Moving ") + "${i + 1} of ${items.size}…")
                    lastProgress = now
                }
                val change = try {
                    if (destination == null) FileActions.delete(storageRoot(), item) else FileActions.move(storageRoot(), item, destination)
                } catch (_: InterruptedException) {
                    stopped = true
                    break
                } catch (e: Exception) {
                    errors.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
                    continue
                }
                done.add(change)
                val interrupted = Thread.interrupted()
                try {
                    files.recordChange(change)
                    goalStore.recordFileMutation(change)
                } catch (e: Exception) {
                    catalogErrors.add("${item.path} · ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    if (interrupted) Thread.currentThread().interrupt()
                }
            }
            done.flatMap { listOfNotNull(it.source.file.absolutePath, it.destination?.file?.absolutePath) }
                .chunked(200)
                .forEach { paths ->
                    try {
                        android.media.MediaScannerConnection.scanFile(this, paths.toTypedArray(), null, null)
                    } catch (_: Exception) {
                    }
                }
            val removed = done.mapTo(HashSet()) { it.source.path }
            val totalBytes = done.sumOf { it.source.bytes }
            val report = (if (destination == null) "Deleted " else "Moved ") +
                "${done.size} of ${items.size} files (${bytes(totalBytes)})" +
                if (stopped) " · stopped" else ""
            ui {
                if (done.isNotEmpty()) cancelSearch()
                removed.forEach { selected.remove(it) }
                localHits = localHits.filterNot { it.item.path in removed }
                contentMatches = contentMatches.filterNot { it.item.path in removed }
                aiGroups = aiGroups.map { it.copy(members = it.members.filterNot { f -> f.path in removed }) }.filter { it.members.isNotEmpty() }
                openedGroup = null
                groupParent = null
                duplicates = null
                cleanupGroups = emptyList()
                cleanupReviews.clear()
                invalidateBrowse()
                showResult(report)
                if (removed.isNotEmpty() && searchTerm.isNotEmpty()) searchDetail = "Files changed · refresh search"
                render(false)
                refreshCatalogView()
                if (done.isNotEmpty() && !analyzing) scan(if (catalogErrors.isNotEmpty()) ScanMode.CHECK else ScanMode.CONTINUE)

                val details = buildString {
                    if (errors.isNotEmpty()) {
                        append("Could not complete (${errors.size}):\n")
                        append(errors.take(100).joinToString("\n"))
                        if (errors.size > 100) append("\n+${errors.size - 100} more")
                    }
                    if (catalogErrors.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append("Index refresh needed (${catalogErrors.size}):\n")
                        append(catalogErrors.take(100).joinToString("\n"))
                    }
                    val remaining = items.size - done.size - errors.size
                    if (remaining > 0) {
                        if (isNotEmpty()) append("\n\n")
                        append("Not processed: $remaining")
                    }
                }
                UiKit.showPlainDialog(
                    context = this,
                    title = if (destination == null) "Delete complete" else "Move complete",
                    summary = report,
                    details = details.ifBlank { null },
                    positiveLabel = "Done"
                )
            }
        }
    }

    internal fun open(item: Recovery.Item) {
        if (!granted()) return
        try {
            check(Recovery.unchanged(item)) { "File changed; refresh first" }
            val uri = FileProvider.getUriForFile(this, "$packageName.recovery", item.file)
            val mime = StorageToolkit.mimeTypeFor(item.file)
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            setStatus("Could not open file: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Preserves ordinary Android sharing without competing with Google Drive transfers. */
    internal fun share(items: List<Recovery.Item>) {
        if (!granted() || items.isEmpty()) return
        if (items.size > 80) {
            setStatus("Select up to 80 files to share at once")
            return
        }
        val d = UiKit.dialogBuilder(this)
            .setTitle("Share files")
            .setMessage("Share ${UiKit.plural(items.size, "file")} (${bytes(items.sumOf { it.bytes })}) with another app. Your files stay on this device.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Share") { _, _ ->
                try {
                    check(granted() && items.all(Recovery::unchanged)) { "Files changed; refresh and try again" }
                    val uris = ArrayList(items.map { FileProvider.getUriForFile(this, "$packageName.recovery", it.file) })
                    val intent = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                        type = if (items.size == 1) StorageToolkit.mimeTypeFor(items.first().file) else "*/*"
                        if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first())
                        else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        clipData = ClipData.newRawUri("Files", uris.first()).apply {
                            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "Share files"))
                } catch (e: Exception) {
                    setStatus("Could not share files: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            .create()
        d.show()
        UiKit.styleDialog(this, d)
    }

    internal fun ui(action: () -> Unit) {
        runOnUiThread { if (!tearingDown && !isDestroyed && !isFinishing) action() }
    }

    internal fun update(message: String) {
        ui { setStatus(message, statusUsesAi) }
    }

    internal fun runLaneTask(
        lane: TaskLane,
        initialMessage: String = "Working…",
        ai: Boolean = false,
        onFinish: (() -> Unit)? = null,
        action: (progress: (String) -> Unit) -> Unit
    ) {
        runLaneTaskWithNext(lane, initialMessage, ai, onFinish) { progress ->
            action(progress)
            null
        }
    }

    internal fun runLaneTaskWithNext(
        lane: TaskLane,
        initialMessage: String = "Working…",
        ai: Boolean = false,
        onFinish: (() -> Unit)? = null,
        deviceSearch: Boolean = false,
        action: (progress: (String) -> Unit) -> (() -> Unit)?
    ) {
        val state = laneState(lane)
        if (state.busy) return
        if (lane == TaskLane.INDEX) cancelAutomaticIndex()
        val taskGen: Long
        synchronized(state) {
            if (state.busy) return
            taskGen = ++state.generation
            state.busy = true
            state.cancelled = false
            state.thread = null
            state.future = null
            state.message = initialMessage
            state.ai = ai
            state.deviceSearch = deviceSearch
            state.onCleanup = onFinish
        }
        refreshWork()
        if (page in taskGatedPages || (page == "Groups" && lane == TaskLane.ANALYSIS)) render(false)
        synchronized(state) {
            if (state.generation != taskGen || state.cancelled) return
            state.future = laneExecutor(lane).submit {
                val canStart = synchronized(state) {
                    if (state.cancelled || state.generation != taskGen) {
                        false
                    } else {
                        state.thread = Thread.currentThread()
                        true
                    }
                }
                if (!canStart) return@submit
                var continuation: (() -> Unit)? = null
                var wasInterrupted = false
                val progress: (String) -> Unit = { msg ->
                    ui {
                        if (state.busy && state.generation == taskGen && !state.cancelled) {
                            state.message = msg
                            refreshWork()
                        }
                    }
                }
                try {
                    continuation = action(progress)
                } catch (_: InterruptedException) {
                    wasInterrupted = true
                    ui {
                        if (state.generation == taskGen) {
                            setAutomaticIndexPaused(true)
                            setStatus(if (lane == TaskLane.INDEX) WorkStatus.PAUSED else "Stopped")
                        }
                    }
                } catch (e: Throwable) {
                    val msg = if (e is OutOfMemoryError) {
                        "Stopped: too many files to do this at once. Pick a smaller folder."
                    } else {
                        e.message ?: e.javaClass.simpleName
                    }
                    ui {
                        if (state.generation == taskGen) {
                            setStatus(msg)
                        }
                    }
                } finally {
                    val cancelled = synchronized(state) {
                        if (state.thread === Thread.currentThread()) state.thread = null
                        state.cancelled || wasInterrupted || state.generation != taskGen
                    }
                    Thread.interrupted()
                    val next = if (cancelled) null else continuation
                    ui {
                        var cleanup: (() -> Unit)? = null
                        val stillOwner = synchronized(state) {
                            if (state.generation != taskGen) {
                                false
                            } else {
                                state.busy = false
                                state.future = null
                                state.message = ""
                                state.ai = false
                                cleanup = state.onCleanup
                                state.onCleanup = null
                                true
                            }
                        }
                        if (!stillOwner) return@ui
                        cleanup?.invoke()
                        if (cancelled && !wasInterrupted) {
                            if (lane == TaskLane.INDEX) setAutomaticIndexPaused(true)
                            setStatus(if (lane == TaskLane.INDEX) WorkStatus.PAUSED else "Stopped")
                        }
                        refreshWork()
                        next?.invoke()
                        if (page in taskGatedPages || (page == "Groups" && lane == TaskLane.ANALYSIS)) {
                            render(false)
                        }
                        if (!cancelled && !automaticIndexPaused && automaticIndexNeeded) {
                            scheduleAutomaticIndex()
                        }
                    }
                }
            }
        }
    }

    @Deprecated("Use platform back dispatch")
    override fun onBackPressed() {
        if (openedGroup != null) {
            openedGroup = groupParent
            groupParent = null
            render()
            return
        }
        if (page == "Search") {
            switch("Files")
            return
        }
        if (page == "Files" && folder.isNotEmpty()) {
            folder = folder.substringBeforeLast('/', "")
            limit = 80
            render()
            return
        }
        if (page == "Goals" && activeGoalPlanId != null) {
            activeGoalPlanId = null
            activeGoalPlan = null
            reloadGoalPlans()
            render()
            return
        }
        if (page != "Home") {
            switch("Home")
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        tearingDown = true
        DriveTransferService.removeListener(driveTransferListener)
        ClaudeMeter.removeListener(claudeMeterListener)
        if (::claudePill.isInitialized) claudePill.stop()
        resultHandler.removeCallbacks(claudeTicker)
        phoneStatusHandler.removeCallbacks(phoneStatusTick)
        phoneStatusHandler.removeCallbacks(screenPictureRun)
        cancelScreenSet()
        if (UiKit.onDialogStyled === screenPictureDialogListener) UiKit.onDialogStyled = null
        resultHandler.removeCallbacks(clearResult)
        resultHandler.removeCallbacks(groupsTicker)
        phoneStatusExecutor.shutdown() // lets a status save already queued by onStop finish
        stopAll()
        browseWorker.shutdownNow()
        censusWorker.shutdownNow()
        scanPublishWorker.shutdownNow()
        catalogWorker.shutdownNow()
        searchWorker.shutdownNow()
        contentSearchWorker.execute { searchIndex.dispose() }
        contentSearchWorker.shutdown()
        indexWorker.execute { index.dispose() }
        indexWorker.shutdown()
        analysisWorker.execute { analysisIndex.dispose() }
        analysisWorker.shutdown()
        mutationWorker.execute {
            offloadJournal.close()
            goalStore.close()
        }
        mutationWorker.shutdown()
        super.onDestroy()
    }

    internal fun isFileColumnsInitializedForUi() = ::fileColumns.isInitialized

    internal fun isClaudePillInitializedForUi() = ::claudePill.isInitialized
    internal fun isKeysInitializedForUi() = ::keys.isInitialized

    companion object {
        /** Behind a drawn dialog, like the dim behind a real one. */
        private const val SET_BACKDROP = 0xFF07080A.toInt()

        /** The home tile totals this many of the biggest files, whatever the Largest page has loaded. */
        internal const val LARGEST_HOME_COUNT = 160
        const val RESCAN_LABEL = "Rescan storage"
        /** Folders left to list after the launch check above which text search starts without waiting. */
        private const val EARLY_INDEX_FOLDERS = 200L
        const val RESULT_LINGER_MS = 6_000L
        internal fun duplicateOffloadTargets(members: List<Recovery.Item>, selectedPaths: Set<String>): List<Recovery.Item> {
            val picked = members.filter { it.path in selectedPaths }
            return if (picked.isNotEmpty()) picked else members.drop(1)
        }
    }
}
