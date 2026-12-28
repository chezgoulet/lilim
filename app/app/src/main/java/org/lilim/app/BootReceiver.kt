package org.lilim.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Best effort: Android may defer or block boot starts. The service is
 * START_STICKY and the activity is the reliable path.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            context.startForegroundService(Intent(context, LilimService::class.java))
            Log.i("Lilim", "boot receiver started foreground service")
        } catch (t: Throwable) {
            Log.e("Lilim", "boot receiver could not start service: ${t.message}", t)
        }
    }
}
