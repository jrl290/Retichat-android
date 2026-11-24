package com.newendian.retichat.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.newendian.retichat.service.WakeWorker

class SimulateFcmWakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        // `--es wake <base64>`: the push's `data.wake` as a bridge wrote it
        // (RFed-spec-next RFed.md §6.4), for the worker to open with the alias.
        val wake = intent.getStringExtra("wake")
        Log.i(TAG, "Debug FCM wake broadcast received${if (wake != null) " with a wake" else ""}")
        WakeWorker.enqueue(context.applicationContext, wake)
    }

    companion object {
        const val ACTION = "com.newendian.retichat.DEBUG_SIMULATE_FCM_WAKE"
        private const val TAG = "SimFcmWake"
    }
}