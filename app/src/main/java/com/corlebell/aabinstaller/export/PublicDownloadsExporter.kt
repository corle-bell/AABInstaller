package com.corlebell.aabinstaller.export

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.corlebell.aabinstaller.R
import com.corlebell.aabinstaller.download.PackageKindResolver
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

data class ExportItem(
    val source: File,
    val displayName: String
)

sealed class ExportOutcome {
    data class Saved(val savedName: String, val requestedName: String) : ExportOutcome() {
        val renamed: Boolean get() = savedName != requestedName
    }

    data class Missing(val displayName: String) : ExportOutcome()
    data class Failed(val displayName: String, val reason: String) : ExportOutcome()
}

/**
 * 把应用私有目录里的 APK / AAB 复制到公共「下载」目录。
 * Android 10（API 29）及以上走 MediaStore；更早版本直接写公共 Download 目录（调用前需已获得写入权限）。
 */
object PublicDownloadsExporter {

    private const val MAX_NAME_LENGTH = 120
    private const val COPY_BUFFER = 1024 * 1024

    fun apkSetItems(sourceLabel: String?, apks: List<File>): List<ExportItem> {
        val prefix = sourcePrefix(sourceLabel)
        return apks.map { apk ->
            val raw = if (prefix.isNullOrBlank()) apk.name else "$prefix-${apk.name}"
            ExportItem(apk, raw)
        }
    }

    /**
     * 逐个复制。[outcomes] 会在每个文件成功或失败后追加，便于取消时保留已完成的结果。
     * 复制过程中若线程被中断，会删掉未写完的目标并抛出 [kotlinx.coroutines.CancellationException]。
     */
    fun export(
        context: Context,
        items: List<ExportItem>,
        outcomes: MutableList<ExportOutcome>,
        onProgress: (index: Int, total: Int, name: String) -> Unit = { _, _, _ -> }
    ) {
        if (items.isEmpty()) return
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStore(appContext, items, outcomes, onProgress)
        } else {
            exportWithPublicDirectory(appContext, items, outcomes, onProgress)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportWithMediaStore(
        context: Context,
        items: List<ExportItem>,
        outcomes: MutableList<ExportOutcome>,
        onProgress: (index: Int, total: Int, name: String) -> Unit
    ) {
        val allocator = NameAllocator { name -> mediaStoreNameExists(context, name) }
        items.forEachIndexed { index, item ->
            throwIfInterrupted()
            onProgress(index, items.size, item.displayName)
            outcomes += exportOneMediaStore(context, item, allocator)
        }
    }

    private fun exportWithPublicDirectory(
        context: Context,
        items: List<ExportItem>,
        outcomes: MutableList<ExportOutcome>,
        onProgress: (index: Int, total: Int, name: String) -> Unit
    ) {
        val dir = publicDownloadDir()
        if (dir == null) {
            val reason = context.getString(R.string.export_storage_unavailable)
            items.forEach { outcomes += ExportOutcome.Failed(displayNameOf(it), reason) }
            return
        }
        if (!dir.exists() && !dir.mkdirs()) {
            val reason = context.getString(R.string.export_cannot_create_dir)
            items.forEach { outcomes += ExportOutcome.Failed(displayNameOf(it), reason) }
            return
        }
        val allocator = NameAllocator { name -> File(dir, name).exists() }
        items.forEachIndexed { index, item ->
            throwIfInterrupted()
            onProgress(index, items.size, item.displayName)
            outcomes += exportOneLegacy(context, dir, item, allocator)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportOneMediaStore(
        context: Context,
        item: ExportItem,
        allocator: NameAllocator
    ): ExportOutcome {
        val requested = fitDisplayName(item.displayName, item.source.name)
        val source = validateSource(context, item, requested)
            ?: return missingOrFailed(context, item, requested)

        var lastConflict: Throwable? = null
        repeat(8) {
            throwIfInterrupted()
            val name = try {
                allocator.allocate(requested)
            } catch (_: IOException) {
                return ExportOutcome.Failed(requested, context.getString(R.string.export_too_many_names))
            }
            val uri = try {
                insertDownload(context, name)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (!isNameConflict(t)) {
                    return ExportOutcome.Failed(requested, reasonFor(context, t))
                }
                lastConflict = t
                return@repeat
            }
            if (uri == null) {
                lastConflict = IOException("insert returned null")
                return@repeat
            }
            return try {
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    source.inputStream().use { input -> copy(input, output, source.length()) }
                } ?: throw IOException("null stream")
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                if (context.contentResolver.update(uri, done, null, null) != 1) {
                    throw IOException("pending")
                }
                val saved = readDisplayName(context, uri) ?: name
                ExportOutcome.Saved(saved, requested)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                context.contentResolver.delete(uri, null, null)
                throw e
            } catch (t: Throwable) {
                context.contentResolver.delete(uri, null, null)
                if (isNameConflict(t)) {
                    lastConflict = t
                    return@repeat
                }
                return ExportOutcome.Failed(requested, reasonFor(context, t))
            }
        }
        return ExportOutcome.Failed(
            requested,
            reasonFor(context, lastConflict ?: IOException("insert failed"))
        )
    }

    private fun exportOneLegacy(
        context: Context,
        dir: File,
        item: ExportItem,
        allocator: NameAllocator
    ): ExportOutcome {
        val requested = fitDisplayName(item.displayName, item.source.name)
        val source = validateSource(context, item, requested)
            ?: return missingOrFailed(context, item, requested)

        var dest: File? = null
        var created = false
        return try {
            var attempts = 0
            while (!created) {
                if (attempts >= 8) {
                    return ExportOutcome.Failed(
                        requested,
                        context.getString(R.string.export_too_many_names)
                    )
                }
                attempts++
                val reservedName = allocator.allocate(requested)
                dest = File(dir, reservedName)
                created = dest.createNewFile()
            }
            val file = dest ?: return ExportOutcome.Failed(
                requested,
                context.getString(R.string.export_failed_generic)
            )
            FileOutputStream(file).use { output ->
                source.inputStream().use { input -> copy(input, output, source.length()) }
                output.fd.sync()
            }
            ExportOutcome.Saved(file.name, requested)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            if (created) dest?.delete()
            throw e
        } catch (t: Throwable) {
            if (created) dest?.delete()
            val reason = if (t is IOException && t.message == "TOO_MANY") {
                context.getString(R.string.export_too_many_names)
            } else {
                reasonFor(context, t)
            }
            ExportOutcome.Failed(requested, reason)
        }.also { outcome ->
            val written = dest
            if (outcome is ExportOutcome.Saved && written != null) {
                // 扫描失败不影响已经写入的文件
                runCatching {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(written.absolutePath),
                        arrayOf(mimeFor(written.name)),
                        null
                    )
                }
            }
        }
    }

    /**
     * @return 可复制的应用内文件；文件不存在时返回 null 且调用方应报缺失；
     * 存在但不可导出时也返回 null，调用方结合 [item] 区分。
     */
    private fun validateSource(context: Context, item: ExportItem, requested: String): File? {
        val source = item.source
        if (!source.isFile) return null
        if (source.length() <= 0L) return null
        val canonical = try {
            source.canonicalFile
        } catch (_: IOException) {
            return null
        }
        if (!isInsideAppStorage(context, canonical)) return null
        if (requested.isBlank()) return null
        return canonical
    }

    private fun missingOrFailed(context: Context, item: ExportItem, requested: String): ExportOutcome {
        if (!item.source.isFile) return ExportOutcome.Missing(requested)
        if (item.source.length() <= 0L) {
            return ExportOutcome.Failed(requested, context.getString(R.string.export_empty_file))
        }
        return ExportOutcome.Failed(requested, context.getString(R.string.export_not_app_file))
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun insertDownload(context: Context, displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(displayName))
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return context.contentResolver.insert(downloadsCollection(), values)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun downloadsCollection(): Uri =
        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun mediaStoreNameExists(context: Context, name: String): Boolean {
        val resolver = context.contentResolver
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
            "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?)"
        val args = arrayOf(name, "${Environment.DIRECTORY_DOWNLOADS}/", Environment.DIRECTORY_DOWNLOADS)
        return try {
            resolver.query(downloadsCollection(), projection, selection, args, null)?.use { it.moveToFirst() }
                ?: false
        } catch (_: Throwable) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @Suppress("DEPRECATION")
    private fun readDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val dataIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                if (dataIndex >= 0) {
                    val dataName = cursor.getString(dataIndex)?.substringAfterLast('/')
                    if (!dataName.isNullOrBlank()) return dataName
                }
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (index < 0) null else cursor.getString(index)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun copy(input: InputStream, output: OutputStream, expected: Long) {
        val buffer = ByteArray(COPY_BUFFER)
        var copied = 0L
        while (true) {
            throwIfInterrupted()
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            copied += read
        }
        output.flush()
        if (copied != expected) throw IOException("INCOMPLETE")
    }

    private fun throwIfInterrupted() {
        if (Thread.interrupted()) {
            throw kotlin.coroutines.cancellation.CancellationException()
        }
    }

    @Suppress("DEPRECATION")
    private fun publicDownloadDir(): File? {
        val state = Environment.getExternalStorageState()
        if (state != Environment.MEDIA_MOUNTED) return null
        return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    }

    private fun isInsideAppStorage(context: Context, file: File): Boolean {
        val path = file.path
        val roots = listOf(context.filesDir, context.cacheDir, context.codeCacheDir)
        return roots.any { root ->
            val base = try {
                root.canonicalPath
            } catch (_: IOException) {
                root.absolutePath
            }
            path == base || path.startsWith(base + File.separator)
        }
    }

    private fun isNameConflict(t: Throwable): Boolean {
        val msg = (t.message ?: "").lowercase()
        return msg.contains("unique") ||
            msg.contains("already exists") ||
            msg.contains("constraint")
    }

    private fun reasonFor(context: Context, t: Throwable): String {
        val raw = t.message.orEmpty()
        return when {
            t is SecurityException -> context.getString(R.string.export_no_permission)
            raw.contains("ENOSPC", ignoreCase = true) ||
                raw.contains("No space", ignoreCase = true) ->
                context.getString(R.string.export_no_space)
            raw == "INCOMPLETE" || raw == "pending" || raw == "null stream" ->
                context.getString(R.string.export_write_incomplete)
            raw == "insert returned null" || raw == "insert failed" ->
                context.getString(R.string.export_system_rejected)
            raw.isBlank() -> context.getString(R.string.export_failed_generic)
            else -> context.getString(R.string.export_failed_detail, raw.take(180))
        }
    }

    private fun displayNameOf(item: ExportItem): String =
        fitDisplayName(item.displayName, item.source.name)

    private fun sourcePrefix(sourceLabel: String?): String? {
        if (sourceLabel.isNullOrBlank()) return null
        val base = sourceLabel.substringAfterLast('/').substringAfterLast('\\').trim()
        val stem = base.substringBeforeLast('.', base).trim()
        if (stem.isBlank() || stem.equals("input", ignoreCase = true)) return null
        val cleaned = PackageKindResolver.sanitize(stem)
        if (cleaned.isBlank() || cleaned.equals("input", ignoreCase = true)) return null
        return cleaned.take(40).trimEnd(' ', '.', '-')
    }

    private fun fitDisplayName(raw: String, fallback: String): String {
        val seed = raw.ifBlank { fallback }.ifBlank { "export.bin" }
        val cleaned = PackageKindResolver.sanitize(seed).ifBlank { "export.bin" }
        if (cleaned.length <= MAX_NAME_LENGTH) return cleaned
        val dot = cleaned.lastIndexOf('.')
        if (dot <= 0 || cleaned.length - dot > 10) return cleaned.take(MAX_NAME_LENGTH)
        val ext = cleaned.substring(dot)
        return cleaned.substring(0, dot).take(MAX_NAME_LENGTH - ext.length).trimEnd() + ext
    }

    private fun withSuffix(name: String, index: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            "${name.substring(0, dot)} ($index)${name.substring(dot)}"
        } else {
            "$name ($index)"
        }
    }

    private fun mimeFor(name: String): String = when {
        name.endsWith(".apk", ignoreCase = true) -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }

    private class NameAllocator(private val exists: (String) -> Boolean) {
        private val used = HashSet<String>()

        fun allocate(desired: String): String {
            var index = 0
            while (index < 1000) {
                val name = if (index == 0) desired else withSuffix(desired, index)
                if (used.add(name) && !exists(name)) return name
                index++
            }
            throw IOException("TOO_MANY")
        }
    }
}
