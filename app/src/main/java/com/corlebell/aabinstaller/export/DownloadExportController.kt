package com.corlebell.aabinstaller.export

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.corlebell.aabinstaller.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * 导出入口：Android 9 及以下先申请写入权限，再把文件复制到公共下载目录，并用对话框说明结果和位置。
 * 必须在 Activity 启动前创建（作为 Activity 的属性）。
 */
class DownloadExportController(private val activity: AppCompatActivity) {

    private var busy = false
    private var pendingItems: List<ExportItem>? = null
    private var pendingSkipped: List<String> = emptyList()

    private val permissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val items = pendingItems
        val skipped = pendingSkipped
        pendingItems = null
        pendingSkipped = emptyList()
        if (items == null) {
            busy = false
            return@registerForActivityResult
        }
        if (granted) {
            startCopy(items, skipped)
        } else {
            busy = false
            if (!activity.shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                showSettingsDialog()
            } else {
                toast(R.string.export_permission_denied)
            }
        }
    }

    fun export(items: List<ExportItem>, skipped: List<String> = emptyList()) {
        if (busy) return
        if (items.isEmpty() && skipped.isEmpty()) {
            toast(R.string.export_nothing)
            return
        }
        if (items.isEmpty()) {
            showResult(emptyList(), skipped, cancelled = false)
            return
        }
        if (needsLegacyPermission() && !hasLegacyPermission()) {
            busy = true
            pendingItems = items
            pendingSkipped = skipped
            AlertDialog.Builder(activity)
                .setTitle(R.string.export_permission_title)
                .setMessage(R.string.export_permission_message)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    pendingItems = null
                    pendingSkipped = emptyList()
                    busy = false
                }
                .setOnCancelListener {
                    pendingItems = null
                    pendingSkipped = emptyList()
                    busy = false
                }
                .show()
            return
        }
        startCopy(items, skipped)
    }

    private fun startCopy(items: List<ExportItem>, skipped: List<String>) {
        busy = true
        val outcomes = mutableListOf<ExportOutcome>()
        val dialog = AlertDialog.Builder(activity)
            .setMessage(activity.getString(R.string.export_progress, 1, items.size, items.first().displayName))
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.show()
        val job = activity.lifecycleScope.launch {
            var cancelled = false
            try {
                withContext(Dispatchers.IO) {
                    runInterruptible {
                        PublicDownloadsExporter.export(
                            activity.applicationContext,
                            items,
                            outcomes
                        ) { index, total, name ->
                            activity.runOnUiThread {
                                if (!activity.isDestroyed && dialog.isShowing) {
                                    dialog.setMessage(
                                        activity.getString(R.string.export_progress, index + 1, total, name)
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is java.util.concurrent.CancellationException) {
                    cancelled = true
                } else if (outcomes.none { it is ExportOutcome.Failed }) {
                    outcomes += ExportOutcome.Failed(
                        items.last().displayName,
                        t.message?.takeIf { it.isNotBlank() }
                            ?: activity.getString(R.string.export_failed_generic)
                    )
                }
            } finally {
                busy = false
                if (dialog.isShowing) dialog.dismiss()
            }
            if (!activity.isFinishing && !activity.isDestroyed) {
                showResult(outcomes.toList(), skipped, cancelled)
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            job.cancel()
        }
    }

    private fun showResult(outcomes: List<ExportOutcome>, skipped: List<String>, cancelled: Boolean) {
        val message = formatResult(outcomes, skipped, cancelled)
        AlertDialog.Builder(activity)
            .setTitle(R.string.export_result_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun formatResult(
        outcomes: List<ExportOutcome>,
        skipped: List<String>,
        cancelled: Boolean
    ): String = buildString {
        if (cancelled) {
            append(
                activity.getString(
                    if (outcomes.any { it is ExportOutcome.Saved }) {
                        R.string.export_cancelled
                    } else {
                        R.string.export_cancelled_none
                    }
                )
            )
            append("\n\n")
        }
        val saved = outcomes.filterIsInstance<ExportOutcome.Saved>()
        val missing = outcomes.filterIsInstance<ExportOutcome.Missing>()
        val failed = outcomes.filterIsInstance<ExportOutcome.Failed>()
        if (saved.isNotEmpty()) {
            append(activity.getString(R.string.export_success_location, saved.size))
            append('\n')
            saved.forEach { item ->
                append("• ")
                append(
                    if (item.renamed) {
                        activity.getString(R.string.export_renamed, item.savedName)
                    } else {
                        item.savedName
                    }
                )
                append('\n')
            }
        }
        if (missing.isNotEmpty()) {
            append('\n')
            append(activity.getString(R.string.export_missing_header))
            append('\n')
            missing.forEach { append("• ").append(it.displayName).append('\n') }
        }
        if (failed.isNotEmpty()) {
            append('\n')
            append(activity.getString(R.string.export_failed_header))
            append('\n')
            failed.forEach {
                append("• ").append(it.displayName).append("：").append(it.reason).append('\n')
            }
        }
        if (skipped.isNotEmpty()) {
            append('\n')
            append(activity.getString(R.string.export_skipped_header))
            append('\n')
            skipped.forEach { append("• ").append(it).append('\n') }
        }
        if (isBlank()) {
            append(activity.getString(R.string.export_failed_generic))
        }
    }.trim()

    private fun showSettingsDialog() {
        AlertDialog.Builder(activity)
            .setTitle(R.string.export_permission_title)
            .setMessage(R.string.export_permission_settings_message)
            .setPositiveButton(R.string.perm_dialog_go) { _, _ ->
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", activity.packageName, null)
                )
                activity.startActivity(intent)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun needsLegacyPermission(): Boolean =
        Build.VERSION.SDK_INT <= Build.VERSION_CODES.P

    private fun hasLegacyPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

    private fun toast(resId: Int) {
        Toast.makeText(activity, resId, Toast.LENGTH_LONG).show()
    }
}
