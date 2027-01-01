package com.fancloud.androidserver.plugins.clipboard

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.fancloud.androidserver.AndroidServerApp
import com.fancloud.androidserver.core.runtime.AppRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Isolated exported Share target (android:exported="true").
 * Strictly accepts ONLY Intent.ACTION_SEND (text/plain) and NEVER accesses ClipboardManager.
 */
class ClipboardShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action == Intent.ACTION_SEND && intent?.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            if (sharedText.isNotBlank()) {
                val app = application as AndroidServerApp
                val appCtx = applicationContext
                AppRuntime.appScope.launch {
                    val res = SyncClipboardClient.uploadText(app.configStore.current, sharedText)
                    withContext(Dispatchers.Main) {
                        val msg = if (res.isSuccess) {
                            "分享文本已同步到电脑"
                        } else {
                            "同步失败: ${res.exceptionOrNull()?.message}"
                        }
                        Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                Toast.makeText(applicationContext, "分享内容为空", Toast.LENGTH_SHORT).show()
            }
        }

        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
