package com.issisx.filemanager

import android.content.Context.INPUT_METHOD_SERVICE
import android.view.inputmethod.InputMethodManager
import com.issisx.filemanager.RecoveryActivity.CatalogRows
import com.issisx.filemanager.RecoveryActivity.Match
import com.issisx.filemanager.RecoveryActivity.ScanMode
import java.io.File

internal fun RecoveryActivity.cancelSearch() {
    searchGeneration++
    queryGeneration++
    searchJob?.cancel(true)
    contentSearchJob?.cancel(true)
    searching = false
    contentSearching = false
}

internal fun RecoveryActivity.find(forceLive: Boolean = false, reorder: Boolean = false) {
    if (!allowed()) return
    val term = if (reorder) searchTerm else query.text.toString().trim()
    if (term.isEmpty() || term.length > 512) {
        setStatus("Enter a search term")
        return
    }
    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(query.windowToken, 0)
    if (!reorder) {
        sortMenuOpen = false
        cancelSearch()
        if (page == "Files") searchScope = Recovery.SearchScope(folder, true)
        else if (page != "Search") searchScope = Recovery.SearchScope()
        resultScope = searchScope
        searchTerm = term
        contentMatches = emptyList()
        contentSearchNote = ""
        localHits = emptyList()
    }
    page = "Search"
    openedGroup = null
    groupParent = null
    limit = 80
    searchDetail = if (reorder) "Sorting results…" else "Searching…"
    setStatus(searchDetail)

    val pattern = Recovery.NamePattern(term)
    if (!reorder && !pattern.wildcard) {
        contentSearching = true
        val request = queryGeneration
        val scope = resultScope
        contentSearchJob = contentSearchWorker.submit {
            try {
                val indexed = searchIndex.sharedSearch(storageRoot(), term, 80, scope)
                val base = storageRoot().canonicalFile
                val evidence = indexed.first.mapNotNull { hit ->
                    val f = File(base, hit.path)
                    val item = Recovery.Item(f, hit.path, f.length(), f.lastModified())
                    if (Recovery.unchanged(item)) Match(item, hit.text, hit.part, (hit.semantic ?: 0.0) > 0.0) else null
                }
                ui {
                    if (request == queryGeneration && granted()) {
                        contentMatches = evidence
                        contentSearchNote = if (evidence.isNotEmpty()) " · ${evidence.size} inside-file" else ""
                        contentSearching = false
                        if (page == "Search") mergeContentMatches() else refreshWork()
                    }
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
                ui {
                    if (request == queryGeneration) {
                        contentSearching = false
                        if (page == "Search") mergeContentMatches() else refreshWork()
                    }
                }
            }
        }
    }
    startCatalogSearch(forceLive, !reorder, true)
}

/**
 * Inside-file results arrived. The name search keeps running (or its finished rows are reused):
 * restarting it here used to throw away seconds of work on a big phone.
 */
internal fun RecoveryActivity.mergeContentMatches() {
    if (searching) {
        searchWake?.release()
        refreshWork()
    } else {
        startCatalogSearch(false, false, false, reuseRows = true)
    }
}

internal fun RecoveryActivity.startCatalogSearch(forceLive: Boolean, prioritize: Boolean, resetScroll: Boolean, reuseRows: Boolean = false) {
    searchJob?.cancel(true)
    val generation = ++searchGeneration
    val request = queryGeneration
    val term = searchTerm
    val scope = resultScope
    val sort = searchSort
    val wake = java.util.concurrent.Semaphore(0)
    searchWake = wake
    searching = true
    if (resetScroll) render() else refreshWork()
    searchJob = searchWorker.submit {
        try {
            // Rows of the catalog query this search last ran; reused only for the same search and
            // catalog revision, when the inside-file results are all that changed.
            var catalogRevision = -1L
            var mergedEvidence: List<Match>? = null
            fun publish(requery: Boolean) {
                val queryStart = android.os.SystemClock.elapsedRealtime()
                val revision = files.revision()
                val cached = catalogRows?.takeIf {
                    !requery && it.request == request && it.term == term && it.scope == scope && it.sort == sort && it.revision == revision
                }
                val result = cached?.result ?: files.search(term, scope, sort).also {
                    catalogRows = CatalogRows(request, term, scope, sort, revision, it)
                }
                catalogRevision = revision
                android.util.Log.i("FmTiming", "name search reused=${cached != null} matches=${result.matched} " +
                    "ms=${android.os.SystemClock.elapsedRealtime() - queryStart}")
                val evidence = contentMatches
                val note = contentSearchNote
                mergedEvidence = evidence
                val pending = files.pending(scope)
                val ranked = linkedMapOf<String, Match>()
                evidence.forEach { ranked[it.item.path] = it }
                result.items.forEach { ranked.putIfAbsent(it.path, Match(it)) }
                val matches = sort.sorted(ranked.values.toList()) { it.item }
                val detail = buildString {
                    append(matches.size).append(if (matches.size == 1) " match" else " matches")
                    append(note)
                    if (pending > 0) append(" · scanning remaining folders")
                    if (result.matched > 5000) append(" · showing first 5,000")
                }
                ui {
                    if (generation == searchGeneration && granted()) {
                        val changed = localHits != matches
                        localHits = matches
                        searchDetail = detail
                        setStatus(if (pending > 0) detail else "")
                        if (page == "Search" && changed) render(false)
                    }
                }
            }
            publish(requery = !reuseRows)
            if (forceLive) files.requestRefresh(scope)
            else if (prioritize && (files.pending(scope) > 0 || scope.folder.isNotEmpty())) files.prioritize(scope)
            if (files.pending(scope) > 0) ui { if (generation == searchGeneration && !analyzing) scan(ScanMode.CONTINUE) }
            while (files.pending(scope) > 0 && !Thread.currentThread().isInterrupted) {
                // Wakes early when inside-file results arrive, so they show without waiting.
                wake.tryAcquire(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (files.revision() != catalogRevision) publish(requery = true)
                else if (contentMatches !== mergedEvidence) publish(requery = false)
                if (!analyzing && files.pending(scope) > 0) break
            }
            // A last pass only if something changed since the one on screen.
            if (files.revision() != catalogRevision) publish(requery = true)
            else if (contentMatches !== mergedEvidence) publish(requery = false)
            val shown = mergedEvidence
            ui {
                if (generation == searchGeneration) {
                    searching = false
                    setStatus("")
                    refreshWork()
                    if (page == "Search" && localHits.isEmpty()) render(false)
                    // Inside-file results that landed after the last pass above.
                    if (page == "Search" && request == queryGeneration && contentMatches !== shown) {
                        startCatalogSearch(false, false, false, reuseRows = true)
                    }
                }
            }
        } catch (e: Exception) {
            ui {
                if (generation == searchGeneration) {
                    searching = false
                    searchDetail = "Search stopped: ${e.message ?: e.javaClass.simpleName}"
                    setStatus(searchDetail)
                    refreshWork()
                    if (page == "Search") render(false)
                }
            }
        }
    }
}
