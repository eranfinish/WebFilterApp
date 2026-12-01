package com.webfilter.agent.share

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import com.webfilter.agent.R
import com.webfilter.agent.admin.TAG
import com.webfilter.agent.admin.adminComponent
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.child.ChildPolicyEngine
import java.io.File
import java.time.Instant

/**
 * Tells the child that a page they asked for is open now. Chrome keeps showing its block page after the policy changes (seen in
 * real Chrome, 2026-12-01: the page opened only on a reload), and Android does not let an app in the background open a page on
 * its own, so the child gets a notification; tapping it opens the page in Chrome. Runs in the child's user after each policy
 * apply, on the child's worker thread.
 */
object ApprovalNotifier {
    private const val CHANNEL = "approvals"
    private const val CHROME = "com.android.chrome"

    fun pending(context: Context) = PendingShares(File(context.filesDir, PendingShares.FILE_NAME))

    /** A share reached the parents (or is queued for them): remember the page until it opens or a day passes. */
    fun remember(context: Context, url: String) = pending(context).add(url)

    /** After a policy apply: a notification for every page asked for that the policy now opens. */
    fun check(context: Context, engine: ChildPolicyEngine?, now: Instant = Instant.now()) {
        val e = engine ?: return
        val opened = pending(context).takeAllowed { e.explainUrl(it, now).isAllowed }
        if (opened.isEmpty()) return
        Log.i(TAG, "approved pages: ${opened.size}")
        for (url in opened) notify(context, url)
    }

    /** The child may receive notifications: our own permission, granted by us as the profile owner (Android 13 and later). */
    fun allowNotifications(context: Context) {
        if (Build.VERSION.SDK_INT < 33) return
        try {
            dpm(context).setPermissionGrantState(adminComponent(context), context.packageName, Manifest.permission.POST_NOTIFICATIONS,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        } catch (e: SecurityException) {
            Log.w(TAG, "notification permission not granted: ${e.javaClass.simpleName}")
        }
    }

    private fun notify(context: Context, url: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.approved_channel), NotificationManager.IMPORTANCE_HIGH))
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (chromeInstalled(context)) view.setPackage(CHROME)
        val id = url.hashCode()
        val tap = PendingIntent.getActivity(context, id, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val host = Uri.parse(url).host ?: url
        val n = android.app.Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(context.getString(R.string.approved_title))
            .setContentText(context.getString(R.string.approved_text, host))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        try { nm.notify(id, n) } catch (e: SecurityException) { Log.w(TAG, "approval notification not shown: ${e.javaClass.simpleName}") }
    }

    private fun chromeInstalled(context: Context) =
        try { context.packageManager.getPackageInfo(CHROME, 0); true } catch (e: Exception) { false }
}
