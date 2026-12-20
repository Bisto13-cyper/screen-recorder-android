package com.bisto.screenrecorder.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.bisto.screenrecorder.MainActivity
import com.bisto.screenrecorder.R

/**
 * Home-screen widget (Recorder 1.5.0). Buttons only open the app:
 * "Record" lands on the Record tab and starts the normal consent flow,
 * "Library" opens the library. The widget itself never records — Android's
 * per-session consent dialog always runs inside the app.
 */
class RecordWidget : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray,
    ) {
        for (id in ids) {
            val views = RemoteViews(context.packageName, R.layout.widget_record)
            views.setOnClickPendingIntent(
                R.id.widget_record,
                pendingIntent(context, MainActivity.ACTION_OPEN_RECORD, 1),
            )
            views.setOnClickPendingIntent(
                R.id.widget_library,
                pendingIntent(context, MainActivity.ACTION_OPEN_LIBRARY, 2),
            )
            manager.updateAppWidget(id, views)
        }
    }

    private fun pendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            this.action = action
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
