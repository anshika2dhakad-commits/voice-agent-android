package com.voiceagent.app.knowledge

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import com.voiceagent.app.safety.SafetyGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LocalFileMatch(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val relativePath: String,
    val dateModifiedSeconds: Long
)

data class FileSearchQuery(
    val queryText: String,
    val pdfOnly: Boolean = false,
    val downloadsOnly: Boolean = false,
    val latestOnly: Boolean = false
)

sealed class FileOpenOutcome {
    data class Opened(val file: LocalFileMatch) : FileOpenOutcome()
    data class NotFound(val reason: String) : FileOpenOutcome()
}

/**
 * Local MediaStore file search and safe opener respecting [SafetyGuard] excluded folders.
 */
object FileSearchManager {

    private const val TAG = "VoiceAgent"

    private val LATEST_PDF_REGEX = Regex(
        "^(?:find|open|show|get)?\\s*(?:my\\s+)?(?:latest|newest|recent|last)\\s+pdf(?:\\s+file)?$",
        RegexOption.IGNORE_CASE
    )
    private val NAMED_PDF_REGEX = Regex(
        "^(?:find|open|show|search(?:\\s+for)?)\\s+(?:my\\s+)?(.+?)\\s+pdf(?:\\s+file)?$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_DOWNLOADS_REGEX = Regex(
        "^(?:search|find|check|look\\s+in)\\s+(?:my\\s+)?downloads?(?:\\s+folder)?\\s+(?:for\\s+)?(.+)$",
        RegexOption.IGNORE_CASE
    )
    private val FIND_FILE_REGEX = Regex(
        "^(?:find|open|search\\s+(?:for)?)\\s+(?:my\\s+)?(?:file|document|pdf)\\s+(?:named\\s+|called\\s+)?(.+)$",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_FILES_FOR_REGEX = Regex(
        "^search\\s+(?:my\\s+)?files?\\s+for\\s+(.+)$",
        RegexOption.IGNORE_CASE
    )

    /**
     * Parses supported local file search voice commands, or returns null if unrelated.
     */
    fun parseFileSearchCommand(command: String): FileSearchQuery? {
        val clean = command.trim().trimEnd('.', ',', '?', '!').trim()
        if (clean.isEmpty()) return null
        val lower = clean.lowercase()

        SEARCH_DOWNLOADS_REGEX.matchEntire(clean)?.let { match ->
            val q = match.groupValues[1].trim()
            if (q.isNotEmpty()) {
                val wantsPdf = q.contains("pdf", ignoreCase = true)
                val cleanedQ = q.replace(Regex("\\bpdfs?\\b", RegexOption.IGNORE_CASE), "").trim()
                return FileSearchQuery(
                    queryText = cleanedQ,
                    pdfOnly = wantsPdf,
                    downloadsOnly = true,
                    latestOnly = cleanedQ.isEmpty() ||
                        cleanedQ.equals("latest", ignoreCase = true) ||
                        cleanedQ.equals("recent", ignoreCase = true)
                )
            }
        }

        if (lower.contains("latest pdf") ||
            lower.contains("recent pdf") ||
            lower.contains("newest pdf") ||
            LATEST_PDF_REGEX.matches(clean)
        ) {
            return FileSearchQuery(queryText = "", pdfOnly = true, downloadsOnly = false, latestOnly = true)
        }

        NAMED_PDF_REGEX.matchEntire(clean)?.let { match ->
            val rawName = match.groupValues[1].trim()
            val cleanedName = rawName
                .replace(Regex("^(?:the|a|an)\\s+", RegexOption.IGNORE_CASE), "")
                .trim()
            if (cleanedName.isNotEmpty() && cleanedName !in setOf("latest", "newest", "recent", "last")) {
                return FileSearchQuery(queryText = cleanedName, pdfOnly = true)
            }
        }

        SEARCH_FILES_FOR_REGEX.matchEntire(clean)?.let { match ->
            val q = match.groupValues[1].trim()
            if (q.isNotEmpty()) {
                return FileSearchQuery(queryText = q)
            }
        }

        FIND_FILE_REGEX.matchEntire(clean)?.let { match ->
            val q = match.groupValues[1].trim()
            if (q.isNotEmpty()) {
                val wantsPdf = clean.lowercase().contains(" pdf ") || q.lowercase().endsWith(".pdf")
                return FileSearchQuery(queryText = q, pdfOnly = wantsPdf)
            }
        }

        return null
    }

    /**
     * Pure helper checking if a file metadata entry satisfies [query] and is NOT inside [excludedFolders].
     */
    fun matchesCandidate(
        displayName: String,
        relativePath: String,
        mimeType: String,
        query: FileSearchQuery,
        excludedFolders: List<String>
    ): Boolean {
        val combinedPath = "$relativePath/$displayName"
        if (SafetyGuard.isExcludedPath(combinedPath, excludedFolders)) {
            return false
        }

        if (query.downloadsOnly) {
            val pathLower = relativePath.lowercase()
            if (!pathLower.contains("download")) {
                return false
            }
        }

        if (query.pdfOnly) {
            val isPdf = mimeType.equals("application/pdf", ignoreCase = true) ||
                displayName.endsWith(".pdf", ignoreCase = true)
            if (!isPdf) return false
        }

        val terms = query.queryText
            .lowercase()
            .split(Regex("\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (terms.isEmpty()) {
            return true
        }

        val haystack = displayName.lowercase()
        return terms.all { term -> haystack.contains(term) }
    }

    /**
     * Searches MediaStore for matching non-excluded files and launches ACTION_VIEW for the best match.
     */
    suspend fun searchAndOpen(context: Context, query: FileSearchQuery): FileOpenOutcome =
        withContext(Dispatchers.IO) {
            val matches = queryMediaStore(context, query)
            val best = matches.firstOrNull()
                ?: return@withContext FileOpenOutcome.NotFound(
                    buildNotFoundMessage(query)
                )

            val opened = openMatch(context, best)
            if (opened) {
                FileOpenOutcome.Opened(best)
            } else {
                FileOpenOutcome.NotFound("Found '${best.displayName}', but no app could open it.")
            }
        }

    private fun queryMediaStore(context: Context, query: FileSearchQuery): List<LocalFileMatch> {
        val excluded = SafetyGuard.getExcludedFolders(context)
        val collection: Uri = if (query.downloadsOnly && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Files.getContentUri("external")
        }

        val pathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.MediaColumns.RELATIVE_PATH
        } else {
            @Suppress("DEPRECATION")
            MediaStore.MediaColumns.DATA
        }

        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            pathColumn,
            MediaStore.MediaColumns.DATE_MODIFIED
        )

        val results = mutableListOf<LocalFileMatch>()
        try {
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val pathCol = cursor.getColumnIndex(pathColumn)
                val dateCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)

                var scanned = 0
                while (cursor.moveToNext() && scanned < 600) {
                    scanned++
                    val id = if (idCol >= 0) cursor.getLong(idCol) else continue
                    val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                    if (name.isBlank()) continue
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else ""
                    val path = if (pathCol >= 0) cursor.getString(pathCol).orEmpty() else ""
                    val date = if (dateCol >= 0) cursor.getLong(dateCol) else 0L

                    if (matchesCandidate(name, path, mime, query, excluded)) {
                        val contentUri = ContentUris.withAppendedId(collection, id)
                        val resolvedMime = when {
                            mime.isNotBlank() -> mime
                            name.endsWith(".pdf", ignoreCase = true) -> "application/pdf"
                            else -> "*/*"
                        }
                        results.add(
                            LocalFileMatch(
                                uri = contentUri,
                                displayName = name,
                                mimeType = resolvedMime,
                                relativePath = path,
                                dateModifiedSeconds = date
                            )
                        )
                        if (results.size >= 10) break
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "MediaStore query lacked storage permission: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "MediaStore file search failed", e)
        }
        return results
    }

    private fun openMatch(context: Context, match: LocalFileMatch): Boolean {
        return try {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(match.uri, match.mimeType)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(viewIntent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open local file ${match.displayName}", e)
            false
        }
    }

    private fun buildNotFoundMessage(query: FileSearchQuery): String {
        return when {
            query.latestOnly && query.pdfOnly -> "I couldn't find any PDF files on your device."
            query.downloadsOnly -> "I couldn't find '${query.queryText}' in Downloads."
            query.queryText.isNotBlank() -> "I couldn't find a file matching '${query.queryText}'."
            else -> "No matching files were found."
        }
    }
}
