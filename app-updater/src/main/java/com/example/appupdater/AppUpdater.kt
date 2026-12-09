package com.example.appupdater

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Drives one foreground update flow at a time. UI work belongs to the resumed activity. */
object AppUpdater {
    private class Check(val host: ComponentActivity, var feedback: ((Int) -> Unit)?) {
        var job: Job? = null
    }

    private var activeCheck: Check? = null
    private var activeDialog: UpdateDialog? = null

    /** Register once in the application's composition root. */
    @MainThread
    fun register(application: Application, repository: String, proxies: List<String> = emptyList()) {
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            private var checkOnResume = false

            override fun onActivityStarted(activity: Activity) {
                if (activity is ComponentActivity && started++ == 0) checkOnResume = true
            }

            override fun onActivityResumed(activity: Activity) {
                if (activity !is ComponentActivity || !checkOnResume) return
                checkOnResume = false
                activity.lifecycleScope.launch {
                    activity.lifecycle.withResumed { checkAndPrompt(activity, repository, proxies) }
                }
            }

            override fun onActivityStopped(activity: Activity) {
                if (activity !is ComponentActivity) return
                started--
                activeCheck?.takeIf { it.host === activity }?.job?.cancel()
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /** Supplying feedback turns a silent check into a user-initiated check. */
    @MainThread
    fun checkAndPrompt(
        activity: ComponentActivity,
        repository: String,
        proxies: List<String> = emptyList(),
        feedback: ((Int) -> Unit)? = null,
    ) {
        if (!activity.canPrompt() || activeDialog?.isShowing == true) return
        activeCheck?.let { current ->
            if (current.host === activity && current.job?.isCancelled != true) {
                if (feedback != null) {
                    current.feedback = feedback
                    feedback(R.string.s_update_checking)
                }
                return
            }
            current.job?.cancel()
        }
        val request = Check(activity, feedback)
        activeCheck = request
        feedback?.invoke(R.string.s_update_checking)
        request.job = activity.lifecycleScope.launch {
            try {
                val release = check(activity.applicationContext, repository, proxies)
                if (!activity.canPrompt() || activeCheck !== request) return@launch
                if (release == null) {
                    Log.i(TAG, "No newer release")
                    request.feedback?.invoke(R.string.s_update_none)
                } else {
                    val dialog = UpdateDialog(activity, activity.lifecycleScope, release, proxies) { activeDialog = null }
                    activeDialog = dialog
                    dialog.show()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Update check failed (${error.javaClass.simpleName})")
                if (activity.canPrompt() && activeCheck === request) request.feedback?.invoke(R.string.s_update_check_failed)
            } finally {
                if (activeCheck === request) activeCheck = null
            }
        }
    }

    private suspend fun check(context: Context, repository: String, proxies: List<String>): AvailableRelease? {
        val currentCode = withContext(Dispatchers.IO) {
            UpdatePackage.cleanupInstalled(context)
            UpdatePackage.currentCode(context)
        }
        return ReleaseSource.check(repository, currentCode, proxies)
    }

    private fun ComponentActivity.canPrompt() =
        !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private const val TAG = "AppUpdate"
}
