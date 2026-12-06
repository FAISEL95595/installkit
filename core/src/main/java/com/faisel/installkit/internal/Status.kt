package com.faisel.installkit.internal

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import com.faisel.installkit.InstallError
import com.faisel.installkit.InstallResult
import com.faisel.installkit.Method
import com.faisel.installkit.OrphanResult
import com.faisel.installkit.R
import kotlinx.coroutines.CompletableDeferred
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

internal data class StatusEvent(
    val status: Int,
    val message: String?,
    val packageName: String?,
    val legacyStatus: Int,
)

internal class Waiter(
    val packageName: String,
    val uninstall: Boolean,
    val label: String,
    val userActionHandler: ((Intent) -> Unit)?,
    val onUserAction: () -> Unit,
) {
    val result = CompletableDeferred<StatusEvent>()
}

internal object Registry {
    private const val PREFS = "com.faisel.installkit.state"
    private const val ACTION = "com.faisel.installkit.STATUS"
    const val EXTRA_TOKEN = "com.faisel.installkit.extra.TOKEN"
    private const val EXTRA_LEGACY_STATUS = "android.content.pm.extra.LEGACY_STATUS"

    private val waiters = ConcurrentHashMap<Int, Waiter>()
    private val random = SecureRandom()

    fun register(context: Context, waiter: Waiter): Int {
        var token: Int
        do {
            token = random.nextInt(Int.MAX_VALUE - 1) + 1
        } while (waiters.putIfAbsent(token, waiter) != null)
        prefs(context).edit()
            .putString("f.$token", (if (waiter.uninstall) "u" else "i") + waiter.packageName)
            .apply()
        return token
    }

    fun unregister(context: Context, token: Int) {
        waiters.remove(token)
        prefs(context).edit().remove("f.$token").apply()
        UserAction.cancel(context, token)
    }

    fun sender(context: Context, token: Int): IntentSender {
        val intent = Intent(context, StatusReceiver::class.java)
            .setAction(ACTION)
            .setPackage(context.packageName)
            .putExtra(EXTRA_TOKEN, token)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(context, token, intent, flags).intentSender
    }

    fun onStatus(context: Context, intent: Intent) {
        val token = intent.getIntExtra(EXTRA_TOKEN, -1)
        if (token <= 0) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val waiter = waiters[token]
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = confirmIntent(intent) ?: return
            val handler = waiter?.userActionHandler
            waiter?.onUserAction?.invoke()
            if (handler != null) {
                handler(confirm)
            } else {
                val pref = prefs(context).getString("f.$token", null)
                val uninstall = waiter?.uninstall ?: (pref?.startsWith("u") == true)
                val label = waiter?.label ?: pref?.drop(1) ?: ""
                UserAction.show(context, token, confirm, label, uninstall)
            }
            return
        }
        val event = StatusEvent(
            status = status,
            message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
            packageName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME),
            legacyStatus = intent.getIntExtra(EXTRA_LEGACY_STATUS, 0),
        )
        UserAction.cancel(context, token)
        if (waiter != null) {
            waiter.result.complete(event)
            return
        }
        val pref = prefs(context).getString("f.$token", null) ?: return
        val result = StatusMapper.toResult(event, pref.drop(1), null)
        prefs(context).edit()
            .remove("f.$token")
            .putString("o.$token", listOf(
                if (pref.startsWith("u")) "u" else "i",
                pref.drop(1),
                event.status.toString(),
                (result as? InstallResult.Failure)?.error?.name ?: "",
                event.message.orEmpty().replace('\t', ' ').replace('\n', ' '),
                System.currentTimeMillis().toString(),
            ).joinToString("\t"))
            .apply()
    }

    fun takeOrphans(context: Context): List<OrphanResult> {
        val p = prefs(context)
        val keys = p.all.keys.filter { it.startsWith("o.") }
        val out = keys.mapNotNull { key ->
            val parts = p.getString(key, null)?.split('\t') ?: return@mapNotNull null
            if (parts.size < 6) return@mapNotNull null
            val pkg = parts[1].ifEmpty { null }
            val status = parts[2].toIntOrNull() ?: PackageInstaller.STATUS_FAILURE
            val result = if (status == PackageInstaller.STATUS_SUCCESS) {
                InstallResult.Success(pkg.orEmpty(), Method.AUTO)
            } else {
                InstallResult.Failure(
                    runCatching { InstallError.valueOf(parts[3]) }.getOrDefault(InstallError.UNKNOWN),
                    parts[4].ifEmpty { null },
                    null,
                    status,
                )
            }
            OrphanResult(pkg, parts[0] == "u", result, parts[5].toLongOrNull() ?: 0L)
        }
        val e = p.edit()
        keys.forEach { e.remove(it) }
        e.apply()
        return out.sortedBy { it.timeMillis }
    }

    @Suppress("DEPRECATION")
    private fun confirmIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_INTENT)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

class StatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Registry.onStatus(context.applicationContext, intent)
    }
}

internal object UserAction {
    private const val CHANNEL = "com.faisel.installkit"
    private const val TAG = "installkit"

    fun show(context: Context, token: Int, confirm: Intent, label: String, uninstall: Boolean) {
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (isForeground()) {
            try {
                context.startActivity(confirm)
                return
            } catch (_: Exception) {
            }
        }
        notify(context, token, confirm, label, uninstall)
    }

    fun cancel(context: Context, token: Int) {
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(TAG, token)
        }
    }

    private fun isForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    @Suppress("DEPRECATION")
    private fun notify(context: Context, token: Int, confirm: Intent, label: String, uninstall: Boolean) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.installkit_channel_name), NotificationManager.IMPORTANCE_HIGH)
            )
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
        val pi = PendingIntent.getActivity(context, token, confirm, flags)
        val title = context.getString(
            if (uninstall) R.string.installkit_confirm_uninstall_title else R.string.installkit_confirm_install_title
        )
        val text = context.getString(
            if (uninstall) R.string.installkit_confirm_uninstall_text else R.string.installkit_confirm_install_text,
            label,
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
        builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
        if (Build.VERSION.SDK_INT < 26) builder.setPriority(Notification.PRIORITY_HIGH)
        runCatching { nm.notify(TAG, token, builder.build()) }
    }
}

internal object StatusMapper {

    private val CODES = listOf(
        "INSTALL_FAILED_VERSION_DOWNGRADE" to InstallError.VERSION_DOWNGRADE,
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" to InstallError.SIGNATURE_MISMATCH,
        "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE" to InstallError.SIGNATURE_MISMATCH,
        "INSTALL_FAILED_ALREADY_EXISTS" to InstallError.CONFLICT,
        "INSTALL_FAILED_DUPLICATE_PERMISSION" to InstallError.CONFLICT,
        "INSTALL_FAILED_CONFLICTING_PROVIDER" to InstallError.CONFLICT,
        "INSTALL_FAILED_NO_MATCHING_ABIS" to InstallError.NO_MATCHING_ABI,
        "INSTALL_FAILED_CPU_ABI_INCOMPATIBLE" to InstallError.NO_MATCHING_ABI,
        "INSTALL_FAILED_OLDER_SDK" to InstallError.SDK_TOO_LOW,
        "INSTALL_FAILED_OLD_SDK" to InstallError.SDK_TOO_LOW,
        "INSTALL_FAILED_DEPRECATED_SDK_VERSION" to InstallError.INCOMPATIBLE,
        "INSTALL_FAILED_INSUFFICIENT_STORAGE" to InstallError.STORAGE,
        "INSTALL_FAILED_USER_RESTRICTED" to InstallError.BLOCKED,
        "INSTALL_FAILED_VERIFICATION_FAILURE" to InstallError.BLOCKED,
        "INSTALL_FAILED_ABORTED" to InstallError.CANCELLED,
        "INSTALL_FAILED_TEST_ONLY" to InstallError.INVALID,
        "INSTALL_PARSE_FAILED" to InstallError.INVALID,
        "INSTALL_FAILED_INVALID_APK" to InstallError.INVALID,
        "DELETE_FAILED_DEVICE_POLICY_MANAGER" to InstallError.BLOCKED,
        "DELETE_FAILED_OWNER_BLOCKED" to InstallError.BLOCKED,
        "DELETE_FAILED_USER_RESTRICTED" to InstallError.BLOCKED,
        "DELETE_FAILED_INTERNAL_ERROR" to InstallError.UNKNOWN,
    )

    private val LEGACY = mapOf(
        -25 to InstallError.VERSION_DOWNGRADE,
        -7 to InstallError.SIGNATURE_MISMATCH,
        -8 to InstallError.SIGNATURE_MISMATCH,
        -1 to InstallError.CONFLICT,
        -13 to InstallError.CONFLICT,
        -16 to InstallError.NO_MATCHING_ABI,
        -113 to InstallError.NO_MATCHING_ABI,
        -12 to InstallError.SDK_TOO_LOW,
        -4 to InstallError.STORAGE,
        -111 to InstallError.BLOCKED,
        -15 to InstallError.INVALID,
        -2 to InstallError.INVALID,
    )

    fun toResult(event: StatusEvent, packageName: String, method: Method?): InstallResult {
        if (event.status == PackageInstaller.STATUS_SUCCESS) {
            return InstallResult.Success(event.packageName ?: packageName, method ?: Method.AUTO)
        }
        return InstallResult.Failure(error(event), event.message, method, event.status)
    }

    fun error(event: StatusEvent): InstallError {
        val msg = event.message.orEmpty()
        CODES.firstOrNull { msg.contains(it.first) }?.let { return it.second }
        LEGACY[event.legacyStatus]?.let { return it }
        return when (event.status) {
            PackageInstaller.STATUS_FAILURE_ABORTED -> InstallError.CANCELLED
            PackageInstaller.STATUS_FAILURE_BLOCKED -> InstallError.BLOCKED
            PackageInstaller.STATUS_FAILURE_CONFLICT -> InstallError.CONFLICT
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> InstallError.INCOMPATIBLE
            PackageInstaller.STATUS_FAILURE_INVALID -> InstallError.INVALID
            PackageInstaller.STATUS_FAILURE_STORAGE -> InstallError.STORAGE
            else -> InstallError.UNKNOWN
        }
    }
}
