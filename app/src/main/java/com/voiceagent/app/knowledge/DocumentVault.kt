package com.voiceagent.app.knowledge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.voiceagent.app.safety.SafetyGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.ln

data class VaultDocument(
    val id: String,
    val title: String,
    val sourceType: String,
    val timestamp: Long,
    val chunks: List<String>
)

data class VaultSnippet(
    val documentId: String,
    val documentTitle: String,
    val sourceType: String,
    val chunkIndex: Int,
    val score: Double,
    val text: String
)

data class IngestOutcome(
    val success: Boolean,
    val message: String,
    val document: VaultDocument? = null
)

/**
 * Local Document Vault supporting offline PDF text extraction, ML Kit image OCR,
 * plain text ingestion, ~400-char overlapping chunking, and local BM25 retrieval.
 */
object DocumentVault {

    private const val TAG = "VoiceAgent"
    private const val VAULT_FILE_NAME = "document_vault.json"
    private const val DEFAULT_CHUNK_SIZE = 400
    private const val DEFAULT_CHUNK_OVERLAP = 80
    private const val MAX_STORED_CHARS = 250_000
    private const val BM25_K1 = 1.5
    private const val BM25_B = 0.75

    private val pdfBoxInitialized = AtomicBoolean(false)
    private val storageLock = Any()

    private val STOP_WORDS = setOf(
        "a", "an", "and", "are", "as", "at", "be", "by", "did", "do", "does",
        "for", "from", "had", "has", "have", "how", "i", "in", "is", "it", "its",
        "me", "my", "of", "on", "or", "our", "say", "said", "that", "the", "this",
        "to", "was", "were", "what", "when", "where", "which", "who", "will", "with", "you", "your"
    )

    private val TOKEN_REGEX = Regex("[a-z0-9]+")

    /**
     * Initializes PDFBox resources once per process.
     */
    fun init(context: Context) {
        if (pdfBoxInitialized.compareAndSet(false, true)) {
            try {
                PDFBoxResourceLoader.init(context.applicationContext)
            } catch (e: Exception) {
                pdfBoxInitialized.set(false)
                Log.e(TAG, "Failed to initialize PDFBoxResourceLoader", e)
            }
        }
    }

    /**
     * Extracts text locally from a PDF, image (OCR), or plain text [uri] and saves its chunks.
     */
    suspend fun ingestUri(
        context: Context,
        uri: Uri,
        explicitTitle: String? = null
    ): IngestOutcome = withContext(Dispatchers.IO) {
        try {
            val resolver = context.contentResolver
            val resolvedName = explicitTitle?.takeIf { it.isNotBlank() }
                ?: queryDisplayName(context, uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "Shared Document"

            val excludedFolders = SafetyGuard.getExcludedFolders(context)
            val fullHint = listOfNotNull(uri.path, resolvedName).joinToString("/")
            if (SafetyGuard.isExcludedPath(fullHint, excludedFolders)) {
                return@withContext IngestOutcome(
                    success = false,
                    message = "Skipped '$resolvedName': matches an excluded privacy folder."
                )
            }

            val mimeType = resolver.getType(uri).orEmpty().lowercase()
            val lowerName = resolvedName.lowercase()
            val (sourceType, extracted) = when {
                mimeType.contains("pdf") || lowerName.endsWith(".pdf") -> {
                    "pdf" to extractPdfText(context, uri)
                }
                mimeType.startsWith("image/") ||
                    lowerName.endsWith(".png") ||
                    lowerName.endsWith(".jpg") ||
                    lowerName.endsWith(".jpeg") ||
                    lowerName.endsWith(".webp") -> {
                    "image" to extractImageOcr(context, uri)
                }
                mimeType.startsWith("text/") ||
                    lowerName.endsWith(".txt") ||
                    lowerName.endsWith(".md") ||
                    lowerName.endsWith(".csv") ||
                    lowerName.endsWith(".json") -> {
                    "text" to extractPlainText(context, uri)
                }
                else -> {
                    // Attempt plain text fallback
                    "text" to extractPlainText(context, uri)
                }
            }

            ingestTextInternal(context, resolvedName, extracted, sourceType)
        } catch (e: Exception) {
            Log.e(TAG, "DocumentVault.ingestUri failed", e)
            IngestOutcome(false, "Could not read document: ${e.message ?: "unknown error"}")
        }
    }

    /**
     * Saves plain shared text (e.g. from Share -> Assistant text snippets) into the vault.
     */
    suspend fun ingestText(
        context: Context,
        title: String,
        rawText: String,
        sourceType: String = "text"
    ): IngestOutcome = withContext(Dispatchers.IO) {
        ingestTextInternal(context, title, rawText, sourceType)
    }

    private fun ingestTextInternal(
        context: Context,
        rawTitle: String,
        rawText: String,
        sourceType: String
    ): IngestOutcome {
        val cleaned = rawText
            .replace("\r\n", "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
            .take(MAX_STORED_CHARS)

        if (cleaned.isBlank()) {
            return IngestOutcome(
                success = false,
                message = "No readable text found in '$rawTitle'."
            )
        }

        val chunks = chunkText(cleaned, DEFAULT_CHUNK_SIZE, DEFAULT_CHUNK_OVERLAP)
        if (chunks.isEmpty()) {
            return IngestOutcome(
                success = false,
                message = "Could not extract searchable chunks from '$rawTitle'."
            )
        }

        val doc = VaultDocument(
            id = UUID.randomUUID().toString(),
            title = rawTitle.trim().ifEmpty { "Saved Document" },
            sourceType = sourceType,
            timestamp = System.currentTimeMillis(),
            chunks = chunks
        )

        synchronized(storageLock) {
            val existing = loadDocumentsInternal(context).toMutableList()
            // Replace previous version if exact same title and sourceType already exists
            existing.removeAll {
                it.title.equals(doc.title, ignoreCase = true) && it.sourceType == doc.sourceType
            }
            existing.add(0, doc)
            saveDocumentsInternal(context, existing)
        }

        Log.d(TAG, "DocumentVault saved '${doc.title}' (${doc.chunks.size} chunks, $sourceType)")
        return IngestOutcome(
            success = true,
            message = "Saved '${doc.title}' to Document Vault (${doc.chunks.size} chunks).",
            document = doc
        )
    }

    fun listDocuments(context: Context): List<VaultDocument> {
        synchronized(storageLock) {
            return loadDocumentsInternal(context)
        }
    }

    fun deleteDocument(context: Context, documentId: String): Boolean {
        synchronized(storageLock) {
            val current = loadDocumentsInternal(context).toMutableList()
            val removed = current.removeAll { it.id == documentId }
            if (removed) {
                saveDocumentsInternal(context, current)
            }
            return removed
        }
    }

    fun clearAll(context: Context) {
        synchronized(storageLock) {
            saveDocumentsInternal(context, emptyList())
        }
    }

    /**
     * Splits [text] into ~[chunkSize]-character overlapping chunks while avoiding mid-word cuts.
     */
    fun chunkText(
        text: String,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        overlap: Int = DEFAULT_CHUNK_OVERLAP
    ): List<String> {
        val normalized = text.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return emptyList()
        if (chunkSize <= 0) return listOf(normalized)
        if (normalized.length <= chunkSize) return listOf(normalized)

        val safeOverlap = overlap.coerceIn(0, chunkSize / 2)
        val chunks = mutableListOf<String>()
        var start = 0

        while (start < normalized.length) {
            val targetEnd = (start + chunkSize).coerceAtMost(normalized.length)
            var actualEnd = targetEnd
            if (targetEnd < normalized.length) {
                val minBreak = start + (chunkSize / 2)
                val lastSpace = normalized.lastIndexOf(' ', startIndex = targetEnd)
                if (lastSpace > minBreak) {
                    actualEnd = lastSpace
                }
            }

            val piece = normalized.substring(start, actualEnd).trim()
            if (piece.isNotEmpty()) {
                chunks.add(piece)
            }

            if (actualEnd >= normalized.length) {
                break
            }
            val nextStart = (actualEnd - safeOverlap).coerceAtLeast(start + 1)
            start = nextStart
        }

        return chunks
    }

    /**
     * Searches saved documents in [context] and returns up to [topK] redacted BM25 snippets.
     */
    fun searchChunks(
        context: Context,
        query: String,
        topK: Int = 3
    ): List<VaultSnippet> {
        val docs = listDocuments(context)
        val customKeywords = SafetyGuard.getCustomRedactedKeywords(context)
        return searchChunks(
            query = query,
            documents = docs,
            topK = topK,
            customRedactedKeywords = customKeywords
        )
    }

    /**
     * Pure-Kotlin local BM25 search across [documents], redacting returned snippet text via [SafetyGuard].
     */
    fun searchChunks(
        query: String,
        documents: List<VaultDocument>,
        topK: Int = 3,
        customRedactedKeywords: List<String>? = null
    ): List<VaultSnippet> {
        if (query.isBlank() || documents.isEmpty() || topK <= 0) {
            return emptyList()
        }

        val queryTerms = tokenize(query)
        if (queryTerms.isEmpty()) {
            return emptyList()
        }

        data class ChunkEntry(
            val doc: VaultDocument,
            val chunkIndex: Int,
            val text: String,
            val tokens: List<String>,
            val termFreq: Map<String, Int>,
            val titleTokens: Set<String>
        )

        val entries = mutableListOf<ChunkEntry>()
        for (doc in documents) {
            val titleTokens = tokenize(doc.title).toSet()
            doc.chunks.forEachIndexed { idx, chunk ->
                val tokens = tokenize(chunk)
                if (tokens.isNotEmpty()) {
                    val tf = HashMap<String, Int>()
                    for (token in tokens) {
                        tf[token] = (tf[token] ?: 0) + 1
                    }
                    entries.add(ChunkEntry(doc, idx, chunk, tokens, tf, titleTokens))
                }
            }
        }

        if (entries.isEmpty()) return emptyList()

        val totalDocs = entries.size.toDouble()
        val avgLen = entries.sumOf { it.tokens.size }.toDouble() / totalDocs
        val uniqueQueryTerms = queryTerms.distinct()

        val dfMap = HashMap<String, Int>()
        for (term in uniqueQueryTerms) {
            dfMap[term] = entries.count { (it.termFreq[term] ?: 0) > 0 }
        }

        val scored = mutableListOf<VaultSnippet>()
        for (entry in entries) {
            var score = 0.0
            val docLen = entry.tokens.size.toDouble()
            for (term in uniqueQueryTerms) {
                val tf = entry.termFreq[term] ?: 0
                if (tf > 0) {
                    val df = (dfMap[term] ?: 0).toDouble()
                    val idf = ln(((totalDocs - df + 0.5) / (df + 0.5)) + 1.0).coerceAtLeast(0.1)
                    val numerator = tf * (BM25_K1 + 1.0)
                    val denominator = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (docLen / avgLen))
                    score += idf * (numerator / denominator)
                } else if (term in entry.titleTokens) {
                    score += 0.35
                }
            }
            if (score > 0.0) {
                val safeTitle = SafetyGuard.redactSensitiveText(
                    input = entry.doc.title,
                    customKeywords = customRedactedKeywords ?: emptyList()
                )
                val safeText = SafetyGuard.redactSensitiveText(
                    input = entry.text,
                    customKeywords = customRedactedKeywords ?: emptyList()
                )
                scored.add(
                    VaultSnippet(
                        documentId = entry.doc.id,
                        documentTitle = safeTitle,
                        sourceType = entry.doc.sourceType,
                        chunkIndex = entry.chunkIndex,
                        score = score,
                        text = safeText
                    )
                )
            }
        }

        return scored
            .sortedByDescending { it.score }
            .take(topK)
    }

    private fun tokenize(text: String): List<String> {
        val rawTokens = TOKEN_REGEX.findAll(text.lowercase()).map { it.value }.toList()
        val filtered = rawTokens.filter { it.length > 1 && it !in STOP_WORDS }
        return filtered.ifEmpty { rawTokens }
    }

    private fun extractPdfText(context: Context, uri: Uri): String {
        init(context)
        context.contentResolver.openInputStream(uri)?.use { stream ->
            PDDocument.load(stream).use { pdf ->
                val stripper = PDFTextStripper()
                return stripper.getText(pdf).orEmpty()
            }
        }
        return ""
    }

    private suspend fun extractImageOcr(context: Context, uri: Uri): String {
        val image = InputImage.fromFilePath(context, uri)
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    try {
                        recognizer.close()
                    } catch (_: Exception) {
                    }
                    if (cont.isActive) {
                        cont.resume(result.text.orEmpty())
                    }
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "ML Kit OCR failed", e)
                    try {
                        recognizer.close()
                    } catch (_: Exception) {
                    }
                    if (cont.isActive) {
                        cont.resume("")
                    }
                }
        }
    }

    private fun extractPlainText(context: Context, uri: Uri): String {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        return ""
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "queryDisplayName failed: ${e.message}")
            null
        }
    }

    private fun loadDocumentsInternal(context: Context): List<VaultDocument> {
        val file = File(context.filesDir, VAULT_FILE_NAME)
        if (!file.exists()) return emptyList()
        return try {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) return emptyList()
            val array = JSONArray(raw)
            val result = mutableListOf<VaultDocument>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val title = obj.optString("title", "").trim()
                if (id.isEmpty() || title.isEmpty()) continue
                val sourceType = obj.optString("sourceType", "text")
                val timestamp = obj.optLong("timestamp", 0L)
                val chunksJson = obj.optJSONArray("chunks") ?: JSONArray()
                val chunks = mutableListOf<String>()
                for (j in 0 until chunksJson.length()) {
                    val c = chunksJson.optString(j, "").trim()
                    if (c.isNotEmpty()) chunks.add(c)
                }
                if (chunks.isNotEmpty()) {
                    result.add(VaultDocument(id, title, sourceType, timestamp, chunks))
                }
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load document_vault.json", e)
            emptyList()
        }
    }

    private fun saveDocumentsInternal(context: Context, documents: List<VaultDocument>) {
        try {
            val array = JSONArray()
            for (doc in documents) {
                val obj = JSONObject().apply {
                    put("id", doc.id)
                    put("title", doc.title)
                    put("sourceType", doc.sourceType)
                    put("timestamp", doc.timestamp)
                    put("chunks", JSONArray(doc.chunks))
                }
                array.put(obj)
            }
            File(context.filesDir, VAULT_FILE_NAME).writeText(array.toString(), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save document_vault.json", e)
        }
    }
}
