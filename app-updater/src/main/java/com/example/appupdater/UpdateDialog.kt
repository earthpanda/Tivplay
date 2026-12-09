package com.example.appupdater

import android.app.AlertDialog
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal class UpdateDialog(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val release: AvailableRelease,
    private val proxies: List<String>,
    private val onDismiss: () -> Unit,
) : DefaultLifecycleObserver {
    private val status = TextView(activity).apply {
        text = activity.getString(R.string.s_update_available, release.versionName)
        textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
    }
    private val detail = TextView(activity).apply {
        text = activity.getString(R.string.s_update_size, formatSize(release.size))
        textSize = 16f
        setTextColor(0xCCFFFFFF.toInt())
    }
    private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        visibility = View.GONE
    }
    private val dialog: AlertDialog
    private var job: Job? = null
    private var readyFile: File? = null
    val isShowing get() = dialog.isShowing

    init {
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(8))
            addView(status)
            addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            addView(progress, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(18) })
        }
        dialog = AlertDialog.Builder(activity).setView(body)
            .setPositiveButton(R.string.s_update_now, null)
            .setNegativeButton(R.string.s_update_cancel, null)
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            activity.lifecycle.removeObserver(this)
            job?.cancel()
            onDismiss()
        }
    }

    fun show() {
        activity.lifecycle.addObserver(this)
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
                setColor(0xFF1D2228.toInt()); cornerRadius = dp(18).toFloat()
            })
            val button = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button.isFocusable = true
            button.isFocusableInTouchMode = true
            button.setOnClickListener { if (readyFile == null) download() else install() }
            button.requestFocus()
            button.post { if (dialog.isShowing) button.requestFocus() }
        }
        dialog.show()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        dialog.dismiss()
    }

    private fun download() {
        val button = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        button.isEnabled = false
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).requestFocus()
        status.text = activity.getString(R.string.s_update_downloading, release.versionName)
        detail.text = "0%"
        progress.progress = 0
        progress.visibility = View.VISIBLE
        job = scope.launch {
            try {
                val file = UpdatePackage.download(activity, release, proxies) { downloaded, total ->
                    activity.runOnUiThread {
                        if (dialog.isShowing) {
                            val percent = (downloaded * 100 / total).toInt().coerceIn(0, 100)
                            progress.progress = percent
                            detail.text = activity.getString(R.string.s_update_progress, percent, formatSize(downloaded), formatSize(total))
                        }
                    }
                }
                readyFile = file
                status.setText(R.string.s_update_ready)
                detail.setText(R.string.s_update_install_hint)
                progress.visibility = View.GONE
                button.setText(R.string.s_update_install)
                button.isEnabled = true
                button.requestFocus()
                install()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("AppUpdate", "下载更新失败", error)
                if (dialog.isShowing) {
                    status.setText(R.string.s_update_download_failed)
                    detail.setText(R.string.s_update_download_failed_hint)
                    progress.visibility = View.GONE
                    button.setText(R.string.s_update_retry)
                    button.isEnabled = true
                    button.requestFocus()
                }
            }
        }
    }

    private fun install() {
        val file = readyFile ?: return
        val button = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        button.isEnabled = false
        status.setText(R.string.s_update_verifying)
        detail.setText(R.string.s_update_wait)
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) { UpdatePackage.verify(activity, file, release) }
                if (!dialog.isShowing) return@launch
                if (!UpdatePackage.requestInstallPermission(activity)) {
                    status.setText(R.string.s_update_permission)
                    detail.setText(R.string.s_update_permission_hint)
                } else {
                    UpdatePackage.install(activity, file)
                    status.setText(R.string.s_update_confirm)
                    detail.setText(R.string.s_update_confirm_hint)
                }
                button.setText(R.string.s_update_install)
                button.isEnabled = true
                button.requestFocus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("AppUpdate", "安装更新失败", error)
                if (dialog.isShowing) {
                    readyFile = null
                    status.setText(R.string.s_update_install_failed)
                    detail.setText(R.string.s_update_install_failed_hint)
                    button.setText(R.string.s_update_retry)
                    button.isEnabled = true
                    button.requestFocus()
                }
            }
        }
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
    private fun formatSize(bytes: Long) = String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
}
