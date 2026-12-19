package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.DocumentsContract
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.text.textembedder.TextEmbedder
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Index(private val context: Context) : SQLiteOpenHelper(context, "intelligence.db", null, 1) {
    companion object {
        // A blocked network socket must never hold the interactive file-operation worker.
        private val modelDownloadWorker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "encoder-download").apply { isDaemon = true }
        }

        internal fun awaitModelProvisioning(executor: ExecutorService, timeoutMillis: Long = 45_000, provision: () -> Unit) {
            val download = executor.submit { provision() }
            try {
                download.get(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                throw IllegalStateException("Optional search model download timed out; using keyword indexing", e)
            } catch (e: ExecutionException) {
                throw (e.cause ?: e)
            } finally {
                // The waiting worker is immediately interruptible even if socket I/O is not.
                download.cancel(true)
            }
        }

        internal var downloadModelOverrideForTest: Boolean = true

        /** Only the first chunks of a file get a neural vector; keyword search still covers all of its text. */
        internal const val EMBEDDED_CHUNKS_PER_FILE = 8

        /** Progress before any file is read: which files changed since last time. */
        internal const val GETTING_READY_PREFIX = "Getting ready · "

        internal val TEXT_EXTENSIONS = setOf("txt","md","kt","kts","java","py","js","ts","tsx","jsx","json","xml","html","css","csv",
            "yaml","yml","toml","ini","gradle","sh","c","cpp","h","rs","go","sql","log")
        private val DOCUMENT_EXTENSIONS = setOf("pdf","docx")
        private val IMAGE_EXTENSIONS = setOf("jpg","jpeg","png","webp","heic","heif","bmp","gif")
        /** Smaller images are icons, stickers and thumbnails, which carry no readable text worth the time. */
        internal const val MIN_IMAGE_BYTES = 12_000L

        /** What kind of reading a file needs, in the order it is worth doing. NONE files are never opened. */
        internal enum class ReadKind { TEXT, DOCUMENT, SCREEN_IMAGE, PHOTO, NONE }

        internal fun extensionOf(path: String): String {
            val slash = path.lastIndexOf('/')
            val dot = path.lastIndexOf('.')
            return if (dot > slash + 1 && dot < path.length - 1) path.substring(dot + 1).lowercase(Locale.ROOT) else ""
        }

        internal fun readKind(path: String, bytes: Long): ReadKind {
            if (bytes <= 0L) return ReadKind.NONE
            // Hidden folders hold caches and thumbnails (DCIM/.thumbnails, .trash), never documents.
            if (path.startsWith(".") || path.contains("/.")) return ReadKind.NONE
            val ext = extensionOf(path)
            return when {
                ext in TEXT_EXTENSIONS -> ReadKind.TEXT
                ext in DOCUMENT_EXTENSIONS -> ReadKind.DOCUMENT
                ext in IMAGE_EXTENSIONS -> when {
                    bytes < MIN_IMAGE_BYTES -> ReadKind.NONE
                    ext == "png" || ext == "webp" || path.contains("screenshot", ignoreCase = true) ||
                        path.startsWith("Download/") || path.startsWith("Documents/") -> ReadKind.SCREEN_IMAGE
                    else -> ReadKind.PHOTO
                }
                // Any other type the phone knows as text (.htm, .vcf, .ics, …) is still worth reading.
                ext.isNotEmpty() && isTextMime(ext) -> ReadKind.TEXT
                else -> ReadKind.NONE
            }
        }

        private val textMimeByExt = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        private fun isTextMime(ext: String): Boolean = textMimeByExt.getOrPut(ext) {
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.startsWith("text/") == true
        }

        /** Files worth reading, cheapest and most useful first, newest first within each kind. */
        internal fun readingOrder(items: Collection<Recovery.Item>): List<Recovery.Item> {
            val kinds = HashMap<Recovery.Item, ReadKind>(items.size / 4 + 16)
            for (item in items) {
                val kind = readKind(item.path, item.bytes)
                if (kind != ReadKind.NONE) kinds[item] = kind
            }
            return kinds.keys.sortedWith(compareBy<Recovery.Item> { kinds.getValue(it).ordinal }.thenByDescending { it.modified })
        }
    }

    private val resolver = context.contentResolver
    private val modelFile = File(context.filesDir, "encoder.tflite")
    private var encoder: TextEmbedder? = null
    private var identity = ""
    private val ocrDelegate = lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val ocr by ocrDelegate
    init { setWriteAheadLoggingEnabled(true) }
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA busy_timeout=3000", null).use { it.moveToFirst() }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS files(root TEXT NOT NULL,id TEXT NOT NULL,name TEXT NOT NULL,path TEXT NOT NULL,mime TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,state TEXT NOT NULL,detail TEXT NOT NULL,model TEXT NOT NULL,PRIMARY KEY(root,id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS chunks(root TEXT NOT NULL,id TEXT NOT NULL,part TEXT NOT NULL,body TEXT NOT NULL,vector BLOB,FOREIGN KEY(root,id) REFERENCES files(root,id) ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX IF NOT EXISTS chunks_file ON chunks(root,id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS files_root_path ON files(root,path)")
    }
    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            db.execSQL("CREATE INDEX IF NOT EXISTS files_root_path ON files(root,path)")
        }
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) { error("No migration for this prototype") }
    private fun loadModel(file: File): TextEmbedder {
        val buffer = RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY,0,it.length()) }
        return TextEmbedder.createFromOptions(context, TextEmbedder.TextEmbedderOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(buffer).build()).setQuantize(false).build())
    }
    private fun vector(model: TextEmbedder, text: String): FloatArray {
        val v = model.embed(text).embeddingResult().embeddings().first().floatEmbedding()
        require(v.isNotEmpty() && v.all { it.isFinite() } && v.any { it != 0f }) { "Invalid model output" }
        return v
    }
    fun modelStatus(): String {
        if (encoder == null && modelFile.isFile) {
            val model = loadModel(modelFile)
            try {
                vector(model, "File intelligence")
                identity = hash(modelFile)
                encoder = model
            } catch (e: Throwable) { model.close(); throw e }
        }
        return if (encoder == null) "Local encoder initializes on first index" else "Neural model: " + identity.take(12)
    }
    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf,0,n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    // Provision the pinned public encoder on first indexing, not through a file picker.
    fun ensureModel():String {
        if (!downloadModelOverrideForTest) error("Model download disabled for tests")
        if(modelFile.isFile) return modelStatus()
        val connection=java.net.URL("https://storage.googleapis.com/mediapipe-models/text_embedder/universal_sentence_encoder/float32/1/universal_sentence_encoder.tflite").openConnection() as javax.net.ssl.HttpsURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=15000; connection.readTimeout=30000
            require(connection.responseCode==200) { "Encoder download HTTP "+connection.responseCode }
            return connection.inputStream.use { installModel(it) }
        } finally { connection.disconnect() }
    }
    private fun installModel(inputStream:java.io.InputStream): String {
        val temp = File.createTempFile("encoder-import-", ".tmp", context.filesDir)
        try {
            inputStream.use { input ->
                temp.outputStream().use { out ->
                    val buffer = ByteArray(65536); var total = 0L
                    while (true) {
                        checkActive()
                        val n = input.read(buffer); if (n < 0) break
                        total += n; require(total <= 32L*1024*1024) { "Encoder exceeds 32 MiB" }
                        out.write(buffer,0,n)
                    }
                }
            }
            val newIdentity = hash(temp)
            val candidate = loadModel(temp)
            try {
                val a = vector(candidate,"A dog is running through a park")
                val b = vector(candidate,"A puppy races across a grassy field")
                val c = vector(candidate,"Database schema migration and SQL transactions")
                val related = Retrieval.cosine(a,b); val unrelated = Retrieval.cosine(a,c)
                require(related > unrelated) { "Model semantic smoke check failed" }
                checkActive()
                check(temp.renameTo(modelFile)) { "Could not install model" }
                encoder?.close()
                encoder = candidate; identity = newIdentity
                return "Local encoder ready; related %.3f > unrelated %.3f.".format(Locale.US,related,unrelated)
            } catch (e: Exception) { candidate.close(); throw e }
        } finally { temp.delete() }
    }
    private fun checkActive() { if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled") }
    private data class Entry(val id:String,val uri:Uri,val name:String,val path:String,val mime:String,val size:Long,val modified:Long)
    private fun permitted(tree: Uri) {
        require(resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }) { "Folder permission unavailable; select the folder again" }
    }
    private fun entries(tree: Uri): List<Entry> {
        val out = mutableListOf<Entry>()
        val pending = ArrayDeque<Pair<String,String>>()
        val visited = mutableSetOf<String>()
        pending.add(DocumentsContract.getTreeDocumentId(tree) to "")
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        while (pending.isNotEmpty()) {
            checkActive()
            val (id,path) = pending.removeFirst()
            if (!visited.add(id)) continue
            require(visited.size <= 2000 && out.size <= 2000) { "Prototype scope limit: choose a smaller folder" }
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,id)
            val cursor = resolver.query(children,columns,null,null,null) ?: error("Could not enumerate folder")
            cursor.use {
                while (it.moveToNext()) {
                    checkActive()
                    val childId = it.getString(0) ?: error("Missing document ID")
                    val name = it.getString(1) ?: childId
                    val mime = it.getString(2) ?: "application/octet-stream"
                    val relative = if (path.isEmpty()) name else "$path/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) pending.add(childId to relative)
                    else out.add(Entry(childId,DocumentsContract.buildDocumentUriUsingTree(tree,childId),name,relative,mime,if(it.isNull(3)) -1 else it.getLong(3),if(it.isNull(4)) 0 else it.getLong(4)))
                    require(out.size+pending.size <= 2000) { "Prototype scope limit: choose a smaller folder" }
                }
                require(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING,false)) { "Provider is still loading; rescan later" }
                require(it.extras.getString(DocumentsContract.EXTRA_ERROR).isNullOrBlank()) { "Provider reported an enumeration error" }
            }
        }
        return out.distinctBy { it.id }
    }
    private fun extract(entry: Entry, recognizer: com.google.mlkit.vision.text.TextRecognizer? = null): List<Pair<String,Content.Extracted>> {
        val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        fun one(result:Content.Extracted) = listOf("body" to result)
        return when {
            ext == "docx" || entry.mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ->
                one(resolver.openInputStream(entry.uri)!!.use(Content::docx))
            ext == "pdf" || entry.mime == "application/pdf" -> {
                val descriptor = resolver.openFileDescriptor(entry.uri,"r") ?: error("Cannot open PDF")
                val renderer = try { PdfRenderer(descriptor) } catch(e:Exception) { descriptor.close(); throw e }
                renderer.use { pdf ->
                    val pages = mutableListOf<Pair<String,Content.Extracted>>()
                    var remaining = Content.MAX_CHARS
                    for (i in 0 until minOf(pdf.pageCount,100)) {
                        checkActive()
                        if (remaining <= 0) break
                        val text = pdf.openPage(i).use { page -> page.textContents.joinToString("\n") { it.text } }
                        val capped = text.take(remaining)
                        pages.add("page "+(i+1) to Content.finish(capped,text.length>remaining))
                        remaining -= capped.length
                    }
                    if (pages.size < pdf.pageCount) pages.add("limit" to Content.Extracted("","partial"))
                    pages.ifEmpty { listOf("body" to Content.Extracted("","empty")) }
                }
            }
            entry.mime.startsWith("image/") -> {
                val source = ImageDecoder.createSource(resolver,entry.uri)
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = maxOf(info.size.width,info.size.height)
                    if (longest > 2048) decoder.setTargetSampleSize((longest+2047)/2048)
                }
                try {
                    val result = Tasks.await((recognizer ?: ocr).process(InputImage.fromBitmap(bitmap,0)),45,TimeUnit.SECONDS)
                    one(Content.finish(result.text))
                } finally { bitmap.recycle() }
            }
            entry.mime.startsWith("text/") || ext in TEXT_EXTENSIONS ->
                one(resolver.openInputStream(entry.uri)!!.use(Content::text))
            else -> one(Content.Extracted("","unsupported"))
        }
    }
    fun localExcerpt(file:java.io.File):String {
        require(file.isFile)
        val mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"
        return extract(Entry(file.absolutePath,Uri.fromFile(file),file.name,file.name,mime,file.length(),file.lastModified())).joinToString("\n") { it.second.text }.take(600)
    }

    /** Fast local SQLite read of persisted extracted excerpts for unchanged files in shared storage. */
    fun cachedExcerpts(storageRoot: File, items: Collection<Recovery.Item>, maxChars: Int = 600): Map<String, String> {
        if (items.isEmpty()) return emptyMap()
        val rootKey = "shared:" + storageRoot.canonicalFile.absolutePath
        val expected = items.associateBy { it.path }
        val result = HashMap<String, String>()
        // The catalog's size and time can be Android's rounded media-index values, so the saved
        // row is checked against the file itself: unchanged files count, edited ones do not.
        val live = HashMap<String, Boolean>()
        val db = readableDatabase
        expected.keys.chunked(200).forEach { batch ->
            checkActive()
            val placeholders = batch.joinToString(",") { "?" }
            val args = Array(batch.size + 1) { idx -> if (idx == 0) rootKey else batch[idx - 1] }
            db.rawQuery(
                "SELECT f.id, f.size, f.modified, c.body FROM files f JOIN chunks c ON f.root=c.root AND f.id=c.id WHERE f.root=? AND f.id IN ($placeholders)",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    checkActive()
                    val path = c.getString(0) ?: continue
                    val item = expected[path] ?: continue
                    val size = c.getLong(1); val modified = c.getLong(2)
                    if (!live.getOrPut(path) { Recovery.unchanged(Recovery.Item(item.file, path, size, modified)) }) continue
                    val body = c.getString(3).orEmpty().trim()
                    if (body.isEmpty()) continue
                    val current = result[path]
                    if (current == null) {
                        result[path] = body.take(maxChars)
                    } else if (current.length < maxChars) {
                        result[path] = (current + "\n" + body).take(maxChars)
                    }
                }
            }
        }
        return result
    }

    /** Fast scoped count of indexed/partial files in shared storage (for coverage reporting). */
    fun sharedIndexedCount(storageRoot: File, scope: Recovery.SearchScope = Recovery.SearchScope()): Int {
        checkActive()
        val rootKey = "shared:" + storageRoot.canonicalFile.absolutePath
        val args = ArrayList<String>(3)
        args.add(rootKey)
        val sql = buildString {
            append("SELECT count(*) FROM files WHERE root=? AND state IN ('indexed','partial')")
            if (scope.folder.isNotEmpty()) {
                append(" AND path>=? AND path<?")
                args.add(scope.folder + "/")
                args.add(scope.folder + "0")
            }
        }
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }
    data class Stats(val files:Int,val chunks:Int,val embedded:Int,val states:String)
    fun stats(tree:Uri): Stats {
        permitted(tree)
        return statsRoot(tree.toString())
    }
    private fun statsRoot(root:String):Stats {
        val db=readableDatabase
        val states=mutableListOf<String>(); var files=0
        db.rawQuery("SELECT state,count(*) FROM files WHERE root=? GROUP BY state",arrayOf(root)).use {
            while(it.moveToNext()) { files+=it.getInt(1); states.add(it.getString(0)+": "+it.getInt(1)) }
        }
        db.rawQuery("SELECT count(*),count(CASE WHEN chunks.vector IS NOT NULL AND files.model=? THEN 1 END) FROM chunks JOIN files USING(root,id) WHERE chunks.root=?",arrayOf(identity,root)).use {
            it.moveToFirst(); return Stats(files,it.getInt(0),it.getInt(1),states.joinToString(" · "))
        }
    }
    private fun prepareEncoder(progress:(String)->Unit, provision:()->String = ::ensureModel):String {
        return try {
            progress("Getting smart search ready")
            provision()
        } catch(e:InterruptedException) { throw e }
        catch(e:VirtualMachineError) { throw e }
        catch(e:Throwable) {
            checkActive()
            "Local encoder unavailable: "+(e.message ?: e.javaClass.simpleName)+"; keyword indexing only"
        }
    }
    private fun prepareAutomaticEncoder(progress:(String)->Unit):String = prepareEncoder(progress) {
        if (!modelFile.isFile) {
            progress("Downloading optional search model (up to 45 seconds)…")
            awaitModelProvisioning(modelDownloadWorker) {
                // Keep the encoder instance thread-confined; only the validated model file is shared.
                val downloader = Index(context)
                try { downloader.ensureModel() } finally { downloader.dispose() }
            }
        }
        checkActive()
        modelStatus()
    }

    fun scan(tree:Uri, force:Boolean, progress:(String)->Unit):String {
        permitted(tree)
        val model=prepareEncoder(progress)
        val started=System.nanoTime()
        val files=entries(tree)
        return scanEntries(tree.toString(),files,force,progress,{permitted(tree)},started,System.nanoTime()-started,Int.MAX_VALUE,false,true).report+"\n"+model
    }
    private fun sharedRoot(snapshot:Recovery.Snapshot)="shared:"+snapshot.root.absolutePath
    private fun sharedPermission() {
        require(android.os.Environment.isExternalStorageManager()) { "All-files permission unavailable" }
    }
    fun sharedStats(snapshot:Recovery.Snapshot):Stats {
        sharedPermission()
        return statsRoot(sharedRoot(snapshot))
    }
    private val mimeByExt = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun localEntry(item:Recovery.Item):Entry {
        val file=item.file
        val path=item.path
        val slash=path.lastIndexOf('/')
        val dot=path.lastIndexOf('.')
        val ext=if(dot > slash + 1 && dot < path.length - 1) path.substring(dot + 1).lowercase(Locale.ROOT) else ""
        val mime=if(ext.isEmpty()) "application/octet-stream" else mimeByExt.getOrPut(ext) {
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
        return Entry(path,Uri.fromFile(file),file.name,path,mime,item.bytes,item.modified)
    }
    data class ScanBatch(val report:String,val hasMore:Boolean)

    fun scanShared(snapshot:Recovery.Snapshot,onEmbedding:()->Unit={},progress:(String)->Unit):String =
        scanSharedBatch(snapshot,250,true,onEmbedding = onEmbedding,progress = progress).report

    /**
     * Makes shared storage searchable, fast enough for a phone with hundreds of thousands of files.
     *
     * What used to make this crawl (about 13 s per file on a 245k-file phone):
     *  - files went largest first, so the slowest work (50 MB photos, 100-page PDFs) came first;
     *  - every chunk of every file went through the neural encoder (up to ~200 per PDF);
     *  - each file was its own database transaction, and the count included every video and app
     *    file that can never be read, so progress looked frozen.
     * Now only files with readable text are queued, in this order: notes and code, documents,
     * screenshots and downloaded images, then camera photos; newest first within each group.
     * Reading runs on several threads, the encoder sees only the first chunks of each file
     * (keyword search still covers all text), and results are saved in batches.
     */
    fun scanSharedBatch(snapshot:Recovery.Snapshot,budget:Int,prepareModel:Boolean,
        automaticModel:Boolean=false,onEmbedding:()->Unit={},progress:(String)->Unit):ScanBatch {
        sharedPermission()
        require(budget>0)
        val model=if(prepareModel) {
            if(automaticModel) prepareAutomaticEncoder(progress) else prepareEncoder(progress)
        } else try {
            modelStatus()
        } catch(e:Exception) {
            checkActive()
            "Local encoder unavailable; keyword indexing only"
        }
        val started=System.nanoTime()
        // The file list may come from Android's media index, which rounds times to whole seconds
        // and can lag behind the real size. Comparing those to the file itself made almost every
        // file look "changed", so it was skipped and the pass claimed to be done after a handful.
        // Use the file's own size and time, read once here.
        val ordered=readingOrder(snapshot.items)
        val queue=ArrayList<Entry>(ordered.size)
        var lastNote=0L
        for((i,item) in ordered.withIndex()) {
            if((i and 511)==0) {
                checkActive()
                val now=System.nanoTime()
                if(now-lastNote>=1_000_000_000L) {
                    lastNote=now
                    progress(GETTING_READY_PREFIX+java.text.NumberFormat.getIntegerInstance().format(i)+" files checked")
                }
            }
            val f=item.file
            val len=f.length()
            if(len<=0L) continue
            queue.add(localEntry(item).copy(size=len,modified=f.lastModified()))
        }
        val batch=scanSharedEntries(sharedRoot(snapshot),queue,budget,progress,onEmbedding,started)
        // Hold the file list for the whole pass: while it is alive the catalog hands this same list to a
        // goal plan started meanwhile (FileCatalog.snapshot) instead of reading every row again.
        java.lang.ref.Reference.reachabilityFence(snapshot)
        return batch.copy(report=batch.report+"\n"+model)
    }

    private class ReadResult(val entry:Entry,val state:String,val detail:String,
        val parts:List<Pair<String,Content.Extracted>>,val changed:Boolean,val extractNs:Long)

    private fun scanSharedEntries(root:String,files:List<Entry>,budget:Int,progress:(String)->Unit,
        onEmbedding:()->Unit,started:Long):ScanBatch {
        val db=writableDatabase
        val stored=HashMap<String,StoredMeta>(minOf(files.size+16,65_536))
        db.rawQuery("SELECT id,size,modified,path,mime,model,state FROM files WHERE root=?",arrayOf(root)).use { c ->
            while(c.moveToNext()) {
                if((stored.size and 1023)==0) checkActive()
                stored[c.getString(0)]=StoredMeta(c.getLong(1),c.getLong(2),c.getString(3),c.getString(4),c.getString(5),c.getString(6))
            }
        }
        val todo=ArrayList<Entry>()
        var reused=0
        for(entry in files) {
            val m=stored[entry.id]
            if(entry.modified>0 && m!=null && m.size==entry.size && m.modified==entry.modified &&
                m.mime==entry.mime && m.model==identity) reused++ else todo.add(entry)
        }
        stored.clear()
        val total=files.size
        android.util.Log.i("FmIndex","ready ms="+(System.nanoTime()-started)/1_000_000+" readable=$total statted=$total reused=$reused todo="+todo.size)
        progress("Checking file $reused of $total · already searchable")
        val workers=(Runtime.getRuntime().availableProcessors()/2).coerceIn(1,3)
        val recognizers=java.util.concurrent.ConcurrentLinkedQueue<com.google.mlkit.vision.text.TextRecognizer>()
        val ownRecognizer=ThreadLocal<com.google.mlkit.vision.text.TextRecognizer>()
        val pool=Executors.newFixedThreadPool(workers) { task -> Thread(task,"index-reader").apply { isDaemon=true; priority=Thread.NORM_PRIORITY-1 } }
        val done=java.util.concurrent.ExecutorCompletionService<ReadResult>(pool)
        var extractNs=0L; var embeddingNs=0L; var embeddingFailures=0; var processed=0; var skipped=0
        var reportedEmbedding=false; var limited=false
        val pending=ArrayList<Pair<ReadResult,List<Triple<String,String,ByteArray?>>>>()
        var lastFlush=System.nanoTime(); var lastLog=lastFlush
        var firstSaved=false
        fun flush() {
            if(pending.isEmpty()) return
            if(!firstSaved) {
                firstSaved=true
                android.util.Log.i("FmIndex","first saved ms="+(System.nanoTime()-started)/1_000_000+" files="+pending.size)
            }
            db.beginTransactionNonExclusive()
            try {
                for((r,chunks) in pending) {
                    val e=r.entry
                    db.delete("files","root=? AND id=?",arrayOf(root,e.id))
                    db.insertOrThrow("files",null,ContentValues().apply {
                        put("root",root); put("id",e.id); put("name",e.name); put("path",e.path); put("mime",e.mime)
                        put("size",e.size); put("modified",e.modified); put("state",r.state); put("detail",r.detail); put("model",identity)
                    })
                    for((part,body,vec) in chunks) db.insertOrThrow("chunks",null,ContentValues().apply {
                        put("root",root); put("id",e.id); put("part",part); put("body",body)
                        if(vec!=null) put("vector",vec)
                    })
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            pending.clear(); lastFlush=System.nanoTime()
        }
        fun read(entry:Entry):ReadResult {
            val f=File(entry.uri.path ?: error("Missing local path"))
            if(!f.isFile || f.length()!=entry.size || f.lastModified()!=entry.modified)
                return ReadResult(entry,"","",emptyList(),true,0L)
            val begin=System.nanoTime()
            var recognizer=ownRecognizer.get()
            val parts=try {
                if(recognizer==null && entry.mime.startsWith("image/")) {
                    recognizer=TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    ownRecognizer.set(recognizer); recognizers.add(recognizer)
                }
                extract(entry,recognizer)
            } catch(e:InterruptedException) { throw e }
            catch(e:SecurityException) { throw e }
            catch(e:VirtualMachineError) { throw e }
            catch(e:Throwable) {
                // One unreadable file (or a missing native text reader) must not stop the whole pass.
                if(Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                return ReadResult(entry,"error",e.message?.take(400) ?: e.javaClass.simpleName,emptyList(),false,System.nanoTime()-begin)
            }
            val state=when {
                parts.any{it.second.state=="partial"} -> "partial"
                parts.any{it.second.state=="indexed"} -> "indexed"
                else -> parts.first().second.state
            }
            val changed=!f.isFile || f.length()!=entry.size || f.lastModified()!=entry.modified
            return ReadResult(entry,state,"",parts,changed,System.nanoTime()-begin)
        }
        var saved=false
        try {
            var next=0; var inFlight=0
            while(next<todo.size || inFlight>0) {
                checkActive()
                while(inFlight<workers*2 && next<todo.size && processed+inFlight<budget) {
                    val entry=todo[next++]
                    done.submit { read(entry) }
                    inFlight++
                }
                if(next<todo.size && processed+inFlight>=budget && inFlight==0) { limited=true; break }
                if(inFlight==0) break
                val r=try { done.take().get() } catch(e:ExecutionException) {
                    val cause=e.cause
                    if(cause is InterruptedException) throw cause
                    if(cause is SecurityException) throw cause
                    throw IllegalStateException(cause?.message ?: "Could not read a file",cause)
                }
                inFlight--
                extractNs+=r.extractNs
                if(r.changed) { skipped++; continue }
                val chunks=ArrayList<Triple<String,String,ByteArray?>>()
                var state=r.state; var detail=r.detail
                var embedded=0; var embeddingFailed=false
                for((label,extracted) in r.parts) for(part in Content.chunks(extracted.text)) {
                    var vec:ByteArray?=null
                    val model=encoder
                    if(model!=null && !embeddingFailed && embedded<EMBEDDED_CHUNKS_PER_FILE) {
                        checkActive()
                        val begin=System.nanoTime()
                        try { vec=Retrieval.pack(vector(model,part.text)); embedded++ }
                        catch(e:Exception) {
                            if(e is InterruptedException || Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                            embeddingFailed=true
                            detail="Extraction: "+state+"; embedding: "+(e.message ?: e.javaClass.simpleName).take(350)
                        } finally { embeddingNs+=System.nanoTime()-begin }
                        if(vec!=null && !reportedEmbedding) { reportedEmbedding=true; onEmbedding() }
                    }
                    chunks.add(Triple(label+" · char "+part.offset,part.text,vec))
                }
                if(embeddingFailed) { state="embedding_error"; embeddingFailures++ }
                pending.add(r.copyWith(state,detail) to chunks)
                processed++
                val now=System.nanoTime()
                if(pending.size>=48 || now-lastFlush>=1_500_000_000L) {
                    if((processed and 63)==0 || now-lastFlush>=1_500_000_000L) sharedPermission()
                    flush()
                }
                val doneCount=reused+processed+skipped
                progress("Indexing file $doneCount of $total · "+r.entry.name)
                if(now-lastLog>=20_000_000_000L) {
                    lastLog=now
                    android.util.Log.i("FmIndex","progress done=$doneCount total=$total processed=$processed reused=$reused elapsedMs="+
                        (now-started)/1_000_000+" readMs="+extractNs/1_000_000+" embedMs="+embeddingNs/1_000_000+" workers=$workers")
                }
            }
            // Normal end: the last batch must really be saved, or the pass is not a success.
            flush()
            saved=true
        } finally {
            pool.shutdownNow()
            // Stopped or failed part-way: keep everything already read, best effort.
            if(!saved) try { flush() } catch(_:Exception) {}
            try { pool.awaitTermination(2,TimeUnit.SECONDS) } catch(_:InterruptedException) { Thread.currentThread().interrupt() }
            recognizers.forEach { try { it.close() } catch(_:Exception) {} }
        }
        checkActive(); sharedPermission()
        val elapsed=(System.nanoTime()-started)/1_000_000
        android.util.Log.i("FmIndex","pass done processed=$processed reused=$reused skipped=$skipped total=$total elapsedMs=$elapsed limited=$limited")
        return ScanBatch("Processed $processed · reused $reused · removed 0 stale entries\n"+
            "Scan $elapsed ms · discovery 0 ms · extraction "+extractNs/1_000_000+" ms · embedding "+embeddingNs/1_000_000+
            " ms · embedding failures "+embeddingFailures+(if(limited) "\nMore files remain to index." else ""),limited)
    }

    private fun ReadResult.copyWith(state:String,detail:String)=ReadResult(entry,state,detail,parts,changed,extractNs)

    private data class StoredMeta(val size:Long, val modified:Long, val path:String, val mime:String, val model:String, val state:String)

    private fun scanEntries(root:String,files:List<Entry>,force:Boolean,progress:(String)->Unit,access:()->Unit,
        started:Long,discoveryNs:Long,budget:Int,shared:Boolean,reconcile:Boolean,onEmbedding:()->Unit={}):ScanBatch {
        val db=writableDatabase
        var extractNs=0L; var embeddingNs=0L; var embeddingFailures=0
        val existing: HashSet<String>? = if (reconcile) HashSet(files.size) else null
        val preloadedMeta: HashMap<String, StoredMeta>? = if (!force && files.size > 32) {
            val map = HashMap<String, StoredMeta>(minOf(files.size, 16_384))
            db.rawQuery("SELECT id,size,modified,path,mime,model,state FROM files WHERE root=?", arrayOf(root)).use { c ->
                while (c.moveToNext()) {
                    map[c.getString(0)] = StoredMeta(c.getLong(1), c.getLong(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6))
                }
            }
            map
        } else null
        var reused=0; var processed=0
        var limited=false
        var reportedEmbedding=false
        for ((i,entry) in files.withIndex()) {
            if ((i and 63) == 0) {
                checkActive()
                if (shared) access()
            } else {
                checkActive()
            }
            existing?.add(entry.id)
            val unchanged = !force && entry.modified>0 && entry.size>=0 && if (preloadedMeta != null) {
                val m = preloadedMeta[entry.id]
                m != null && m.size == entry.size && m.modified == entry.modified &&
                    m.path == entry.path && m.mime == entry.mime && m.model == identity &&
                    (shared || m.state !in setOf("error","partial","embedding_error"))
            } else {
                db.rawQuery(
                    "SELECT 1 FROM files WHERE root=? AND id=? AND size=? AND modified=? AND path=? AND mime=? AND model=? AND "+(if(shared) "1=1" else "state NOT IN ('error','partial','embedding_error')"),
                    arrayOf(root,entry.id,entry.size.toString(),entry.modified.toString(),entry.path,entry.mime,identity)).use { it.moveToFirst() }
            }
            if(unchanged) {
                reused++
                if (shared && (i == 0 || (i + 1) % 500 == 0)) progress("Checking file ${i+1} of ${files.size} · already indexed")
                continue
            }
            if(processed>=budget) { limited=true; break }
            if(shared) {
                access()
                val f=File(entry.uri.path ?: error("Missing local path"))
                if(!f.isFile || f.length()!=entry.size || f.lastModified()!=entry.modified) continue
            }
            progress(if (shared) "Indexing file ${i+1} of ${files.size} · ${entry.name}" else "Index "+(processed+1)+"/"+minOf(budget,files.size)+" · "+entry.path)
            var state:String; var detail=""
            val chunks=mutableListOf<Triple<String,String,ByteArray?>>()
            try {
                val extractionStarted=System.nanoTime()
                val parts=try { extract(entry) } finally { extractNs+=System.nanoTime()-extractionStarted }
                state=when {
                    parts.any{it.second.state=="partial"} -> "partial"
                    parts.any{it.second.state=="indexed"} -> "indexed"
                    else -> parts.first().second.state
                }
                var embeddingFailed=false
                for((label,extracted) in parts) for(part in Content.chunks(extracted.text)) {
                    checkActive()
                    val begin=System.nanoTime()
                    val vec=try {
                        if(embeddingFailed) null else encoder?.let { Retrieval.pack(vector(it,part.text)) }
                    } catch(e:Exception) {
                        if(e is InterruptedException || Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                        embeddingFailed=true
                        detail="Extraction: "+state+"; embedding: "+(e.message ?: e.javaClass.simpleName).take(350)
                        null
                    } finally { embeddingNs+=System.nanoTime()-begin }
                    if(vec!=null&&!reportedEmbedding){reportedEmbedding=true;onEmbedding()}
                    chunks.add(Triple(label+" · char "+part.offset,part.text,vec))
                }
                if(embeddingFailed) { state="embedding_error"; embeddingFailures++ }
            } catch(e:InterruptedException) { throw e }
            catch(e:SecurityException) { throw e }
            catch(e:Exception) { state="error"; detail=e.message?.take(400) ?: e.javaClass.simpleName; chunks.clear() }
            checkActive()
            if(shared) {
                val f=File(entry.uri.path ?: error("Missing local path"))
                if(!f.isFile || f.length()!=entry.size || f.lastModified()!=entry.modified) continue
            }
            db.beginTransactionNonExclusive()
            try {
                db.delete("files","root=? AND id=?",arrayOf(root,entry.id))
                db.insertOrThrow("files",null,ContentValues().apply {
                    put("root",root); put("id",entry.id); put("name",entry.name); put("path",entry.path); put("mime",entry.mime)
                    put("size",entry.size); put("modified",entry.modified); put("state",state); put("detail",detail); put("model",identity)
                })
                for((part,body,vec) in chunks) db.insertOrThrow("chunks",null,ContentValues().apply {
                    put("root",root); put("id",entry.id); put("part",part); put("body",body)
                    if(vec!=null) put("vector",vec)
                })
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            processed++
        }
        checkActive(); access()
        val obsolete=mutableListOf<String>()
        if(reconcile && !limited && existing != null) db.rawQuery("SELECT id FROM files WHERE root=?",arrayOf(root)).use { while(it.moveToNext()) if(it.getString(0) !in existing) obsolete.add(it.getString(0)) }
        db.beginTransactionNonExclusive()
        try {
            obsolete.forEach { db.delete("files","root=? AND id=?",arrayOf(root,it)) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return ScanBatch("Processed $processed · reused $reused · removed "+obsolete.size+" stale entries\n"+
            "Scan "+(System.nanoTime()-started)/1_000_000+" ms · discovery "+discoveryNs/1_000_000+
            " ms · extraction "+extractNs/1_000_000+" ms · embedding "+embeddingNs/1_000_000+
            " ms · embedding failures "+embeddingFailures+(if(limited) "\nMore files remain to index." else ""),limited)
    }
    private fun escapeLike(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            if (ch == '\\' || ch == '%' || ch == '_') append('\\')
            append(ch)
        }
    }

    private fun safeModelStatus(): String = try {
        modelStatus()
    } catch (e: InterruptedException) {
        throw e
    } catch (e: VirtualMachineError) {
        throw e
    } catch (_: Throwable) {
        "Local encoder unavailable; keyword only"
    }

    fun search(tree:Uri,query:String,semantic:Boolean,semanticOnly:Boolean=false):List<Retrieval.Hit> {
        permitted(tree)
        return searchRoot(tree.toString(),query,semantic,semanticOnly,20) { _,_,_->true }.also { permitted(tree) }
    }
    fun sharedSearch(snapshot:Recovery.Snapshot,query:String,limit:Int=60):Pair<List<Retrieval.Hit>,String> =
        sharedContentSearch(snapshot,query,Recovery.SearchScope(),limit,includeSemantic=true,maxSemanticMillis=3_000L)

    /**
     * Scoped, bounded, interruptible content search over persisted shared-storage chunks.
     * Lexical search runs in SQL without reading vector BLOBs; optional semantic scoring is time-bounded
     * so large indexes never stall goal planning or interactive search.
     */
    fun sharedContentSearch(
        snapshot: Recovery.Snapshot,
        query: String,
        scope: Recovery.SearchScope = Recovery.SearchScope(),
        limit: Int = 60,
        includeSemantic: Boolean = true,
        maxSemanticMillis: Long = 2_500L,
        /** Every word must appear (a project's name), so SQLite skips text with only one of them. */
        allTerms: Boolean = false
    ): Pair<List<Retrieval.Hit>, String> {
        sharedPermission()
        val current = snapshot.byPath
        val checked = HashMap<String, Boolean>()
        val status = if (includeSemantic) safeModelStatus() else "Keyword search"
        val useSemantic = includeSemantic && encoder != null
        val hits = searchRoot(
            root = sharedRoot(snapshot),
            query = query,
            semantic = useSemantic,
            semanticOnly = false,
            limit = limit,
            scope = scope,
            maxSemanticMillis = maxSemanticMillis,
            allTerms = allTerms
        ) { id, size, modified ->
            scope.includes(id) && checked.getOrPut(id) {
                val item = current[id]
                // Membership and scope come from the catalog; freshness from the file itself.
                item != null && Recovery.unchanged(Recovery.Item(item.file, id, size, modified))
            }
        }
        sharedPermission()
        return hits to status
    }

    /** Search persisted shared content without requiring a fresh whole-device census. */
    fun sharedSearch(root:File,query:String,limit:Int=80,scope:Recovery.SearchScope=Recovery.SearchScope()):Pair<List<Retrieval.Hit>,String> {
        sharedPermission()
        val base=root.canonicalFile
        val status=safeModelStatus()
        val checked=HashMap<String,Boolean>()
        val hits=searchRoot(
            root = "shared:"+base.absolutePath,
            query = query,
            semantic = encoder!=null,
            semanticOnly = false,
            limit = limit,
            scope = scope,
            maxSemanticMillis = 3_000L
        ) { id,size,modified ->
            scope.includes(id) && checked.getOrPut(id) {
                val file=File(base,id)
                Recovery.unchanged(Recovery.Item(file,id,size,modified))
            }
        }
        sharedPermission()
        return hits to status
    }

    private fun searchRoot(
        root: String,
        query: String,
        semantic: Boolean,
        semanticOnly: Boolean,
        limit: Int,
        scope: Recovery.SearchScope = Recovery.SearchScope(),
        maxSemanticMillis: Long = Long.MAX_VALUE,
        allTerms: Boolean = false,
        valid: (String, Long, Long) -> Boolean
    ): List<Retrieval.Hit> {
        checkActive()
        if (semantic) modelStatus()
        val q = Retrieval.tokens(query)
        val v = if (semantic) vector(encoder ?: error("Index files to initialize the local encoder"), query) else null
        val lexical = mutableMapOf<String, Retrieval.Hit>()
        val neural = mutableMapOf<String, Retrieval.Hit>()
        val db = readableDatabase

        // 1. Fast lexical pass: never fetches vector BLOBs and pushes scope + LIKE token pre-filter into SQLite.
        if (!semanticOnly && q.isNotEmpty()) {
            val lexArgs = ArrayList<String>()
            lexArgs.add(root)
            val lexSql = buildString {
                append("SELECT f.id,f.name,f.path,c.part,c.body,f.size,f.modified FROM files f LEFT JOIN chunks c ON f.root=c.root AND f.id=c.id WHERE f.root=?")
                if (scope.folder.isNotEmpty()) {
                    append(" AND f.path>=? AND f.path<?")
                    lexArgs.add(scope.folder + "/")
                    lexArgs.add(scope.folder + "0")
                }
                val canUseSqlPrefilter = q.isNotEmpty() &&
                    q.size <= 20 &&
                    q.all { token -> token.isNotEmpty() && token.all { c -> (c in 'a'..'z') || (c in '0'..'9') || c == '_' } }
                if (canUseSqlPrefilter) {
                    append(" AND (")
                    q.forEachIndexed { idx, token ->
                        if (idx > 0) append(if (allTerms) " AND " else " OR ")
                        append("(c.body LIKE ? ESCAPE '\\' OR f.path LIKE ? ESCAPE '\\')")
                        val pat = "%${escapeLike(token)}%"
                        lexArgs.add(pat)
                        lexArgs.add(pat)
                    }
                    append(")")
                }
            }
            db.rawQuery(lexSql, lexArgs.toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    checkActive()
                    val id = c.getString(0)
                    if (!valid(id, c.getLong(5), c.getLong(6))) continue
                    val path = c.getString(2)
                    val body = c.getString(4) ?: ""
                    val score = maxOf(Retrieval.keyword(q, body), Retrieval.keyword(q, path) * 0.5)
                    if (score > 0.0 && score > (lexical[id]?.lexical ?: 0.0)) {
                        lexical[id] = Retrieval.Hit(
                            id = id,
                            name = c.getString(1),
                            path = path,
                            part = c.getString(3) ?: "metadata only",
                            text = body,
                            lexical = score,
                            semantic = null
                        )
                    }
                }
            }
        }

        // 2. Optional neural pass: only scans rows with non-null vectors matching current model & scope, time-bounded.
        if (v != null) {
            val deadlineNs = if (maxSemanticMillis == Long.MAX_VALUE) Long.MAX_VALUE
            else System.nanoTime() + maxSemanticMillis * 1_000_000L
            val vecArgs = ArrayList<String>()
            vecArgs.add(root)
            vecArgs.add(identity)
            val vecSql = buildString {
                append("SELECT f.id,f.name,f.path,c.part,c.body,c.vector,f.size,f.modified FROM files f JOIN chunks c ON f.root=c.root AND f.id=c.id WHERE f.root=? AND f.model=? AND c.vector IS NOT NULL")
                if (scope.folder.isNotEmpty()) {
                    append(" AND f.path>=? AND f.path<?")
                    vecArgs.add(scope.folder + "/")
                    vecArgs.add(scope.folder + "0")
                }
            }
            var rowCount = 0
            db.rawQuery(vecSql, vecArgs.toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    checkActive()
                    if ((++rowCount and 63) == 0 && System.nanoTime() > deadlineNs) break
                    val id = c.getString(0)
                    if (!valid(id, c.getLong(6), c.getLong(7))) continue
                    val sim = Retrieval.cosine(v, Retrieval.unpack(c.getBlob(5)))
                    if (sim > 0.0 && sim > (neural[id]?.semantic ?: 0.0)) {
                        val path = c.getString(2)
                        val body = c.getString(4) ?: ""
                        val lexScore = if (semanticOnly) 0.0 else maxOf(Retrieval.keyword(q, body), Retrieval.keyword(q, path) * 0.5)
                        neural[id] = Retrieval.Hit(
                            id = id,
                            name = c.getString(1),
                            path = path,
                            part = c.getString(3) ?: "metadata only",
                            text = body,
                            lexical = lexScore,
                            semantic = sim
                        )
                    }
                }
            }
        }
        return if (semanticOnly) neural.values.sortedByDescending { it.semantic }.take(limit)
        else Retrieval.rank(lexical.values + neural.values, limit)
    }
    data class Trial(val mode:String,val millis:Long,val rank:Int?)
    fun compare(tree:Uri,query:String,expectedPath:String):List<Trial> {
        permitted(tree)
        require(readableDatabase.rawQuery("SELECT 1 FROM files WHERE root=? AND path=?",arrayOf(tree.toString(),expectedPath)).use { it.moveToFirst() }) { "Expected path must exactly match an indexed file" }
        modelStatus()
        require(stats(tree).let { it.chunks>0 && it.embedded==it.chunks }) { "Rescan with the current model: all extracted chunks must have vectors" }
        return listOf("Keyword","Semantic","Hybrid").map { mode ->
            val start=System.nanoTime()
            val hits=search(tree,query,mode!="Keyword",mode=="Semantic")
            val elapsed=(System.nanoTime()-start)/1_000_000
            val position=hits.indexOfFirst { it.path==expectedPath }
            Trial(mode,elapsed,if(position<0) null else position+1)
        }
    }
    fun issues(tree:Uri):String {
        permitted(tree)
        val result=mutableListOf<String>()
        readableDatabase.rawQuery("SELECT path,state,detail FROM files WHERE root=? AND state!='indexed' ORDER BY path LIMIT 100",arrayOf(tree.toString())).use {
            while(it.moveToNext()) result.add(it.getString(0)+" · "+it.getString(1)+" "+it.getString(2))
        }
        return result.joinToString("\n").ifBlank { "No incomplete files in current catalog" }
    }
    fun dispose() { encoder?.close(); encoder=null; if(ocrDelegate.isInitialized()) ocr.close(); close() }
}
