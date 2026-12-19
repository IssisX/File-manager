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
    internal val analysisWorker = Executors.newSingleThreadExecutor()
    internal val mutationWorker = Executors.newSingleThreadExecutor()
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
    @Volatile internal var tearingDown = false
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
    internal lateinit var root: LinearLayout
    internal lateinit var header: LinearLayout
    internal lateinit var searchBar: LinearLayout
    internal lateinit var searchToggle: ImageView
    /** Narrow screens keep search behind the header's magnifier until asked for, to give rows the room. */
    internal var searchOpen = false
    internal var searchOpenPage = ""
    internal lateinit var statusStrip: LinearLayout
    internal lateinit var statusDivider: View
    internal lateinit var statusSpinner: ProgressBar
    internal lateinit var statusProgress: ProgressBar
    internal lateinit var statusIcon: ImageView
    internal lateinit var status: TextView
    internal lateinit var statusDetail: TextView
    internal var updateActivitySheet: (() -> Unit)? = null
    internal lateinit var cancel: Button
    internal lateinit var title: TextView
    internal lateinit var claudePill: ClaudeUi.Pill
    internal var updateClaudeSheet: (() -> Unit)? = null
    private val claudeMeterListener: () -> Unit = { ui { refreshClaude() } }
    internal val claudeTicker = object : Runnable {
        override fun run() {
            updateClaudeSheet?.invoke()
            if (updateClaudeSheet != null && claudeState().working) resultHandler.postDelayed(this, 1000L)
        }
    }
    internal lateinit var backButton: Button
    internal lateinit var query: EditText
    internal lateinit var scroll: ScrollView
    internal lateinit var normalContent: LinearLayout
    internal lateinit var content: LinearLayout
    internal lateinit var listPanel: LinearLayout
    internal lateinit var listControls: LinearLayout
    internal lateinit var listFooterBar: LinearLayout
    internal var loadingMoreCatalog = false
    internal var revealAfterMore: Set<String>? = null
    internal lateinit var fileList: ListView
    internal lateinit var fileGrid: GridView
    internal lateinit var fileColumns: GridView
    internal lateinit var overflowButton: Button
    internal lateinit var fileAdapter: BaseAdapter
    internal lateinit var gridAdapter: BaseAdapter
    internal lateinit var selectionDivider: View
    internal lateinit var selectionBar: LinearLayout
    internal lateinit var selectionLabel: TextView
    internal lateinit var navBar: LinearLayout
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
    internal var statusUsesAi = false
    // A finished result ("Deleted 3 of 3 files…") shows in the strip for a moment, then lives on in Activity.
    internal var lastResult: Pair<String, Long>? = null
    internal val resultHandler = android.os.Handler(android.os.Looper.getMainLooper())
    internal val clearResult = Runnable { if (statusMessage.isNotBlank() && statusMessage == lastResult?.first) setStatus("") }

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
    internal val tabs = linkedMapOf<String, Button>()
    internal val taskGatedPages = setOf("Goals", "Copies", "Cleanup", "Index", "Home")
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
    internal var draftQuery = ""
    internal var renderedPage: String? = null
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

    internal fun granted() = Environment.isExternalStorageManager()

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
        if (!isContentInitializedForUi()) return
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

    internal var claudeTaskStartedAt: Long? = null

    internal data class ActivityJob(
        val title: String,
        val detail: String,
        val actionLabel: String?,
        val action: (() -> Unit)?
    )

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
        if (isClaudePillInitializedForUi()) claudePill.stop()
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

    internal fun isContentInitializedForUi() = ::content.isInitialized
    internal fun isOverflowButtonInitializedForUi() = ::overflowButton.isInitialized
    internal fun isStatusStripInitializedForUi() = ::statusStrip.isInitialized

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
