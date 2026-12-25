package com.opencall.relay.push

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.opencall.relay.BuildConfig

/**
 * A2.4: manual Firebase initialisation from BuildConfig fields (read from the gitignored local.properties at build
 * time). With no values the app builds and runs normally; push and Crashlytics are simply off. Idempotent.
 */
object OcpFirebase {
    @Volatile private var attempted = false
    @Volatile var enabled = false
        private set

    fun configured(): Boolean =
        BuildConfig.FIREBASE_API_KEY.isNotEmpty() && BuildConfig.FIREBASE_APP_ID.isNotEmpty() && BuildConfig.FIREBASE_PROJECT_ID.isNotEmpty()

    fun init(context: Context): Boolean {
        if (attempted) return enabled
        attempted = true
        if (!configured()) { Log.i("OcpFirebase", "no firebase.* values in local.properties — push/crash reporting off"); return false }
        return try {
            val app = context.applicationContext
            if (FirebaseApp.getApps(app).isEmpty()) {
                val b = FirebaseOptions.Builder()
                    .setApiKey(BuildConfig.FIREBASE_API_KEY)
                    .setApplicationId(BuildConfig.FIREBASE_APP_ID)
                    .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
                if (BuildConfig.FIREBASE_SENDER_ID.isNotEmpty()) b.setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
                FirebaseApp.initializeApp(app, b.build())
            }
            enabled = true
            try { com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance().setCrashlyticsCollectionEnabled(true) } catch (_: Throwable) {}
            true
        } catch (e: Throwable) {
            Log.w("OcpFirebase", "init failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Fetches the FCM token and registers it with ocp-node when signed in. Best effort, off-main. */
    fun registerToken(context: Context) {
        if (!com.opencall.relay.LaunchFlags.mayRegisterPush()) return
        if (!init(context)) return
        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                Thread({ PushRegistration.register(context.applicationContext, token) }, "PushRegister").start()
            }
        } catch (e: Throwable) { Log.w("OcpFirebase", "token fetch failed: ${e.javaClass.simpleName}") }
    }
}
