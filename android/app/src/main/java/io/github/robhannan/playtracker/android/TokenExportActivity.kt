package io.github.robhannan.playtracker.android

import android.app.Activity
import android.os.Bundle
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.host.Journal

/**
 * Debug builds only: `adb shell am start -n io.github.robhannan.playtracker/.android.TokenExportActivity --ez export_token true`
 * writes files/outbox/receiver.token (0600) and finishes at once (no UI). The coordinator reads it once with run-as and
 * deletes it (tools/get-receiver-token); the app also deletes it if it is still there 10 minutes later.
 */
class TokenExportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileJournal.init(this)
        if (BuildConfig.DEBUG && intent.getBooleanExtra("export_token", false)) {
            try {
                KeystoreSecrets.get(this).exportReceiverToken()
            } catch (e: Exception) {
                Journal.log("token export failed: ${e.javaClass.simpleName}")
            }
        }
        finish()
    }

    override fun onDestroy() { super.onDestroy(); android.os.Process.killProcess(android.os.Process.myPid()) }
}
