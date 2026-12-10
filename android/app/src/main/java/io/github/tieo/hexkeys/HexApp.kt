package io.github.tieo.hexkeys

import android.app.Application
import android.util.Log
import io.sentry.Sentry
import io.sentry.SentryLevel
import io.sentry.android.core.SentryAndroid
import java.io.File

/**
 * Starts crash and error reporting to the GlitchTip DSN the build carries. A
 * keyboard's reports must never hold what was typed, so no breadcrumbs are
 * kept and exception messages are dropped: a report has the exception's type
 * and stack only.
 */
class HexApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.SENTRY_DSN.isEmpty()) {
            Log.i(TAG, "no GlitchTip DSN in this build, errors are not reported")
            return
        }
        SentryAndroid.init(this) { options ->
            options.dsn = BuildConfig.SENTRY_DSN
            options.release = "hexkeys@${BuildConfig.VERSION_NAME}"
            options.environment = if (BuildConfig.DEBUG) "debug" else "release"
            options.isSendDefaultPii = false
            options.maxBreadcrumbs = 0
            options.isEnableActivityLifecycleBreadcrumbs = false
            options.isEnableAppComponentBreadcrumbs = false
            options.isEnableSystemEventBreadcrumbs = false
            options.isEnableUserInteractionBreadcrumbs = false
            options.isEnableNetworkEventBreadcrumbs = false
            options.setBeforeSend { event, _ ->
                event.exceptions?.forEach { it.value = null }
                event.breadcrumbs = null
                event
            }
        }
        // A debug build sends one test event when files/sentry-test exists,
        // so the whole path to the session that reads the reports can be tried.
        // The file's text joins the title: the reports reach that session only
        // for an issue new to GlitchTip, so each try can name its own.
        val test = File(filesDir, "sentry-test")
        if (BuildConfig.DEBUG && test.exists()) {
            val name = test.readText().trim()
            test.delete()
            Sentry.captureMessage(if (name.isEmpty()) "hexkeys test event" else "hexkeys test event $name", SentryLevel.INFO)
        }
    }

    private companion object {
        const val TAG = "hexkeys"
    }
}
