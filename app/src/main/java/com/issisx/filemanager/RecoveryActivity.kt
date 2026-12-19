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

    internal val indexWorker = Executors.newSingleThreadExecutor()
    private val analysisWorker = Executors.newSingleThreadExecutor()
    private val mutationWorker = Executors.newSingleThreadExecutor()
    internal val browseWorker = Executors.newSingleThreadExecutor()
    internal val searchWorker = Executors.newSingleThreadExecutor()
    internal val contentSearchWorker = Executors.newSingleThreadExecutor()
    internal val censusWorker = Executors.newSingleThreadExecutor()
    // Catalog summaries and folder sizes. Kept off browseWorker so a slow query never delays opening a folder.
    internal val catalogWorker = Executors.newSingleThreadExecutor()

    internal val lanes = mapOf(
        TaskLane.INDEX to LaneState(),
        TaskLane.ANALYSIS to LaneState(),
        TaskLane.MUTATION to LaneState()
    )

    internal fun laneState(lane: TaskLane): LaneState = lanes.getValue(lane)
    internal fun laneBusy(lane: TaskLane): Boolean = laneState(lane).busy
    internal fun anyLaneBusy(): Boolean = lanes.values.any { it.busy }
    private fun laneExecutor(lane: TaskLane) = when (lane) {
        TaskLane.INDEX -> indexWorker
        TaskLane.ANALYSIS -> analysisWorker
        TaskLane.MUTATION -> mutationWorker
    }

    internal var contentSearchJob: java.util.concurrent.Future<*>? = null
    internal var browseJob: java.util.concurrent.Future<*>? = null
    internal var searchJob: java.util.concurrent.Future<*>? = null
    internal var censusJob: java.util.concurrent.Future<*>? = null
    internal var automaticIndexJob: java.util.concurrent.Future<*>? = null
    @Volatile internal var automaticIndexGeneration = 0L
    internal var automaticIndexProgress = ""
    internal var automaticIndexNeeded = false
    internal var automaticIndexRequestSeq = 0L
    @Volatile internal var automaticIndexPaused = false
    @Volatile private var tearingDown = false
    internal var automaticIndexModelAttempted = false
    internal var indexOverviewLoading = false
    internal var indexOverviewError: String? = null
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
    internal var censusGeneration = 0L

    internal var contentSearching = false
    internal var searching = false
    @Volatile internal var analyzing = false
    @Volatile internal var findingPaused = false
    /** The scan to run when a paused one resumes: a check or full rescan until it has queued its folders. */
    @Volatile internal var findingModePending = ScanMode.CONTINUE
    /** True while launch looks for changed folders, before any are listed. */
    @Volatile internal var checkingChanges = false
    internal val scanPublishWorker = Executors.newSingleThreadExecutor()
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
    internal lateinit var index: Index
    internal lateinit var searchIndex: Index
    internal lateinit var analysisIndex: Index
    internal lateinit var keys: ApiKeyStore
    internal lateinit var offloadJournal: OffloadJournal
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

    // Top-level chrome & containers
    private lateinit var root: LinearLayout
    private lateinit var header: LinearLayout
    private lateinit var searchBar: LinearLayout
    private lateinit var searchToggle: ImageView
    /** Narrow screens keep search behind the header's magnifier until asked for, to give rows the room. */
    internal var searchOpen = false
    internal var searchOpenPage = ""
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
    internal lateinit var scroll: ScrollView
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
    internal lateinit var liveDriveBanner: DriveFlowUi.LiveBannerHolder
    internal var liveDriveCard: DriveFlowUi.LiveCardHolder? = null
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
    internal var driveContinuation: ((String) -> Unit)? = null
    internal var pendingDriveStart: (() -> Unit)? = null
    @Volatile internal var activeDriveClient: DriveOffload? = null
    internal var driveAccount: DriveOffload.Account? = null
    internal var driveTransferState = DriveTransferService.state
    internal var handledDriveResultSeq = DriveTransferService.state.resultSequence
    private var notifPermissionAsked = false
    internal var inForeground = false
    // Phone status file in the user's Drive: counts only, never names (see PhoneStatus).
    internal val phoneStatusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    internal val phoneStatusExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "phone-status").apply { isDaemon = true }
    }
    internal val phoneStatusBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    internal val openedAtElapsed = android.os.SystemClock.elapsedRealtime()
    internal var lastPhoneStatusAttempt = 0L
    internal var phoneStatusSample: Pair<Long, Int>? = null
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
    internal val screenPictureBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    internal var screenPictureScheduled = false
    internal var lastScreenPictureKey: String? = null
    internal var lastScreenPictureAt = 0L
    internal val screenPictureRun = Runnable {
        screenPictureScheduled = false
        captureScreenPicture()
    }
    private val screenPictureDialogListener: () -> Unit = { scheduleScreenPicture() }
    /** Tests: receives (slot, Drive file name, JPEG bytes) instead of Drive. */
    internal var screenPictureSinkForTest: ((Int, String, ByteArray) -> Unit)? = null
    internal fun submitPhoneStatusBarrierForTest(action: () -> Unit): java.util.concurrent.Future<*> = phoneStatusExecutor.submit(action)
    // "Every screen" set (see ScreenSet): each screen drawn off-screen while the phone is idle, both sizes.
    internal var lastTouchAt = 0L
    internal var screenSetRun: ScreenSetRun? = null
    internal val screenSetStart = Runnable { startScreenSet(force = false) }
    internal val screenSetStep = Runnable { runScreenSetStep() }
    /** Tests: receives the finished set (name, JPEG) instead of Drive. */
    internal var screenSetSinkForTest: ((List<Pair<String, ByteArray>>) -> Unit)? = null
    /** Tests: whether the phone counts as idle (a Robolectric window has no focus or touch history). */
    internal var screenSetIdleForTest: Boolean? = null
    /** Makes the screen with these words (size, screen) fail to draw, as a real drawing error would. */
    internal var screenSetFailForTest: ((String, String) -> Boolean)? = null
    internal fun startScreenSetForTest() = startScreenSet(force = true)
    internal fun screenSetStepsDoneForTest(): Int = screenSetRun?.next ?: 0

    internal class ScreenSetRun(val build: Long, val sizes: List<ScreenSet.Size>, var startedAt: Long) {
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
    internal class SavedScreen(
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
    internal var showIndexIssues = false
    internal var safTreeUri: Uri? = null
    internal var safIndexReport = ""
    internal var safHits = emptyList<Retrieval.Hit>()
    internal var safSearchPerformed = false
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
    internal var deviceIndexReport = ""
    internal val selected = linkedMapOf<String, Recovery.Item>()
    internal val selectedFolders = linkedSetOf<String>()

    internal var pendingListFirst = -1
    internal var pendingListOffset = 0
    internal var pendingScrollY = 0
    internal var uiReady = false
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

    internal fun applyResponsiveMetrics() {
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

    // --- "Every screen" set -------------------------------------------------------------------------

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

    internal fun prioritizedActiveLane(): TaskLane? {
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

    internal fun resumeFinding() {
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

    internal fun showActivitySheet(snapshot: Boolean = false): AlertDialog {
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

    // -------------------------------------------------------------------------
    // Google Drive v3 REST API (sole Google Drive transfer mechanism)
    // -------------------------------------------------------------------------

    internal var driveAuthOverrideForTest: (((String) -> Unit) -> Unit)? = null
    internal var driveClientFactoryForTest: ((String) -> DriveOffload)? = null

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

    internal fun requestNotificationPermissionIfNeeded() {
        if (notifPermissionAsked) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notifPermissionAsked = true
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 972)
        }
    }

    // -------------------------------------------------------------------------
    // Local file management & ordinary Android sharing
    // -------------------------------------------------------------------------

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

    internal fun isLiveDriveBannerInitializedForUi() = ::liveDriveBanner.isInitialized

    companion object {
        /** Behind a drawn dialog, like the dim behind a real one. */
        internal const val SET_BACKDROP = 0xFF07080A.toInt()

        /** The home tile totals this many of the biggest files, whatever the Largest page has loaded. */
        internal const val LARGEST_HOME_COUNT = 160
        const val RESCAN_LABEL = "Rescan storage"
        /** Folders left to list after the launch check above which text search starts without waiting. */
        internal const val EARLY_INDEX_FOLDERS = 200L
        const val RESULT_LINGER_MS = 6_000L
        internal fun duplicateOffloadTargets(members: List<Recovery.Item>, selectedPaths: Set<String>): List<Recovery.Item> {
            val picked = members.filter { it.path in selectedPaths }
            return if (picked.isNotEmpty()) picked else members.drop(1)
        }
    }
}
