package com.issisx.filemanager

import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.ceil

/**
 * Local-first, cross-directory goal planner that translates natural-language objectives into
 * editable organization and storage recovery plans, consolidates multi-batch Claude analyses,
 * and persists reusable file intelligence in [GoalPlanStore].
 */
object GoalPlanner {
    /**
     * The size and time a plan action guards with. The file list can hold Android's media-index
     * values (times rounded to whole seconds), which never match the file itself, so every move
     * would stop with "File changed". Record what the file really is when the plan is made;
     * a file edited after that is still caught when the plan is applied.
     */
    internal fun withLiveMeta(item: Recovery.Item): Recovery.Item =
        liveMeta(item).let { (b, m) -> if (b == item.bytes && m == item.modified) item else item.copy(bytes = b, modified = m) }

    internal fun liveMeta(item: Recovery.Item): Pair<Long, Long> = try {
        val a = java.nio.file.Files.readAttributes(
            item.file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS
        )
        if (a.isRegularFile) a.size() to a.lastModifiedTime().toMillis() else item.bytes to item.modified
    } catch (_: Exception) {
        item.bytes to item.modified
    }


    const val DEFAULT_AI_BATCH_SIZE = 60
    private const val MAX_LOCAL_EXCERPT_FILES = 30
    private const val MAX_LOCAL_TEXT_BYTES = 64L * 1024L
    private const val MAX_PLAN_CANDIDATES = 240

    private val PLAIN_TEXT_EXTS = setOf(
        "txt", "md", "markdown", "csv", "tsv", "json", "xml", "yaml", "yml",
        "log", "ini", "cfg", "conf", "kt", "java", "py", "js", "ts", "html", "htm", "sql"
    )
    private val DOC_EXTS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "rtf", "odt", "epub"
    )
    private val IMAGE_EXTS = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng", "raw", "tif", "tiff"
    )
    private val VIDEO_EXTS = setOf(
        "mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp", "ts", "mts"
    )
    private val AUDIO_EXTS = setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus")
    private val ARCHIVE_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "xz", "bz2", "iso", "zst")
    private val INSTALLER_EXTS = setOf("apk", "apks", "xapk", "aab")

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "into", "onto", "your", "have",
        "files", "file", "folder", "folders", "directory", "directories", "storage", "device",
        "please", "help", "find", "show", "make", "sort", "group", "organize", "organise",
        "clean", "cleanup", "free", "recover", "space", "move", "put", "all", "old", "big",
        "large", "related", "across", "everything", "stuff", "things", "keep", "safe", "safely",
        "want", "need", "my", "me", "up", "out", "off", "to", "in", "on", "of", "by", "at", "as",
        // Quantity and age fillers ("my many old ... folders") are never part of a project's name.
        "many", "some", "several", "every", "each", "these", "those", "various", "lots", "lot",
        "bunch", "previous", "former", "ones", "any", "who", "what"
    )

    enum class GoalMode {
        ORGANIZE,
        RECOVER_SPACE,
        ARCHIVE_DRIVE,
        HYBRID
    }

    data class GoalIntent(
        val rawGoal: String,
        val mode: GoalMode,
        val wantsDuplicates: Boolean,
        val duplicateOnly: Boolean,
        val wantsCleanup: Boolean,
        val wantsOffload: Boolean,
        val wantsOrganize: Boolean,
        val explicitTargetDir: String,
        val keywords: Set<String>,
        val typeFilters: Set<String>,
        val namedSubjects: List<String>,
        val categoryAlternatives: Boolean,
        val removeRequested: Boolean,
        val broadRecovery: Boolean,
        val exclusiveScope: Boolean,
        val exclusions: List<String>,
        /** The goal asks for whole folders ("my project folders", "just the folders"), not the files in them. */
        val wantsFolders: Boolean = false
    ) {
        val hasSubject: Boolean get() = namedSubjects.isNotEmpty() || keywords.isNotEmpty() || typeFilters.isNotEmpty()
        val restrictedScope: Boolean get() = exclusiveScope || namedSubjects.isNotEmpty() || exclusions.isNotEmpty()

        /** Each named subject's words, worked out once per goal instead of once per file. */
        internal val subjectTargets: List<List<String>> by lazy {
            namedSubjects.map { subjectTokens(it) }.filter { it.isNotEmpty() }
        }
        internal val joinedTargets: List<String> by lazy { subjectTargets.map { it.joinToString("") } }

        /**
         * The keyword forms the matcher compares, if all are plain ASCII words (else null, no shortcut).
         * A token that matches one starts with it, so text without it as a substring can't match.
         */
        internal val keywordNeedles: List<String>? by lazy {
            keywords.map { normalizedTerm(it) }.takeIf { needles -> needles.all { isAsciiWord(it) } }
        }

        /** Same idea for named subjects: every word of a subject appears in text that matches it. */
        internal val subjectNeedles: List<List<String>>? by lazy {
            subjectTargets.takeIf { targets -> targets.all { words -> words.all { isAsciiWord(it) } } }
        }
    }

    private fun isAsciiWord(word: String): Boolean =
        word.isNotEmpty() && word.all { it in 'a'..'z' || it in '0'..'9' }

    /**
     * Exactly `text.contains(needle, ignoreCase = true)` for a lowercase ASCII letters-and-digits
     * [needle], without a Unicode case lookup per character (it runs on every file on the phone).
     * The only non-ASCII characters that equal an ASCII letter ignoring case are İ and ı (i),
     * ſ (s) and the Kelvin sign (k).
     */
    internal fun containsAsciiIgnoreCase(text: String, needle: String): Boolean {
        val n = needle.length
        if (n == 0) return true
        val last = text.length - n
        var i = 0
        while (i <= last) {
            var j = 0
            while (j < n && foldAscii(text[i + j]) == needle[j]) j++
            if (j == n) return true
            i++
        }
        return false
    }

    private fun foldAscii(c: Char): Char = when {
        c in 'A'..'Z' -> c + 32
        c.code < 128 -> c
        c == '\u0130' || c == '\u0131' -> 'i'
        c == '\u017F' -> 's'
        c == '\u212A' -> 'k'
        else -> c
    }

    /**
     * Which of [words] (lowercase ASCII letters and digits, at most 64) each path holds, ignoring case
     * exactly as [containsAsciiIgnoreCase]. Such a word can't run across the "/" before a file's name,
     * and the catalog lists a folder's files together, so each folder's part is checked once and then
     * only the names: a fraction of the work of reading every full path on a big phone.
     */
    private class PathWordScan(private val words: List<String>) {
        private val folded = FoldedText()
        private var folder: String? = null
        private var folderBits = 0L

        fun mask(subset: Collection<String>): Long =
            subset.fold(0L) { acc, word -> words.indexOf(word).let { if (it < 0) acc else acc or (1L shl it) } }

        fun bits(path: String): Long {
            val slash = path.lastIndexOf('/')
            val end = maxOf(slash, 0)
            val last = folder
            if (last == null || last.length != end || !path.regionMatches(0, last, 0, end)) {
                folder = path.substring(0, end)
                folded.load(path, 0, end)
                folderBits = found()
            }
            folded.load(path, slash + 1, path.length)
            return folderBits or found()
        }

        private fun found(): Long {
            var bits = 0L
            words.forEachIndexed { i, word -> if (folded.contains(word)) bits = bits or (1L shl i) }
            return bits
        }
    }

    /** One text folded once (as [foldAscii]) into a reused buffer, for several [contains] lookups. */
    private class FoldedText {
        private var chars = CharArray(256)
        private var length = 0

        fun load(text: String, start: Int = 0, end: Int = text.length) {
            val n = end - start
            if (chars.size < n) chars = CharArray(n * 2)
            for (i in 0 until n) chars[i] = foldAscii(text[start + i])
            length = n
        }

        /** Same answer as [containsAsciiIgnoreCase] on the loaded text, for a lowercase ASCII word. */
        fun contains(word: String): Boolean {
            val n = word.length
            if (n == 0) return true
            val first = word[0]
            val last = length - n
            var i = 0
            while (i <= last) {
                if (chars[i] == first) {
                    var j = 1
                    while (j < n && chars[i + j] == word[j]) j++
                    if (j == n) return true
                }
                i++
            }
            return false
        }
    }

    data class PreparedAiBatch(
        val planId: String,
        val batchIndex: Int,
        val totalBatches: Int,
        val request: Haiku.GoalPlanRequest,
        val batchItems: List<Recovery.Item>,
        val reusedIntelCount: Int,
        val newlyAnalyzedCount: Int,
        val remainingAfterBatch: Int
    )

    private data class TopicRule(
        val topic: String,
        val defaultFolder: String,
        val triggers: Set<String>
    )

    private val TOPIC_RULES = listOf(
        TopicRule(
            topic = "Taxes & Finance",
            defaultFolder = "Documents/Taxes & Finance",
            triggers = setOf("tax", "taxes", "w2", "1099", "irs", "invoice", "invoices", "receipt", "receipts", "statement", "bank", "budget", "expense", "expenses", "billing", "payroll")
        ),
        TopicRule(
            topic = "Travel & Trips",
            defaultFolder = "Documents/Travel",
            triggers = setOf("travel", "trip", "flight", "hotel", "boarding", "itinerary", "passport", "visa", "vacation", "airbnb", "ticket", "tickets")
        ),
        TopicRule(
            topic = "Work & Projects",
            defaultFolder = "Documents/Work & Projects",
            triggers = setOf("project", "proposal", "contract", "agreement", "client", "meeting", "notes", "report", "deck", "presentation", "resume", "cv", "work", "roadmap", "spec")
        ),
        TopicRule(
            topic = "Medical & Insurance",
            defaultFolder = "Documents/Medical & Insurance",
            triggers = setOf("medical", "health", "doctor", "clinic", "hospital", "insurance", "policy", "claim", "prescription", "dental", "lab")
        ),
        TopicRule(
            topic = "School & Study",
            defaultFolder = "Documents/Study",
            triggers = setOf("study", "course", "lecture", "syllabus", "homework", "assignment", "exam", "school", "university", "college", "class", "textbook")
        ),
        TopicRule(
            topic = "Screenshots",
            defaultFolder = "Pictures/Screenshots Archive",
            triggers = setOf("screenshot", "screenshots", "screen", "capture")
        )
    )

    fun parseIntent(goalText: String): GoalIntent {
        val trimmed = goalText.trim()
        // Ignore an enclosing quotation pair when the goal itself quotes a project name.
        val goal = if (trimmed.startsWith('"') && trimmed.endsWith('"') && trimmed.count { it == '"' } >= 4)
            trimmed.substring(1, trimmed.length - 1) else trimmed
        // Locate constraints outside quoted names, then preserve their actual operands.
        val masked = QUOTED_SUBJECT.replace(goal) { " ".repeat(it.value.length) }
        val markers = Regex("""(?i)\b(?:no other|exclude|except|without touching)\b""").findAll(masked).toList()
        val exclusiveScope = markers.any { it.value.equals("no other", ignoreCase = true) }
        val exclusions = markers.mapIndexedNotNull { idx, marker ->
            if (marker.value.equals("no other", ignoreCase = true)) null
            else goal.substring(marker.range.last + 1, markers.getOrNull(idx + 1)?.range?.first ?: goal.length)
                .trim().trimEnd('.', ',', ';', '!', '?')
        }.flatMap { clause ->
            clause.split(Regex("""(?i)\s*,\s*|\s+\band\b\s+""")).map { it.trim().trimEnd('.', ',', ';', '!', '?') }
        }
        val positive = goal.substring(0, markers.firstOrNull()?.range?.first ?: goal.length).trim()
        // Extract the destination exactly once, preserving its spelling and excluding it from discovery.
        val destination = DESTINATION_PATTERN.find(positive)
        val rawDestination = destination?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
            .orEmpty().trim().trimEnd('.', ',', ';', '!', '?')
        val targetIsDrive = rawDestination.equals("google drive", ignoreCase = true) || rawDestination.equals("drive", ignoreCase = true)
        val explicitTarget = if (targetIsDrive) "" else Haiku.sanitizeRelativeTargetDir(rawDestination)
        val subjectText = if (destination == null) positive else positive.replaceRange(destination.range, " ")
        val quotedSubjects = QUOTED_SUBJECT.findAll(subjectText)
            .map { it.groupValues.drop(1).first { part -> part.isNotBlank() }.trim() }.filter { it.isNotBlank() }.toList()
        // A project called "Backup Copies" must not itself trigger a backup or duplicate operation.
        val operationText = QUOTED_SUBJECT.replace(subjectText, " ").lowercase(Locale.ROOT)
        val allTokens = Retrieval.tokens(operationText)

        val duplicateWords = setOf("duplicate", "duplicates", "copy", "copies", "redundant", "dedup", "deduplicate")
        val wantsDuplicates = allTokens.any { it in duplicateWords }
        // Deletion/cleanup language in a duplicate request refers to duplicate copies, not arbitrary files.
        // Only a separate organization/archive operation can widen discovery; heuristic deletes are never preselected.
        val otherOperationWords = setOf("organize", "organise", "consolidate", "move", "rename", "archive", "offload", "upload")
        val duplicateOnly = wantsDuplicates && !operationText.split(Regex("""\b(?:and|also|then)\b|;""")).any { clause ->
            val words = Retrieval.tokens(clause)
            words.none { it in duplicateWords } && words.any { it in otherOperationWords }
        }
        val wantsOffload = targetIsDrive || allTokens.any { it in setOf("drive", "cloud", "offload", "archive", "backup", "backups", "upload") } ||
            operationText.contains("back up")
        val wantsCleanup = wantsDuplicates || allTokens.any {
            it in setOf("clean", "cleanup", "free", "recover", "space", "storage", "large", "big", "huge", "delete", "remove", "installer", "installers", "apk", "apks", "temp", "cache", "clutter", "junk", "unused", "old")
        }
        val wantsOrganize = allTokens.any {
            it in setOf("organize", "organise", "group", "sort", "consolidate", "collect", "move", "gather", "file", "categorize", "tidy", "rename", "folder", "folders")
        } || explicitTarget.isNotEmpty() || operationText.contains(" by ")

        val mode = when {
            wantsOffload && (!wantsOrganize || targetIsDrive) -> GoalMode.ARCHIVE_DRIVE
            wantsCleanup && wantsOrganize -> GoalMode.HYBRID
            wantsCleanup -> GoalMode.RECOVER_SPACE
            else -> GoalMode.ORGANIZE
        }

        val typeFilters = mutableSetOf<String>()
        if (allTokens.any { it in setOf("pdf", "pdfs", "doc", "docs", "document", "documents", "paperwork", "receipt", "receipts", "invoice", "invoices", "tax", "taxes", "contract", "contracts") }) {
            typeFilters.add("docs")
        }
        if (allTokens.any { it in setOf("photo", "photos", "image", "images", "picture", "pictures", "screenshot", "screenshots") }) {
            typeFilters.add("images")
        }
        if (allTokens.any { it in setOf("video", "videos", "movie", "movies", "recording", "recordings", "clip", "clips") }) {
            typeFilters.add("videos")
        }
        if (allTokens.any { it in setOf("audio", "music", "podcast", "podcasts", "voice", "mp3") }) {
            typeFilters.add("audio")
        }
        if (allTokens.any { it in setOf("archive", "archives", "zip", "zips", "tar", "compressed", "backup", "backups") }) {
            typeFilters.add("archives")
        }
        if (allTokens.any { it in setOf("apk", "apks", "installer", "installers", "package", "packages") }) {
            typeFilters.add("installers")
        }
        if (allTokens.any { it in setOf("download", "downloads") }) {
            typeFilters.add("downloads")
        }

        val removeRequested = Regex("""\b(?:delete|remove|discard|trash|get rid of)\b""").containsMatchIn(operationText)
        // Operations, file kinds and age qualifiers must not masquerade as a subject.
        val generic = setOf("gather", "collect", "consolidate", "review", "search", "locate", "delete", "remove", "discard", "trash", "get", "rid", "them", "project", "projects", "older", "archive", "archival", "offload", "upload", "backup", "backups", "cloud", "google", "drive", "duplicate", "duplicates", "copy", "copies", "exact", "redundant", "dedup", "deduplicate", "extras", "extra", "documents", "document", "docs", "doc", "pdf", "pdfs", "photo", "photos", "image", "images", "picture", "pictures", "video", "videos", "movie", "movies", "audio", "music", "apk", "apks", "installer", "installers", "downloads", "download", "zip", "zips", "archives", "material", "media", "gb", "mb", "tb", "safely", "also", "then", "other", "only", "no",
            // Words around the ask ("don't show all individual files, just the folders") are not the subject.
            "don", "dont", "doesn", "didn", "just", "individual", "individually", "single", "separate")
        val keywords = if (quotedSubjects.isNotEmpty()) quotedSubjects.flatMap { subjectTokens(it) }.toSet()
            else subjectTokens(subjectText).filter { it.length >= 2 && it !in STOP_WORDS && it !in generic && it != "or" && !it.all(Char::isDigit) }.toSet()
        // Unquoted project names have the same scope as quoted ones. Do not infer a global
        // cleanup request simply because the user omitted punctuation.
        val namedCue = exclusiveScope || allTokens.any { it == "project" || it == "projects" } ||
            Regex("""\bONLY\b""").containsMatchIn(subjectText)
        // A capitalized multi-word name ("Financial Watchdog") is the project, not the words around it.
        val properNames = if (quotedSubjects.isEmpty() && namedCue) properNameRuns(subjectText) else emptyList()
        val namedSubjects = if (quotedSubjects.isNotEmpty()) quotedSubjects
            else if (properNames.isNotEmpty()) properNames
            else if (keywords.isNotEmpty() && namedCue)
                listOf(keywords.joinToString(" "))
            else emptyList()
        // Explicit category lists are alternatives, unlike the words of a project name.
        val categoryTerms = setOf("tax", "invoice", "receipt", "statement", "contract", "expense", "budget", "ticket")
        val categoryAlternatives = namedSubjects.isEmpty() && keywords.size > 1 &&
            keywords.all { normalizedTerm(it) in categoryTerms } &&
            Regex("""(?i)[,;]|\b(?:and|or)\b""").containsMatchIn(subjectText)
        val broadRecovery = namedSubjects.isEmpty() && keywords.isEmpty() && typeFilters.isEmpty() &&
            Regex("""\b(?:free|recover|reclaim|cleanup|clean up)\b""").containsMatchIn(operationText)
        val wantsFolders = asksForFolders(operationText)

        return GoalIntent(
            rawGoal = goalText.trim(),
            mode = mode,
            wantsDuplicates = wantsDuplicates,
            duplicateOnly = duplicateOnly,
            wantsCleanup = wantsCleanup,
            wantsOffload = wantsOffload,
            wantsOrganize = wantsOrganize,
            explicitTargetDir = explicitTarget,
            keywords = keywords,
            typeFilters = typeFilters,
            namedSubjects = namedSubjects,
            categoryAlternatives = categoryAlternatives,
            removeRequested = removeRequested,
            broadRecovery = broadRecovery,
            exclusiveScope = exclusiveScope,
            exclusions = exclusions,
            wantsFolders = wantsFolders
        )
    }

    private val FOLDER_WORD = Regex("""\b(?:folders?|directories|directory)\b""")

    /** A preposition in front of "folder(s)" makes it where files are, not the thing asked for. */
    private val FOLDER_PLACE_WORDS = setOf(
        "across", "into", "in", "to", "by", "per", "from", "between", "throughout", "within", "inside",
        "under", "on", "at", "multiple", "different", "various", "separate", "other", "each", "every"
    )

    /** Verbs that start the phrase in front of "folders"; the walk back stops there. "all", "of", "my", "and" do not. */
    private val FOLDER_PHRASE_STOP = setOf(
        "find", "show", "list", "delete", "remove", "trash", "get", "gather", "collect", "locate", "clean",
        "move", "archive", "upload", "offload", "open", "review", "search", "see", "view", "check", "look",
        "keep", "pull", "bring", "organize", "organise", "sort", "tidy"
    )

    /**
     * True when the goal asks for folders themselves: "my project folders", "just the folders",
     * "show the X directories". A place is not the ask: "files in the Work folder", "move them to the
     * Taxes folder", "screenshots from my WhatsApp folders", "across folders". A goal whose object is
     * files ("find X files ... folder") stays a file goal unless it says not to show the files.
     */
    internal fun asksForFolders(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        val justFolders = Regex("""\b(?:just|only)\s+(?:the\s+|my\s+)?(?:folders?|directories)\b""").containsMatchIn(lower)
        val filesRefused = Regex("""\b(?:not|don['’]?t|do not|no|never|without)\b(?:\W+\w+){0,3}?\W+(?:individual\s+)?files\b""").containsMatchIn(lower)
        val filesAsked = Regex("""\bfiles\b""").containsMatchIn(lower) && !filesRefused
        if (filesAsked && !justFolders) return false
        if (justFolders) return true
        return FOLDER_WORD.findAll(lower).any { m ->
            // Walk back over the phrase ("all of my old X project folders") within this clause; a place
            // word anywhere in it ("in all my folders", "in my Camera and Screenshots folders") makes it a place.
            // Commas stay inside the phrase ("in my Camera, WhatsApp and Telegram folders"); verbs end it.
            val clause = lower.substring(0, m.range.first).split(Regex("""[;.!?:]""")).last()
            val words = Regex("""[\p{L}\p{N}'’]+""").findAll(clause).map { it.value }.toList()
            // One folder counts only as "the X project folder"; any other singular folder is a named place.
            if ((m.value == "folder" || m.value == "directory") && words.lastOrNull() !in setOf("project", "projects")) return@any false
            var i = words.lastIndex
            var steps = 0
            while (i >= 0 && steps < 8 && words[i] !in FOLDER_PHRASE_STOP) {
                // "to see …" is an infinitive, not a place.
                if (words[i] in FOLDER_PLACE_WORDS && !(words[i] == "to" && words.getOrNull(i + 1) in FOLDER_PHRASE_STOP)) return@any false
                i--; steps++
            }
            true
        }
    }

    private val CAPITALIZED_RUN = Regex("""(?<![\p{L}\p{N}])[A-Z][a-z0-9][\p{L}\p{N}]*(?:[ _-]+[A-Z][a-z0-9][\p{L}\p{N}]*)+""")

    /** Runs of two or more Capitalized words, e.g. "Financial Watchdog"; shouting words like ONLY never join a run. */
    internal fun properNameRuns(text: String): List<String> =
        CAPITALIZED_RUN.findAll(text).mapNotNull { match ->
            val words = match.value.trim().split(Regex("""[ _-]+""")).toMutableList()
            while (words.isNotEmpty() && words.first().lowercase(Locale.ROOT).let { it in STOP_WORDS || it in NAME_EDGE_WORDS }) words.removeAt(0)
            // "Financial Watchdog Documents": the trailing file kind is what to look for, not part of the name.
            while (words.isNotEmpty() && words.last().lowercase(Locale.ROOT).let { it in STOP_WORDS || it in NAME_EDGE_WORDS || it in CATEGORY_WORDS }) words.removeAt(words.lastIndex)
            // A run made only of file kinds ("Old Photos") names no project.
            if (words.all { it.lowercase(Locale.ROOT) in CATEGORY_WORDS }) return@mapNotNull null
            words.joinToString(" ").takeIf { it.isNotBlank() }
        }.filterNot { it.equals("Google Drive", ignoreCase = true) || it.equals("My Drive", ignoreCase = true) || it.equals("Drive", ignoreCase = true) }
            .distinct().toList()

    /** File kinds that end a capitalized run ("… Documents") without being part of the name. */
    private val CATEGORY_WORDS = setOf("documents", "document", "docs", "doc", "pdf", "pdfs", "photo", "photos", "image", "images",
        "picture", "pictures", "video", "videos", "movie", "movies", "audio", "music", "apk", "apks", "downloads", "download",
        "zip", "zips", "archives", "files", "file", "folder", "folders", "media", "screenshots", "receipts", "notes")

    /** Verbs and container words that start or end a capitalized run without being part of the name. */
    private val NAME_EDGE_WORDS = setOf("gather", "collect", "consolidate", "review", "search", "locate", "delete", "remove",
        "discard", "trash", "get", "archive", "offload", "upload", "backup", "back", "project", "projects", "only", "just",
        "list", "open", "copy", "send", "save")

    private val WORD_TOKEN_REGEX = Regex("""[\p{L}\p{N}]+""")
    private val CAMEL_SPLIT_REGEX = Regex("""([a-z0-9])([A-Z])""")

    private fun checkActive() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
    }

    internal fun subjectTokens(text: String): List<String> {
        val len = text.length
        if (len == 0) return emptyList()
        for (i in 0 until len) {
            if (text[i].code >= 128) {
                return WORD_TOKEN_REGEX.findAll(CAMEL_SPLIT_REGEX.replace(text, "$1 $2").lowercase(Locale.ROOT))
                    .map { it.value }.toList()
            }
        }
        val out = ArrayList<String>(8)
        val sb = StringBuilder(24)
        var prevChar = '\u0000'

        fun flush() {
            if (sb.isNotEmpty()) {
                out.add(sb.toString())
                sb.setLength(0)
            }
        }

        for (i in 0 until len) {
            val ch = text[i]
            if (ch in 'a'..'z' || ch in '0'..'9') {
                sb.append(ch)
            } else if (ch in 'A'..'Z') {
                if (sb.isNotEmpty() && (prevChar in 'a'..'z' || prevChar in '0'..'9')) {
                    flush()
                }
                sb.append((ch.code + 32).toChar())
            } else {
                flush()
            }
            prevChar = ch
        }
        flush()
        return out
    }

    private fun fastExtensionLower(path: String): String {
        val slash = path.lastIndexOf('/')
        val dot = path.lastIndexOf('.')
        if (dot <= slash + 1 || dot >= path.length - 1) return ""
        return path.substring(dot + 1).lowercase(Locale.ROOT)
    }

    private fun containsTokenSequence(words: List<String>, target: List<String>, joinedTarget: String): Boolean {
        val tSize = target.size
        if (tSize == 0 || words.isEmpty()) return false
        if (words.size >= tSize) {
            val maxStart = words.size - tSize
            for (start in 0..maxStart) {
                var allMatch = true
                for (j in 0 until tSize) {
                    if (words[start + j] != target[j]) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) return true
            }
        }
        for (w in words) {
            if (w == joinedTarget) return true
        }
        return false
    }

    private fun normalizedTerm(term: String): String = when {
        term == "taxes" -> "tax"
        term.length > 4 && term.endsWith("s") -> term.dropLast(1)
        else -> term
    }

    private val QUOTED_SUBJECT = Regex(""""([^"]+)"|“([^”]+)”|(?<![\p{L}\p{N}])'([^']+)'|‘([^’]+)’""")
    private val DESTINATION_PATTERN = Regex(
        """(?i)\b(?:into|to folder|in folder|move to)\s+(?:"([^"]+)"|“([^”]+)”|'([^']+)'|([A-Za-z0-9 _./-]{2,80}?)(?=\s+(?:and|also|then|for|from|before|after|without|with)\b|[;,!?]|\.$|$))"""
    )

    internal fun matchesNamedSubject(intent: GoalIntent, vararg evidence: String): Boolean {
        val targets = intent.subjectTargets
        if (targets.isEmpty()) return false
        val joinedTargets = intent.joinedTargets
        val needles = intent.subjectNeedles
        return evidence.any { field ->
            if (field.isEmpty()) return@any false
            // Most files hold none of the subject's words: skip splitting their text into words.
            if (needles != null && needles.none { words -> words.all { containsAsciiIgnoreCase(field, it) } }) return@any false
            val words = subjectTokens(field)
            if (words.isEmpty()) return@any false
            for (idx in targets.indices) {
                if (containsTokenSequence(words, targets[idx], joinedTargets[idx])) return@any true
            }
            false
        }
    }

    private fun matchesSubject(intent: GoalIntent, vararg evidence: String): Boolean {
        if (intent.namedSubjects.isNotEmpty()) return matchesNamedSubject(intent, *evidence)
        if (intent.keywords.isEmpty()) return false
        // Most files hold none of the keywords: skip splitting their text into words.
        intent.keywordNeedles?.let { needles ->
            fun present(needle: String) = evidence.any { containsAsciiIgnoreCase(it, needle) }
            val possible = if (intent.categoryAlternatives) needles.any(::present) else needles.all(::present)
            if (!possible) return false
        }
        val words = HashSet<String>(16)
        for (field in evidence) {
            if (field.isEmpty()) continue
            for (tok in subjectTokens(field)) {
                words.add(normalizedTerm(tok))
            }
        }
        return if (intent.categoryAlternatives) intent.keywords.any { normalizedTerm(it) in words }
            else intent.keywords.all { normalizedTerm(it) in words }
    }

    /**
     * The same scope gate is used for local candidates, the paid payload, and mutation.
     * Exclusions are conservative: a missing/unsupported operand does not authorize a file.
     * Archive formats are treated as possible backups when the user says to preserve backups.
     */
    internal fun permitsScope(intent: GoalIntent, item: Recovery.Item, vararg excerpts: String): Boolean {
        val path = item.path
        var cachedPathTokens: List<String>? = null
        fun pathTokens(): List<String> = cachedPathTokens ?: subjectTokens(path).also { cachedPathTokens = it }

        for (clause in intent.exclusions) {
            val terms = subjectTokens(clause).filterNot {
                it in setOf("the", "my", "any", "all", "folder", "folders", "directory", "directories", "file", "files", "project", "projects", "and", "or")
            }
            if (terms.isEmpty()) return false
            if (terms.any { normalizedTerm(it) == "backup" || normalizedTerm(it) == "archive" }) {
                if (fastExtensionLower(path) in ARCHIVE_EXTS ||
                    pathTokens().any {
                        val n = normalizedTerm(it)
                        n == "backup" || n == "archive"
                    }) return false
            }
            val normalized = terms.map(::normalizedTerm)
            val joinedNorm = normalized.joinToString("")
            val pathNorm = pathTokens().map(::normalizedTerm)
            if (containsTokenSequence(pathNorm, normalized, joinedNorm)) return false
            for (ex in excerpts) {
                if (ex.isEmpty()) continue
                val exNorm = subjectTokens(ex).map(::normalizedTerm)
                if (containsTokenSequence(exNorm, normalized, joinedNorm)) return false
            }
        }
        if (!intent.restrictedScope) return true
        return when {
            intent.namedSubjects.isNotEmpty() || intent.keywords.isNotEmpty() -> {
                if (excerpts.isEmpty()) matchesSubject(intent, path)
                else matchesSubject(intent, path, *excerpts)
            }
            intent.typeFilters.isNotEmpty() -> matchesTypeFilter(item, intent.typeFilters)
            else -> !intent.exclusiveScope && (intent.broadRecovery || intent.duplicateOnly)
        }
    }

    // Index chunks are at most 600 characters. Preserve the actual matching evidence in a bounded
    // excerpt instead of truncating away a name near the end of the chunk.
    private fun namedEvidenceExcerpt(intent: GoalIntent, vararg excerpts: String): String =
        excerpts.asSequence().filter { matchesNamedSubject(intent, it) }
            .flatMap { sequenceOf(it.take(500), it.takeLast(500)) }
            .firstOrNull { matchesNamedSubject(intent, it) }.orEmpty()

    /**
     * Local-first ($0) goal analysis. Combines catalog discovery, persisted file intelligence,
     * indexed content & semantic search, fast bounded text reads, duplicate hashing, and cleanup ranking.
     */
    fun buildLocalPlan(
        goalText: String,
        scopeFolder: String,
        storageRoot: File,
        snapshot: Recovery.Snapshot,
        index: Index?,
        store: GoalPlanStore,
        selectedModel: Haiku.ClaudeModel,
        progress: (String) -> Unit = {},
        pendingCatalogDirs: Long = 0L
    ): GoalPlanStore.PlanRecord {
        checkActive()
        val cleanGoal = goalText.trim()
        require(cleanGoal.isNotEmpty()) { "Enter a goal first" }

        val intent = parseIntent(cleanGoal)
        val scope = Recovery.SearchScope(scopeFolder, recursive = true)
        val scopedItems = if (scopeFolder.isEmpty()) snapshot.items else snapshot.items.filter { scope.includes(it.path) }
        val totalCatalogFiles = scopedItems.size

        // Each step names how many files it covers, so a long one doesn't look stuck.
        progress("Checking saved notes on ${WorkStatus.count(totalCatalogFiles.toLong())} files…")
        checkActive()
        val cachedIntel = store.getIntelForItems(scopedItems, if (scopedItems === snapshot.items) snapshot.byPath else null)
        val indexedInScope = if (index != null) {
            try {
                index.sharedIndexedCount(storageRoot, scope)
            } catch (ie: InterruptedException) {
                throw ie
            } catch (_: Exception) {
                0
            }
        } else {
            0
        }
        progress(if (indexedInScope > 0) "Searching the text of ${WorkStatus.count(indexedInScope.toLong())} searchable files…" else "Searching saved file text…")
        checkActive()
        val contentHits = LinkedHashMap<String, Retrieval.Hit>()
        if (index != null && intent.keywords.isNotEmpty()) {
            try {
                // One project name: only text holding all its words can match, so SQLite drops the rest
                // instead of handing back every chunk with any one of them (a minute on a big phone).
                // Split the name the same way the final matcher does ("Phoenix_Ledger", "PhoenixLedger"
                // -> phoenix ledger), or the prefilter would demand a literal token the text never holds.
                val nameWords = intent.namedSubjects.singleOrNull()?.let { subjectTokens(it) }.orEmpty()
                val oneName = nameWords.isNotEmpty()
                val query = if (oneName) nameWords.joinToString(" ") else intent.keywords.joinToString(" ")
                // Exact named-project scopes only admit literal evidence matches, so skip vector scans there.
                val (hits, _) = index.sharedContentSearch(
                    snapshot = snapshot,
                    query = query,
                    scope = scope,
                    limit = 80,
                    includeSemantic = intent.namedSubjects.isEmpty(),
                    maxSemanticMillis = 2_500L,
                    allTerms = oneName
                )
                for (h in hits) {
                    if (scope.includes(h.path) && !contentHits.containsKey(h.path)) {
                        contentHits[h.path] = h
                    }
                }
            } catch (ie: InterruptedException) {
                throw ie
            } catch (e: VirtualMachineError) {
                throw e
            } catch (_: Throwable) {
                // Content search falls back gracefully if index is empty or permission is absent in unit tests.
            }
        }

        // Prioritize path/content matches first so large scopes (>800 files) never miss relevant cached excerpts.
        checkActive()
        // One pass over every path, each folded to lower case once. It finds the paths that name a keyword
        // (the excerpt and quick-read steps rank by them) and the paths that hold the matcher's word forms:
        // a file whose path holds none, and that has no saved text, can't match the goal's keywords.
        val keywordPaths = HashSet<String>()
        val keywordNeedles = intent.keywordNeedles?.takeIf { intent.namedSubjects.isEmpty() && intent.keywords.isNotEmpty() }
        val pathMayMatch = if (keywordNeedles != null) BooleanArray(scopedItems.size) else null
        if (intent.keywords.isNotEmpty()) {
            val asciiKeywords = intent.keywords.filter(::isAsciiWord)
            val otherKeywords = intent.keywords.filterNot(::isAsciiWord)
            val words = (asciiKeywords + keywordNeedles.orEmpty()).distinct()
            val scan = if (words.size <= 64) PathWordScan(words) else null
            val keywordBits = scan?.mask(asciiKeywords) ?: 0L
            val needleBits = if (keywordNeedles != null) scan?.mask(keywordNeedles) ?: 0L else 0L
            scopedItems.forEachIndexed { idx, item ->
                if ((idx and 255) == 0) checkActive()
                val path = item.path
                val bits = scan?.bits(path) ?: 0L
                val namesKeyword = if (scan != null) (bits and keywordBits) != 0L || otherKeywords.any { path.contains(it, ignoreCase = true) }
                    else intent.keywords.any { if (isAsciiWord(it)) containsAsciiIgnoreCase(path, it) else path.contains(it, ignoreCase = true) }
                if (namesKeyword) keywordPaths.add(path)
                if (pathMayMatch != null && keywordNeedles != null) {
                    pathMayMatch[idx] = when {
                        scan == null -> if (intent.categoryAlternatives) keywordNeedles.any { containsAsciiIgnoreCase(path, it) }
                            else keywordNeedles.all { containsAsciiIgnoreCase(path, it) }
                        intent.categoryAlternatives -> (bits and needleBits) != 0L
                        else -> (bits and needleBits) == needleBits
                    }
                }
            }
        }
        val excerptCandidates = if (scopedItems.size <= 800) {
            scopedItems
        } else {
            val prioritized = ArrayList<Recovery.Item>(800)
            val seen = HashSet<String>(1024)
            for (item in scopedItems) {
                checkActive()
                if (item.path in contentHits || item.path in keywordPaths) {
                    if (seen.add(item.path)) {
                        prioritized.add(item)
                        if (prioritized.size >= 800) break
                    }
                }
            }
            if (prioritized.size < 800) {
                for (item in scopedItems) {
                    if (seen.add(item.path)) {
                        prioritized.add(item)
                        if (prioritized.size >= 800) break
                    }
                }
            }
            prioritized
        }
        val cachedExcerpts = try {
            index?.cachedExcerpts(storageRoot, excerptCandidates, maxChars = 500).orEmpty()
        } catch (ie: InterruptedException) {
            throw ie
        } catch (_: Exception) {
            emptyMap()
        }

        // Fast bounded local text sniff for unindexed small plain-text files so local planning works even with incomplete indexes.
        val localExcerpts = HashMap<String, String>(cachedExcerpts)
        // Only reuse actual excerpts, never a previous goal's inferred topic or summary as proof.
        cachedIntel.forEach { (path, intel) ->
            if (intel.excerpt.isNotBlank()) localExcerpts.putIfAbsent(path, intel.excerpt)
        }
        // Size first: it is a plain number, and rules out most files before any text work.
        val sniffCandidates = scopedItems.filter { item ->
            item.bytes in 1L..MAX_LOCAL_TEXT_BYTES &&
                item.file.extension.lowercase(Locale.ROOT) in PLAIN_TEXT_EXTS &&
                !localExcerpts.containsKey(item.path)
        }.sortedWith(
            compareByDescending<Recovery.Item> { it.path in keywordPaths }.thenByDescending { it.modified }
        )
        var quickReadCount = 0
        for (item in sniffCandidates) {
            checkActive()
            if (quickReadCount >= MAX_LOCAL_EXCERPT_FILES) break
            val snippet = readSmallTextSnippet(item.file)
            if (snippet.isNotBlank()) {
                localExcerpts[item.path] = snippet
                quickReadCount++
            }
        }

        progress("Matching ${WorkStatus.count(totalCatalogFiles.toLong())} files to your goal…")
        fun subjectMatches(item: Recovery.Item): Boolean {
            val excerpt = localExcerpts[item.path].orEmpty()
            val hitText = contentHits[item.path]?.text.orEmpty()
            if (!permitsScope(intent, item, excerpt, hitText)) return false
            return when {
                intent.namedSubjects.isNotEmpty() || intent.keywords.isNotEmpty() ->
                    matchesSubject(intent, item.path, excerpt, hitText)
                else -> matchesTypeFilter(item, intent.typeFilters)
            }
        }
        val relevantPaths = HashSet<String>()
        // The same files in catalog order, so later steps visit only these instead of every file again.
        val relevantItems = ArrayList<Recovery.Item>()
        scopedItems.forEachIndexed { idx, item ->
            if ((idx and 255) == 0) checkActive()
            // Its path can't match and there is no text to match: the answer is no without the matcher.
            if (pathMayMatch != null && !pathMayMatch[idx] && item.path !in localExcerpts && item.path !in contentHits) return@forEachIndexed
            if (subjectMatches(item) && relevantPaths.add(item.path)) relevantItems.add(item)
        }

        if (isFolderGoal(intent)) {
            progress("Finding matching folders…")
            return buildFolderPlan(
                cleanGoal, scopeFolder, intent, scopedItems, relevantPaths, selectedModel, store,
                indexedInScope.coerceAtMost(totalCatalogFiles), pendingCatalogDirs
            )
        }

        // Exact duplicates are a separate operation, not a fallback for a failed project search.
        val duplicateGroups = if (intent.wantsDuplicates || intent.broadRecovery) {
            progress("Checking exact duplicate copies…")
            checkActive()
            val minBytes = if (intent.wantsDuplicates) 1L else 1024L * 1024L
            val duplicateItems = if (intent.hasSubject) scopedItems.filter { it.path in relevantPaths }
                else scopedItems.filter { permitsScope(intent, it, localExcerpts[it.path].orEmpty()) }
            val subSnap = Recovery.Snapshot(snapshot.root, duplicateItems, snapshot.skipped, 0L)
            try {
                Recovery.duplicates(subSnap, minBytes = minBytes, progress = progress).groups
            } catch (ie: InterruptedException) {
                throw ie
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }

        progress("Analyzing cross-folder relationships…")
        checkActive()
        val planId = UUID.randomUUID().toString()
        val actions = ArrayList<GoalPlanStore.PlanAction>()
        val assignedPaths = HashSet<String>()
        val newLocalIntel = ArrayList<GoalPlanStore.FileIntel>()

        fun intelEvidence(item: Recovery.Item): Triple<String, String, Boolean> {
            val hit = contentHits[item.path]
            val intel = cachedIntel[item.path]
            val localExcerpt = localExcerpts[item.path].orEmpty()
            val excerpt = if (intent.namedSubjects.isNotEmpty())
                namedEvidenceExcerpt(intent, localExcerpt, hit?.text.orEmpty())
                    .ifBlank { localExcerpt.ifBlank { hit?.text.orEmpty().take(500) } }
            else localExcerpt.ifBlank { hit?.text.orEmpty().take(500) }
            val hasContent = hit != null || excerpt.isNotBlank()
            val evidenceSrc = when {
                hit != null && hit.semantic != null -> "semantic+content"
                hit != null -> "indexed_content"
                intel != null && intel.modelUsed != "local" -> "reused_ai_intel"
                excerpt.isNotBlank() -> "local_text"
                else -> "filename_metadata"
            }
            return Triple(evidenceSrc, excerpt, hasContent)
        }

        // 1. Exact duplicate groups (highest confidence savings across directories)
        if (duplicateGroups.isNotEmpty()) {
            for (group in duplicateGroups.take(25)) {
                val sorted = group.members.sortedWith(
                    compareBy<Recovery.Item> {
                        val p = it.path.lowercase(Locale.ROOT)
                        when {
                            p.startsWith("download/") || p.contains("/copy") -> 2
                            p.startsWith("documents/") || p.startsWith("dcim/") || p.startsWith("pictures/") -> 0
                            else -> 1
                        }
                    }.thenBy { it.path.length }.thenBy { it.path }
                )
                val keep = sorted.first()
                // Reserve the retained copy so later topic/cleanup passes can never propose deleting or moving it.
                assignedPaths.add(keep.path)
                for (dup in sorted.drop(1)) {
                    if (!assignedPaths.add(dup.path)) continue
                    actions.add(
                        GoalPlanStore.PlanAction(
                            planId = planId,
                            ordinal = actions.size,
                            title = "Exact duplicate of ${keep.file.name}",
                            actionType = GoalPlanStore.ActionType.DELETE,
                            targetDir = "",
                            newName = "",
                            topic = "Duplicate copies",
                            projectTag = "duplicates",
                            sourcePath = dup.path,
                            sourceBytes = liveMeta(dup).first,
                            sourceModified = liveMeta(dup).second,
                            evidence = "Exact SHA-256 content match with ${keep.path} (identical bytes).",
                            uncertainty = "Verify no app or workflow expects a separate copy in ${dup.path.substringBeforeLast('/', "Internal storage")}.",
                            confidence = GoalPlanStore.Confidence.HIGH,
                            sourceBatch = 0,
                            included = true,
                            keepPath = keep.path,
                            keepBytes = keep.bytes,
                            keepModified = keep.modified,
                            keepSha256 = group.digest
                        )
                    )
                    if (!cachedIntel.containsKey(dup.path)) {
                        newLocalIntel.add(
                            GoalPlanStore.FileIntel(
                                path = dup.path,
                                bytes = liveMeta(dup).first,
                                modified = liveMeta(dup).second,
                                topic = "Duplicate copies",
                                projectTag = "duplicates",
                                category = categoryFor(dup),
                                summary = "Exact duplicate of ${keep.path}",
                                excerpt = localExcerpts[dup.path].orEmpty().take(400),
                                evidenceSource = "sha256_duplicate",
                                uncertainty = "Verify separate folder copy is not needed.",
                                confidence = GoalPlanStore.Confidence.HIGH,
                                modelUsed = "local"
                            )
                        )
                    }
                }
            }
        }

        // 2. Goal-specific & cross-directory topic clusters (combining content, saved intel, and filenames)
        val scoredCandidates = ArrayList<Pair<Recovery.Item, Int>>()
        val candidateReasons = HashMap<String, String>()
        val candidateTopics = HashMap<String, Pair<String, String>>() // path -> (topic, defaultDir)

        for (item in relevantItems) {
            if (intent.duplicateOnly || item.path in assignedPaths) continue
            val lowerPath = item.path.lowercase(Locale.ROOT)
            val lowerName = item.file.name.lowercase(Locale.ROOT)
            val ext = item.file.extension.lowercase(Locale.ROOT)
            val hit = contentHits[item.path]
            val intel = cachedIntel[item.path]
            val excerpt = localExcerpts[item.path].orEmpty()
            val lowerExcerpt = excerpt.lowercase(Locale.ROOT)

            var score = 1 // Subject or requested file type already matched actual evidence.
            // Short, specific reasons only; the generic "matches the goal" is the fallback.
            val reasons = arrayListOf<String>()

            if (hit != null) {
                score += if (hit.semantic != null) 45 else 35
                reasons.add("Matched indexed content (${hit.part})")
            }
            val matchedContentKw = intent.keywords.filter { kw ->
                kw.length >= 3 && lowerExcerpt.contains(kw)
            }
            if (matchedContentKw.isNotEmpty() && hit == null) {
                score += 30 + (matchedContentKw.size * 5).coerceAtMost(15)
                reasons.add("Text inside mentions ${matchedContentKw.take(3).joinToString(", ")}")
            }
            val matchedNameKw = intent.keywords.filter { kw ->
                lowerName.contains(kw) || lowerPath.contains(kw)
            }
            if (matchedNameKw.isNotEmpty()) {
                score += 20 + (matchedNameKw.size * 4).coerceAtMost(12)
                reasons.add("Name matches ${matchedNameKw.take(3).joinToString(", ")}")
            }
            if (matchesTypeFilter(item, intent.typeFilters)) {
                score += 18
                reasons.add("File type: ${categoryFor(item)}")
            }

            // Detect cross-directory topic cluster (from reused intel or content/name topic triggers)
            val detectedTopic = if (intent.namedSubjects.isNotEmpty()) null else detectTopic(item, intel, lowerExcerpt, intent)
            if (detectedTopic != null) {
                candidateTopics[item.path] = detectedTopic
                if (intent.mode == GoalMode.ORGANIZE || intent.mode == GoalMode.HYBRID) {
                    score += 12
                }
            }

            if (score > 0) {
                scoredCandidates.add(item to score)
                candidateReasons[item.path] = reasons.joinToString(" · ").ifBlank { "Matches the requested subject or file type" }
            }
        }

        // Group topic-matched items across directories into cohesive MOVE proposals
        val topicBuckets = LinkedHashMap<String, MutableList<Recovery.Item>>()
        val topicTargets = HashMap<String, String>()
        for ((item, _) in scoredCandidates.sortedByDescending { it.second }) {
            if (item.path in assignedPaths) continue
            val topicPair = candidateTopics[item.path]
            val topicName = intent.namedSubjects.firstOrNull() ?: topicPair?.first ?: if (intent.explicitTargetDir.isNotEmpty() || intent.keywords.isNotEmpty() || intent.typeFilters.isNotEmpty()) {
                defaultGoalTopic(intent)
            } else {
                continue
            }
            val targetDir = intent.explicitTargetDir.ifEmpty { topicPair?.second ?: defaultTargetFolder(topicName, item) }
            topicBuckets.getOrPut(topicName) { mutableListOf() }.add(item)
            topicTargets.putIfAbsent(topicName, targetDir)
        }

        for ((topic, members) in topicBuckets) {
            if (members.isEmpty()) continue
            val targetDir = topicTargets[topic].orEmpty()
            // Count folders over the files actually listed, so the title agrees with the rows under it.
            val shown = members.take(40)
            val dirs = shown.map { it.path.substringBeforeLast('/', "Internal storage") }.toSet()
            val crossDirNote = if (dirs.size > 1) "Found in ${dirs.size} folders. " else ""

            for (item in shown) {
                if (!assignedPaths.add(item.path)) continue
                val (evidenceSrc, excerpt, hasContent) = intelEvidence(item)
                val currentParent = item.path.substringBeforeLast('/', "")
                val alreadyThere = targetDir.isNotEmpty() && currentParent.equals(targetDir, ignoreCase = true)

                val proposedAction = when {
                    intent.removeRequested && intent.hasSubject -> GoalPlanStore.ActionType.DELETE
                    intent.mode == GoalMode.ARCHIVE_DRIVE && item.bytes >= 256L * 1024L -> GoalPlanStore.ActionType.OFFLOAD_DRIVE
                    intent.mode == GoalMode.RECOVER_SPACE && item.file.extension.lowercase(Locale.ROOT) in INSTALLER_EXTS -> GoalPlanStore.ActionType.DELETE
                    intent.mode == GoalMode.RECOVER_SPACE && item.bytes >= 5L * 1024L * 1024L -> GoalPlanStore.ActionType.OFFLOAD_DRIVE
                    targetDir.isNotEmpty() && !alreadyThere -> GoalPlanStore.ActionType.MOVE
                    else -> GoalPlanStore.ActionType.REVIEW_ONLY
                }
                val baseReason = candidateReasons[item.path].orEmpty()
                val evidence = buildString {
                    append(crossDirNote)
                    append(baseReason)
                    if (alreadyThere && proposedAction == GoalPlanStore.ActionType.REVIEW_ONLY) {
                        append(" Already located in /$targetDir.")
                    }
                }.trim()
                val uncertainty = when {
                    proposedAction == GoalPlanStore.ActionType.DELETE ->
                        "A name or content match is not proof it is safe to delete. Check it belongs to this project."
                    proposedAction == GoalPlanStore.ActionType.OFFLOAD_DRIVE ->
                        "Uploads to Drive first; the local file stays until the backup is verified."
                    hasContent ->
                        "Matched by content; links from other apps are not checked."
                    else ->
                        "Matched by name only (content not read yet); check before moving."
                }
                val conf = when {
                    hasContent || cachedIntel[item.path]?.modelUsed?.let { it != "local" } == true -> GoalPlanStore.Confidence.HIGH
                    baseReason.isNotBlank() -> GoalPlanStore.Confidence.MEDIUM
                    else -> GoalPlanStore.Confidence.LOW
                }

                actions.add(
                    GoalPlanStore.PlanAction(
                        planId = planId,
                        ordinal = actions.size,
                        title = if (dirs.size > 1) "$topic (${dirs.size} folders)" else topic,
                        actionType = proposedAction,
                        targetDir = when (proposedAction) {
                            GoalPlanStore.ActionType.MOVE -> targetDir
                            GoalPlanStore.ActionType.OFFLOAD_DRIVE -> topic
                            else -> ""
                        },
                        newName = "",
                        topic = topic,
                        projectTag = slugTag(topic),
                        sourcePath = item.path,
                        sourceBytes = liveMeta(item).first,
                        sourceModified = liveMeta(item).second,
                        evidence = evidence,
                        uncertainty = uncertainty,
                        confidence = conf,
                        sourceBatch = 0,
                        included = proposedAction != GoalPlanStore.ActionType.REVIEW_ONLY &&
                            proposedAction != GoalPlanStore.ActionType.DELETE
                    )
                )
                if (!cachedIntel.containsKey(item.path)) {
                    newLocalIntel.add(
                        GoalPlanStore.FileIntel(
                            path = item.path,
                            bytes = liveMeta(item).first,
                            modified = liveMeta(item).second,
                            topic = topic,
                            projectTag = slugTag(topic),
                            category = categoryFor(item),
                            summary = evidence.take(220),
                            excerpt = excerpt.take(500),
                            evidenceSource = evidenceSrc,
                            uncertainty = uncertainty,
                            confidence = conf,
                            modelUsed = "local"
                        )
                    )
                } else if (intent.namedSubjects.isNotEmpty() && matchesNamedSubject(intent, excerpt) &&
                    !matchesNamedSubject(intent, cachedIntel.getValue(item.path).excerpt)) {
                    // Keep prior classification; update only the actual matching source excerpt.
                    newLocalIntel.add(cachedIntel.getValue(item.path).copy(
                        excerpt = excerpt.take(500), updatedAt = System.currentTimeMillis()
                    ))
                }
            }
        }

        // 3. Space recovery & cleanup ranking (installers, large media, archives, older downloads)
        if (!intent.duplicateOnly && intent.broadRecovery) {
            val remaining = scopedItems.filter { it.path !in assignedPaths && permitsScope(intent, it, localExcerpts[it.path].orEmpty()) }
            val cleanupGroups = Cleanup.rank(remaining)
            for (g in cleanupGroups) {
                if (actions.size >= 80) break
                val titleLower = g.title.lowercase(Locale.ROOT)
                val isOther = titleLower.startsWith("other files")
                if (isOther && actions.isNotEmpty()) continue

                val (actionType, targetDir, conf, unc) = when {
                    titleLower.startsWith("installation packages") -> Quad(
                        if (intent.wantsCleanup) GoalPlanStore.ActionType.DELETE else GoalPlanStore.ActionType.MOVE,
                        if (intent.wantsCleanup) "" else "Documents/Installers",
                        GoalPlanStore.Confidence.MEDIUM,
                        "Installed-app state and whether you need this installer again are not verified."
                    )
                    titleLower.startsWith("large media") || titleLower.startsWith("large files") -> Quad(
                        GoalPlanStore.ActionType.OFFLOAD_DRIVE,
                        "Storage Archive",
                        GoalPlanStore.Confidence.MEDIUM,
                        "Last-opened time is unknown. Uploads to Google Drive first without deleting local copy."
                    )
                    titleLower.startsWith("archives") || titleLower.startsWith("backup-like") -> Quad(
                        if (intent.wantsOffload || intent.wantsCleanup) GoalPlanStore.ActionType.OFFLOAD_DRIVE else GoalPlanStore.ActionType.MOVE,
                        if (intent.wantsOffload || intent.wantsCleanup) "Archives & Backups" else "Documents/Archives",
                        GoalPlanStore.Confidence.MEDIUM,
                        "Compressed or backup-like file may contain unique data; inspect contents before removing."
                    )
                    titleLower.startsWith("older downloads") -> Quad(
                        if (intent.wantsOrganize) GoalPlanStore.ActionType.MOVE else GoalPlanStore.ActionType.REVIEW_ONLY,
                        if (intent.wantsOrganize) "Documents/Older Downloads" else "",
                        GoalPlanStore.Confidence.LOW,
                        "Modified over 180 days ago, but last-opened time and importance are unknown."
                    )
                    titleLower.startsWith("generated-looking") -> Quad(
                        GoalPlanStore.ActionType.REVIEW_ONLY,
                        "",
                        GoalPlanStore.Confidence.LOW,
                        "Directory resembles build output or cache; confirm it can be regenerated before deleting."
                    )
                    else -> Quad(
                        GoalPlanStore.ActionType.REVIEW_ONLY,
                        "",
                        GoalPlanStore.Confidence.LOW,
                        "Metadata-only grouping; refine with Claude or inspect contents for smarter placement."
                    )
                }

                for (item in g.members.take(15)) {
                    if (actions.size >= 80) break
                    if (!assignedPaths.add(item.path)) continue
                    actions.add(
                        GoalPlanStore.PlanAction(
                            planId = planId,
                            ordinal = actions.size,
                            title = g.title,
                            actionType = actionType,
                            targetDir = targetDir,
                            newName = "",
                            topic = g.title.substringBefore(" · "),
                            projectTag = slugTag(g.title.substringBefore(" · ")),
                            sourcePath = item.path,
                            sourceBytes = liveMeta(item).first,
                            sourceModified = liveMeta(item).second,
                            evidence = "Filename/folder heuristic: ${g.reason}",
                            uncertainty = unc,
                            confidence = conf,
                            sourceBatch = 0,
                            included = actionType != GoalPlanStore.ActionType.REVIEW_ONLY &&
                                actionType != GoalPlanStore.ActionType.DELETE
                        )
                    )
                    if (!cachedIntel.containsKey(item.path)) {
                        newLocalIntel.add(
                            GoalPlanStore.FileIntel(
                                path = item.path,
                                bytes = liveMeta(item).first,
                                modified = liveMeta(item).second,
                                topic = g.title.substringBefore(" · "),
                                projectTag = slugTag(g.title.substringBefore(" · ")),
                                category = categoryFor(item),
                                summary = g.reason.take(220),
                                excerpt = localExcerpts[item.path].orEmpty().take(400),
                                evidenceSource = "filename_metadata",
                                uncertainty = unc,
                                confidence = conf,
                                modelUsed = "local"
                            )
                        )
                    }
                }
            }
        }

        if (newLocalIntel.isNotEmpty()) {
            store.saveIntel(newLocalIntel)
        }

        val candidateCount = when {
            intent.duplicateOnly -> actions.size
            intent.namedSubjects.isNotEmpty() -> relevantPaths.size
            else -> scopedItems.size.coerceAtMost(MAX_PLAN_CANDIDATES)
        }
        val batchCount = if (intent.duplicateOnly || candidateCount == 0) 0 else ceil(candidateCount.toDouble() / DEFAULT_AI_BATCH_SIZE).toInt()
        val indexedCount = maxOf(
            indexedInScope.coerceAtMost(totalCatalogFiles),
            // Every key of both maps is a file of this scope, so their union is the count, without
            // looking up each of the phone's files in both maps.
            HashSet<String>(localExcerpts.keys).apply { addAll(contentHits.keys) }.size
        )
        val reusedCount = cachedIntel.size
        val distinctDirs = actions.map { it.sourcePath.substringBeforeLast('/', "") }.toSet().size

        val coverageSummary = buildString {
            append("Local analysis scanned $totalCatalogFiles file(s)")
            if (scopeFolder.isNotEmpty()) append(" in /$scopeFolder")
            append(" · $indexedCount with content text · $reusedCount reused cached intelligence")
            if (distinctDirs > 1) append(" · related files found across $distinctDirs folders")
            if (totalCatalogFiles > actions.size) {
                append(" · ${actions.size} prioritized for this plan")
            }
            if (pendingCatalogDirs > 0L) {
                append(" · folder scan still running ($pendingCatalogDirs pending)")
            }
            if (index != null && indexedInScope < totalCatalogFiles) {
                append(" · content index partial ($indexedInScope/$totalCatalogFiles indexed)")
            }
            append(".")
        }

        val plan = GoalPlanStore.PlanRecord(
            id = planId,
            goalText = cleanGoal,
            scopeFolder = scopeFolder,
            modelId = selectedModel.id,
            usedAi = false,
            status = GoalPlanStore.PlanStatus.READY,
            totalCatalogFiles = totalCatalogFiles,
            candidateFiles = candidateCount,
            analyzedFiles = actions.size,
            indexedFiles = indexedCount,
            reusedIntelFiles = reusedCount,
            batchCount = batchCount,
            batchesCompleted = 0,
            coverageSummary = coverageSummary,
            aiSummary = if (intent.duplicateOnly) "Exact duplicates only ($0); unrelated files are not proposed for changes." else "Local-first plan ($0). Edit any action or optionally refine with Claude.",
            aiUsageSummary = "Local processing only ($0)",
            actions = actions
        )
        store.savePlan(plan)
        return plan
    }

    /** Only the goal's exclusions ("except backups"); the subject is matched on folder names, not here. */
    private fun exclusionsOnly(intent: GoalIntent): GoalIntent = intent.copy(
        exclusiveScope = false, namedSubjects = emptyList(), keywords = emptySet(), typeFilters = emptySet(), broadRecovery = true
    )

    /**
     * The first file, among a folder's live contents, that the goal says to keep ("except backups").
     * Checked right before a whole-folder move or delete, so a file that arrived after the plan was
     * built still stops it. Null when the goal has no exclusions or none applies.
     */
    fun firstExcludedFile(goalText: String, files: List<Recovery.Item>): Recovery.Item? {
        val intent = parseIntent(goalText)
        if (intent.exclusions.isEmpty()) return null
        val only = exclusionsOnly(intent)
        return files.firstOrNull { !permitsScope(only, it) }
    }

    /** The goal asks for whole folders about a subject, so the plan lists folders, not files. */
    fun isFolderGoal(intent: GoalIntent): Boolean =
        intent.wantsFolders && !intent.duplicateOnly && (intent.namedSubjects.isNotEmpty() || intent.keywords.isNotEmpty())

    /** A whole folder found for a folder goal. */
    internal data class FolderFind(
        val path: String,
        val files: Int,
        val bytes: Long,
        val newest: Long,
        val matchedFiles: Int,
        val nameMatch: Boolean
    )

    internal data class FolderSearch(val folders: List<FolderFind>, val looseMatches: Int, val heldBack: Int = 0)

    private const val MAX_FOLDER_RESULTS = 200

    /** Share of a folder's files that must match before a match deeper inside is rolled up into it. */
    private const val ROLLUP_SHARE = 0.10

    /**
     * Finds whole folders for a folder goal, never the files one by one:
     * 1. Folders whose own name matches the subject ("Financial Watchdog", "financial-watchdog-v2",
     *    "FinancialWatchdog_backup"). Only the outermost one is kept; folders inside it are part of it.
     * 2. Folders whose name doesn't match but that hold matching files, rolled up to the outermost
     *    folder where matches are still a real share of what is inside.
     * Folders directly under storage (Download, Documents, DCIM…) are never offered as a whole unless
     * their own name matches. Matching files sitting loose in such a folder are counted, not listed.
     */
    internal fun findFolders(
        intent: GoalIntent,
        scopeFolder: String,
        items: List<Recovery.Item>,
        matchedPaths: Set<String>
    ): FolderSearch {
        val start = if (scopeFolder.isEmpty()) 0 else scopeFolder.length + 1
        val exclusionsOnly = exclusionsOnly(intent)
        val checkExclusions = intent.exclusions.isNotEmpty()
        // dir -> [files, bytes, newest, matched, excluded]
        val stats = HashMap<String, LongArray>(4096)
        for ((n, item) in items.withIndex()) {
            if ((n and 1023) == 0) checkActive()
            val p = item.path
            if (start > 0 && !p.startsWith("$scopeFolder/")) continue
            val matched = p in matchedPaths
            // A file the goal excluded keeps every folder around it from being offered whole.
            val excluded = checkExclusions && !permitsScope(exclusionsOnly, item)
            var slash = p.indexOf('/', start)
            while (slash > 0) {
                val dir = p.substring(0, slash)
                val st = stats.getOrPut(dir) { LongArray(5) }
                st[0]++
                st[1] += item.bytes
                if (item.modified > st[2]) st[2] = item.modified
                if (matched) st[3]++
                if (excluded) st[4]++
                slash = p.indexOf('/', slash + 1)
            }
        }
        fun isProtected(dir: String) = dir == "Android" || dir.startsWith("Android/")
        fun nameMatches(dir: String): Boolean {
            val name = dir.substringAfterLast('/')
            return if (intent.namedSubjects.isNotEmpty()) matchesNamedSubject(intent, name) else matchesSubject(intent, name)
        }
        fun allowed(dir: String): Boolean = !isProtected(dir) && (stats[dir]?.get(4) ?: 0L) == 0L &&
            permitsScope(exclusionsOnly, Recovery.Item(File(dir), "$dir/", 0L, 0L))
        fun parentOf(dir: String): String? = dir.substringBeforeLast('/', "").takeIf { it.isNotEmpty() && it.length >= start }

        // 1. Outermost folders whose own name matches. One holding excluded files is held back; clean
        //    matching folders inside it can still be offered.
        val named = LinkedHashSet<String>()
        var heldBack = 0
        for (dir in stats.keys.sortedBy { it.length }) {
            checkActive()
            if (!nameMatches(dir)) continue
            var up = parentOf(dir)
            var inside = false
            while (up != null) {
                if (up in named) { inside = true; break }
                up = parentOf(up)
            }
            if (inside) continue
            if (allowed(dir)) named.add(dir) else if (!isProtected(dir)) heldBack++
        }
        fun underNamed(path: String): Boolean {
            var dir: String? = path.substringBeforeLast('/', "").takeIf { it.length >= start && it.isNotEmpty() }
            while (dir != null) {
                if (dir in named) return true
                dir = parentOf(dir)
            }
            return false
        }
        // Folders that hold a name-matched folder are never offered whole by contents: that would sweep in
        // everything else beside it.
        val holdsNamed = HashSet<String>()
        for (d in named) {
            var up = parentOf(d)
            while (up != null) { holdsNamed.add(up); up = parentOf(up) }
        }

        // 2. Folders that hold matching files, counting only matches outside the name-matched folders.
        val outsideMatches = HashMap<String, Int>()
        val outside = matchedPaths.filter { (start == 0 || it.startsWith("$scopeFolder/")) && !underNamed(it) }
        for (path in outside) {
            var dir: String? = path.substringBeforeLast('/', "").takeIf { it.length >= start && it.isNotEmpty() }
            while (dir != null) { outsideMatches.merge(dir, 1, Int::plus); dir = parentOf(dir) }
        }
        fun share(dir: String): Double {
            val st = stats[dir] ?: return 0.0
            return (outsideMatches[dir] ?: 0).toDouble() / st[0].toDouble()
        }
        fun contentOk(dir: String) = dir.contains('/') && dir !in holdsNamed && allowed(dir) && share(dir) >= ROLLUP_SHARE
        val contentDirs = LinkedHashSet<String>()
        var loose = 0
        for (path in outside) {
            var dir = path.substringBeforeLast('/', "")
            // Loose: right in the scope or a top-level folder like Download, or too few matches to call it theirs.
            if (dir.length < start || !contentOk(dir)) {
                loose++
                continue
            }
            while (true) {
                val up = parentOf(dir) ?: break
                if (!contentOk(up)) break
                dir = up
            }
            contentDirs.add(dir)
        }
        // A content folder inside another content folder is part of it.
        val contentKept = contentDirs.sortedBy { it.length }.fold(ArrayList<String>()) { acc, d ->
            if (acc.none { d.startsWith("$it/") }) acc.add(d)
            acc
        }

        fun find(dir: String, nameMatch: Boolean): FolderFind? {
            val st = stats[dir] ?: return null
            return FolderFind(dir, st[0].toInt(), st[1], st[2], if (nameMatch) st[3].toInt() else outsideMatches[dir] ?: 0, nameMatch)
        }
        val folders = (named.mapNotNull { find(it, true) }.sortedByDescending { it.bytes } +
            contentKept.mapNotNull { find(it, false) }.sortedByDescending { it.matchedFiles * 1_000_000_000L + it.bytes / 1024L })
            .take(MAX_FOLDER_RESULTS)
        return FolderSearch(folders, loose, heldBack)
    }

    private fun buildFolderPlan(
        cleanGoal: String,
        scopeFolder: String,
        intent: GoalIntent,
        scopedItems: List<Recovery.Item>,
        matchedPaths: Set<String>,
        selectedModel: Haiku.ClaudeModel,
        store: GoalPlanStore,
        indexedCount: Int,
        pendingCatalogDirs: Long
    ): GoalPlanStore.PlanRecord {
        val search = findFolders(intent, scopeFolder, scopedItems, matchedPaths)
        val subject = intent.namedSubjects.firstOrNull() ?: intent.keywords.joinToString(" ")
        val planId = UUID.randomUUID().toString()
        val actions = search.folders.mapIndexed { idx, f ->
            GoalPlanStore.PlanAction(
                planId = planId,
                ordinal = idx,
                title = subject,
                actionType = GoalPlanStore.ActionType.REVIEW_ONLY,
                targetDir = intent.explicitTargetDir,
                newName = "",
                topic = subject,
                projectTag = slugTag(subject),
                sourcePath = f.path,
                sourceBytes = f.bytes,
                sourceModified = f.newest,
                evidence = if (f.nameMatch) "Folder name matches \"$subject\"."
                    else "${f.matchedFiles} of ${f.files} files inside match \"$subject\"; the folder name does not.",
                uncertainty = "A whole folder: everything inside moves or is deleted with it. Nothing changes until you review and confirm.",
                confidence = if (f.nameMatch) GoalPlanStore.Confidence.HIGH else GoalPlanStore.Confidence.MEDIUM,
                sourceBatch = 0,
                included = false,
                folderFiles = f.files.coerceAtLeast(1)
            )
        }
        val folderFiles = search.folders.sumOf { it.files }
        val coverage = buildString {
            append("Searched ${scopedItems.size} file(s)")
            if (scopeFolder.isNotEmpty()) append(" in /$scopeFolder")
            append(" · ${search.folders.size} folder(s) found holding $folderFiles file(s)")
            append(" · ${matchedPaths.size} file(s) match by name or text")
            if (search.looseMatches > 0) append(" · ${search.looseMatches} matching file(s) sit loose, outside any project folder")
            if (pendingCatalogDirs > 0L) append(" · folder scan still running ($pendingCatalogDirs pending)")
            if (indexedCount < scopedItems.size) append(" · text read for $indexedCount so far")
            append(".")
        }
        val plan = GoalPlanStore.PlanRecord(
            id = planId,
            goalText = cleanGoal,
            scopeFolder = scopeFolder,
            modelId = selectedModel.id,
            usedAi = false,
            status = GoalPlanStore.PlanStatus.READY,
            totalCatalogFiles = scopedItems.size,
            candidateFiles = search.folders.size,
            analyzedFiles = folderFiles,
            indexedFiles = indexedCount,
            reusedIntelFiles = 0,
            batchCount = 0,
            batchesCompleted = 0,
            coverageSummary = coverage,
            aiSummary = listOfNotNull(
                when (search.looseMatches) {
                    0 -> null
                    1 -> "1 more matching file sits loose, outside these folders."
                    else -> "${search.looseMatches} more matching files sit loose, outside these folders."
                },
                when (search.heldBack) {
                    0 -> null
                    1 -> "1 matching folder is held back: it holds files your goal excludes."
                    else -> "${search.heldBack} matching folders are held back: they hold files your goal excludes."
                }
            ).joinToString(" "),
            aiUsageSummary = "Local processing only ($0)",
            actions = actions
        )
        // Folder size is a total, not one file's version; keep it out of the per-file intel cache.
        store.savePlan(plan)
        return plan
    }

    /**
     * Prepares the next bounded Claude analysis batch for an existing plan, reusing persisted
     * file intelligence and passing prior batch topics + folders for cross-batch consolidation.
     */
    fun prepareNextAiBatch(
        planId: String,
        storageRoot: File,
        snapshot: Recovery.Snapshot,
        index: Index?,
        store: GoalPlanStore,
        model: Haiku.ClaudeModel,
        batchSize: Int = DEFAULT_AI_BATCH_SIZE
    ): PreparedAiBatch {
        val plan = store.getPlan(planId) ?: error("Goal plan not found")
        val intent = parseIntent(plan.goalText)
        require(!plan.isFolderPlan && !isFolderGoal(intent)) { "Folder plans list whole folders; Claude reviews files one by one, so it is not used here." }
        require(!intent.duplicateOnly) { "Exact duplicate detection uses local SHA-256; no Claude analysis is needed." }
        val clampedSize = batchSize.coerceIn(1, 80)
        val scope = Recovery.SearchScope(plan.scopeFolder, recursive = true)
        val scopedItems = if (plan.scopeFolder.isEmpty()) snapshot.items else snapshot.items.filter { scope.includes(it.path) }
        val byPath = scopedItems.associateBy { it.path }
        val scopeIntel = if (intent.restrictedScope) store.getIntelForItems(scopedItems) else emptyMap()
        fun allowedCandidate(item: Recovery.Item): Boolean =
            permitsScope(intent, item, scopeIntel[item.path]?.excerpt.orEmpty())

        // Already AI-analyzed in this plan (sourceBatch >= 1) or already executed
        val alreadyAiAnalyzed = plan.actions
            .filter { it.sourceBatch >= 1 || it.execStatus == GoalPlanStore.ExecStatus.DONE || it.execStatus == GoalPlanStore.ExecStatus.QUEUED_DRIVE }
            .map { it.sourcePath }
            .toSet() + store.claudeCheckedPaths(planId)

        // Priority order: (1) current local-only plan actions, (2) remaining largest/most recent scoped files
        val orderedPool = LinkedHashMap<String, Recovery.Item>()
        for (a in plan.actions) {
            val item = byPath[a.sourcePath] ?: continue
            if (allowedCandidate(item) && sameFileVersion(item.bytes, item.modified, a.sourceBytes, a.sourceModified)) {
                orderedPool.putIfAbsent(item.path, item)
            }
        }
        for (item in scopedItems.filter(::allowedCandidate).sortedWith(
            compareByDescending<Recovery.Item> {
                val p = it.path.lowercase(Locale.ROOT)
                intent.keywords.count { kw -> p.contains(kw) }
            }.thenByDescending { it.bytes }
        )) {
            if (orderedPool.size >= MAX_PLAN_CANDIDATES) break
            orderedPool.putIfAbsent(item.path, item)
        }

        val unanalyzed = orderedPool.values.filter { it.path !in alreadyAiAnalyzed }
        require(unanalyzed.isNotEmpty()) { "All candidate files in this plan have already been analyzed." }

        // Capture what each file is right now, together with the excerpt sent to Claude. The saved
        // action guards with this version, so a file edited while Claude is thinking is refused later.
        val slice = unanalyzed.take(clampedSize).map(::withLiveMeta)
        checkActive()
        val cachedIntel = store.getIntelForItems(slice)
        val cachedExcerpts = try {
            index?.cachedExcerpts(storageRoot, slice, maxChars = 500).orEmpty()
        } catch (ie: InterruptedException) {
            throw ie
        } catch (_: Exception) {
            emptyMap()
        }

        var reusedCount = 0
        val candidates = slice.map { item ->
            val intel = cachedIntel[item.path]
            if (intel != null) reusedCount++
            val matchingExcerpt = if (intent.namedSubjects.isNotEmpty())
                namedEvidenceExcerpt(intent, cachedExcerpts[item.path].orEmpty(), intel?.excerpt.orEmpty()) else ""
            val excerpt = matchingExcerpt.takeIf { it.isNotBlank() } ?: cachedExcerpts[item.path]
                ?: intel?.excerpt?.takeIf { it.isNotBlank() }
                ?: if (item.bytes in 1L..MAX_LOCAL_TEXT_BYTES && item.file.extension.lowercase(Locale.ROOT) in PLAIN_TEXT_EXTS) {
                    readSmallTextSnippet(item.file)
                } else {
                    ""
                }
            val evidenceSource = when {
                cachedExcerpts.containsKey(item.path) -> "indexed_content"
                excerpt.isNotBlank() -> "local_text"
                intel != null -> intel.evidenceSource
                else -> "filename_metadata"
            }
            Haiku.Candidate(
                path = item.path,
                excerpt = excerpt,
                bytes = item.bytes,
                modified = item.modified,
                existingTopic = intel?.topic.orEmpty(),
                evidenceSource = evidenceSource
            )
        }

        val scopedActions = plan.actions.filter { a -> byPath[a.sourcePath]?.let(::allowedCandidate) == true }
        val existingTopics = scopedActions.mapNotNull { it.topic.takeIf(String::isNotBlank) }.distinct()
        val knownFolders = (
            scopedActions.mapNotNull { it.targetDir.takeIf(String::isNotBlank) } +
                scopedItems.filter(::allowedCandidate).mapNotNull { it.path.substringBeforeLast('/', "").takeIf(String::isNotBlank) }
            ).distinct().take(30)

        val nextBatchIndex = plan.batchesCompleted + 1
        val remainingAfter = (unanalyzed.size - slice.size).coerceAtLeast(0)
        val totalBatches = nextBatchIndex + ceil(remainingAfter.toDouble() / clampedSize).toInt()

        val request = Haiku.prepareGoalPlan(
            goal = plan.goalText,
            candidates = candidates,
            model = model,
            existingTopics = existingTopics,
            existingFolders = knownFolders,
            batchIndex = nextBatchIndex,
            totalBatches = totalBatches
        )

        return PreparedAiBatch(
            planId = planId,
            batchIndex = nextBatchIndex,
            totalBatches = totalBatches,
            request = request,
            batchItems = slice,
            reusedIntelCount = reusedCount,
            newlyAnalyzedCount = slice.size,
            remainingAfterBatch = remainingAfter
        )
    }

    /**
     * Consolidates a validated Claude batch response into the persisted plan and writes reusable
     * per-file intelligence into [GoalPlanStore].
     */
    fun applyAiBatch(
        batch: PreparedAiBatch,
        response: Haiku.GoalPlanResponse,
        store: GoalPlanStore
    ): GoalPlanStore.PlanRecord {
        val existing = store.getPlan(batch.planId) ?: error("Goal plan not found")
        val intent = parseIntent(existing.goalText)
        require(!intent.duplicateOnly) { "Exact duplicate plans cannot be broadened by Claude." }
        val newActions = ArrayList<GoalPlanStore.PlanAction>()
        val intelEntries = ArrayList<GoalPlanStore.FileIntel>()
        val candidateByIdx = batch.request.candidates

        for (proposal in response.proposals) {
            val rawType = GoalPlanStore.ActionType.fromName(proposal.action)
            val conf = GoalPlanStore.Confidence.fromName(proposal.confidence)
            for (ref in proposal.refs) {
                val idx = ref - 1
                val item = batch.batchItems[idx]
                val cand = candidateByIdx[idx]
                val currentParent = item.path.substringBeforeLast('/', "")
                val effectiveType = if (
                    !permitsScope(intent, item, cand.excerpt) ||
                    (rawType == GoalPlanStore.ActionType.MOVE &&
                    proposal.targetDir.isNotEmpty() &&
                    currentParent.equals(proposal.targetDir, ignoreCase = true))
                ) {
                    GoalPlanStore.ActionType.REVIEW_ONLY
                } else {
                    rawType
                }

                newActions.add(
                    GoalPlanStore.PlanAction(
                        planId = batch.planId,
                        ordinal = newActions.size,
                        title = proposal.title,
                        actionType = effectiveType,
                        targetDir = if (effectiveType == GoalPlanStore.ActionType.MOVE || effectiveType == GoalPlanStore.ActionType.OFFLOAD_DRIVE) proposal.targetDir else "",
                        newName = if (effectiveType == GoalPlanStore.ActionType.RENAME) proposal.newName else "",
                        topic = proposal.topic.ifBlank { proposal.title },
                        projectTag = proposal.projectTag.ifBlank { slugTag(proposal.topic.ifBlank { proposal.title }) },
                        sourcePath = item.path,
                        sourceBytes = item.bytes,
                        sourceModified = item.modified,
                        evidence = proposal.evidence,
                        uncertainty = proposal.uncertainty,
                        confidence = conf,
                        sourceBatch = batch.batchIndex,
                        included = effectiveType != GoalPlanStore.ActionType.REVIEW_ONLY &&
                            effectiveType != GoalPlanStore.ActionType.DELETE
                    )
                )
                intelEntries.add(
                    GoalPlanStore.FileIntel(
                        path = item.path,
                        bytes = item.bytes,
                        modified = item.modified,
                        topic = proposal.topic.ifBlank { proposal.title },
                        projectTag = proposal.projectTag.ifBlank { slugTag(proposal.topic.ifBlank { proposal.title }) },
                        category = categoryFor(item),
                        summary = "${proposal.title}: ${proposal.evidence}".take(300),
                        excerpt = cand.excerpt.take(500),
                        evidenceSource = cand.evidenceSource.ifBlank { "ai_analysis" },
                        uncertainty = proposal.uncertainty,
                        confidence = conf,
                        modelUsed = response.model.id
                    )
                )
            }
        }

        store.saveIntel(intelEntries)

        val analyzedSoFar = (existing.actions.map { it.sourcePath } + batch.batchItems.map { it.path }).toSet().size
        val usageLine = if (existing.usedAi && existing.aiUsageSummary.isNotBlank() && !existing.aiUsageSummary.startsWith("Local")) {
            "${existing.aiUsageSummary} + Batch ${batch.batchIndex}: ${response.usage}"
        } else {
            "Batch ${batch.batchIndex}: ${response.usage}"
        }
        val coverage = buildString {
            append("Analyzed $analyzedSoFar of ${existing.totalCatalogFiles} file(s)")
            append(" · ${batch.batchIndex} of ${batch.totalBatches} Claude batch(es) consolidated")
            if (response.coveredFiles in 0 until batch.batchItems.size) {
                append(" · Claude named ${response.coveredFiles} of ${batch.batchItems.size} in this batch; the rest keep their earlier plan")
            }
            if (batch.reusedIntelCount > 0) append(" · ${batch.reusedIntelCount} reused cached intelligence")
            if (batch.remainingAfterBatch > 0) append(" · ${batch.remainingAfterBatch} more candidate(s) available")
            append(".")
        }

        val updatedHeader = existing.copy(
            modelId = response.model.id,
            usedAi = true,
            analyzedFiles = analyzedSoFar,
            reusedIntelFiles = existing.reusedIntelFiles + batch.reusedIntelCount,
            batchCount = batch.totalBatches,
            batchesCompleted = batch.batchIndex,
            coverageSummary = coverage,
            aiSummary = response.summary.ifBlank { existing.aiSummary },
            aiUsageSummary = usageLine
        )
        val saved = store.consolidateBatch(batch.planId, newActions, updatedHeader)
        // Every file sent in this batch counts as checked, named in the reply or not. Files Claude didn't
        // name keep their earlier plan untouched (silence is not a verdict) and are not sent again.
        store.markClaudeChecked(batch.planId, batch.batchItems.map { it.path }, batch.batchIndex)
        return saved
    }

    private fun detectTopic(
        item: Recovery.Item,
        intel: GoalPlanStore.FileIntel?,
        lowerExcerpt: String,
        intent: GoalIntent
    ): Pair<String, String>? {
        if (intel != null && intel.topic.isNotBlank() && intel.topic != "Other files") {
            return intel.topic to defaultTargetFolder(intel.topic, item)
        }
        val text = (item.path + " " + lowerExcerpt).lowercase(Locale.ROOT)
        for (rule in TOPIC_RULES) {
            if (rule.triggers.any { t ->
                    text.contains(t) && (intent.keywords.isEmpty() || intent.keywords.any { kw -> kw in rule.triggers || text.contains(kw) })
                }
            ) {
                return rule.topic to rule.defaultFolder
            }
        }
        return null
    }

    private fun defaultGoalTopic(intent: GoalIntent): String {
        val top = intent.keywords.take(3).joinToString(" ") { w ->
            w.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        }
        return top.ifBlank { "Goal matches" }
    }

    private fun defaultTargetFolder(topic: String, item: Recovery.Item): String {
        val clean = Haiku.sanitizeRelativeTargetDir(topic.replace("&", "and"))
        val ext = item.file.extension.lowercase(Locale.ROOT)
        return when {
            ext in IMAGE_EXTS -> "Pictures/${clean.ifEmpty { "Organized" }}"
            ext in VIDEO_EXTS -> "Movies/${clean.ifEmpty { "Organized" }}"
            ext in AUDIO_EXTS -> "Music/${clean.ifEmpty { "Organized" }}"
            else -> "Documents/${clean.ifEmpty { "Organized" }}"
        }
    }

    private fun matchesTypeFilter(item: Recovery.Item, filters: Set<String>): Boolean {
        if (filters.isEmpty()) return false
        val ext = item.file.extension.lowercase(Locale.ROOT)
        val p = item.path.lowercase(Locale.ROOT)
        return ("docs" in filters && ext in DOC_EXTS) ||
            ("images" in filters && ext in IMAGE_EXTS) ||
            ("videos" in filters && ext in VIDEO_EXTS) ||
            ("audio" in filters && ext in AUDIO_EXTS) ||
            ("archives" in filters && ext in ARCHIVE_EXTS) ||
            ("installers" in filters && ext in INSTALLER_EXTS) ||
            ("downloads" in filters && p.startsWith("download/"))
    }

    private fun categoryFor(item: Recovery.Item): String {
        val ext = item.file.extension.lowercase(Locale.ROOT)
        return when {
            ext in DOC_EXTS -> "Document"
            ext in IMAGE_EXTS -> "Image"
            ext in VIDEO_EXTS -> "Video"
            ext in AUDIO_EXTS -> "Audio"
            ext in ARCHIVE_EXTS -> "Archive"
            ext in INSTALLER_EXTS -> "Installer"
            else -> "File"
        }
    }

    private fun slugTag(raw: String): String =
        raw.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(40)

    private fun readSmallTextSnippet(file: File): String {
        return try {
            val buf = ByteArray(2048)
            val n = file.inputStream().use { it.read(buf) }
            if (n <= 0) return ""
            val text = String(buf, 0, n, Charsets.UTF_8)
            if (text.count { it == '\u0000' } > 2) return ""
            text.replace(Regex("\\s+"), " ").trim().take(400)
        } catch (_: Exception) {
            ""
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
