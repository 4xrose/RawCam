package com.rawcam

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.rawcam.stream.StreamClient

/**
 * Application entry point. Prepares process-wide singletons (protocol handler,
 * notification channel) that the streaming service and UI both rely on.
 */
class RawCamApp : Application() {

    override fun onCreate() {
        super.onCreate()
        StreamClient.init(this)
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_STREAM,
            getString(R.string.app_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shown while RawCam is streaming"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_STREAM = "rawcam.stream"
    }
}
