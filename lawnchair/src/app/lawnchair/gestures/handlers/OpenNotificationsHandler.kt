package app.lawnchair.gestures.handlers

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import app.lawnchair.AutoCatLauncher
import app.lawnchair.backend.Backend
import app.lawnchair.backend.BackendSelector
import app.lawnchair.backend.Capability
import app.lawnchair.shizuku.ShizukuManager
import com.android.launcher3.R
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class OpenNotificationsHandler(context: Context) : GestureHandler(context) {

    @SuppressLint("WrongConstant")
    override suspend fun onTrigger(launcher: AutoCatLauncher) {
        try {
            Log.v(OpenNotificationsHandler::class.java.simpleName, "(Tried reflection)")
            Class.forName("android.app.StatusBarManager")
                .getMethod("expandNotificationsPanel")
                .apply { isAccessible = true }
                .invoke(context.getSystemService("statusbar"))
            return
        } catch (e: Exception) {
            e.printStackTrace()
        }

        if (expandViaPrivilegedShell()) return

        // Fallback to a11y service
        GestureWithAccessibilityHandler.onTrigger(
            launcher,
            R.string.notifications_fallback_a11y_hint,
            AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
        )
    }

    private suspend fun expandViaPrivilegedShell(): Boolean = withContext(Dispatchers.IO) {
        val selector = BackendSelector.getInstance(context)
        val backends = runCatching { selector.resolve(Capability.TaskControl).backends }
            .getOrDefault(emptyList())
        for (backend in backends) {
            val succeeded = when (backend) {
                Backend.Root -> runCatching {
                    Shell.cmd("cmd statusbar expand-notifications").exec().isSuccess
                }.getOrDefault(false)

                Backend.ShizukuPlus, Backend.Shizuku -> runCatching {
                    ShizukuManager.getInstance(context).awaitService()
                        ?.runCommand(arrayOf("cmd", "statusbar", "expand-notifications"), null) == 0
                }.getOrDefault(false)

                else -> false
            }
            if (succeeded) return@withContext true
        }
        false
    }
}
