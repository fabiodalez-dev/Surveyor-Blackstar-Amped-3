package com.example.amped3controller

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

/**
 * Small user choices that must survive a restart: the language, whether the first-run guide was
 * seen, and how the stage screen behaves. Kept apart from [LibraryStore] because none of it is
 * part of the library a user exports and moves to another phone.
 */
object AppPrefs {
    private var prefs: SharedPreferences? = null

    /** Whether the first-run guide has been closed once. */
    var onboarded by mutableStateOf(true)
        private set
    /** The stage screen keeps the display on; some players prefer to let it sleep between songs. */
    var keepScreenOn by mutableStateOf(true)
        private set
    /** Large-button mode of the stage screen locks out everything except next and previous. */
    var stageLocked by mutableStateOf(false)
        private set
    /** Values are sent while a fader moves; off, only when it is released. */
    var liveFaders by mutableStateOf(true)
        private set

    /** The app with the old id is still installed and its library has not been brought over. */
    var oldAppInstalled by mutableStateOf(false)
        private set

    fun init(context: Context) {
        val p = context.getSharedPreferences("surveyor", Context.MODE_PRIVATE)
        prefs = p
        // first start: follow the phone, which is what a player expects before touching Settings
        lang = p.getString("lang", null) ?: if (java.util.Locale.getDefault().language == "it") "it" else "en"
        onboarded = p.getBoolean("onboarded", false)
        keepScreenOn = p.getBoolean("keepScreenOn", true)
        stageLocked = p.getBoolean("stageLocked", false)
        oldAppInstalled = !p.getBoolean("oldAppSeen", false) &&
            runCatching { context.packageManager.getPackageInfo(OLD_ID, 0) }.isSuccess
        liveFaders = p.getBoolean("liveFaders", true)
    }

    fun setLanguage(code: String) { lang = code; prefs?.edit { putString("lang", code) } }
    fun finishOnboarding() { onboarded = true; prefs?.edit { putBoolean("onboarded", true) } }
    fun showOnboardingAgain() { onboarded = false; prefs?.edit { putBoolean("onboarded", false) } }
    fun changeKeepScreenOn(on: Boolean) { keepScreenOn = on; prefs?.edit { putBoolean("keepScreenOn", on) } }
    fun changeLiveFaders(on: Boolean) { liveFaders = on; prefs?.edit { putBoolean("liveFaders", on) } }
    fun dismissOldApp() { oldAppInstalled = false; prefs?.edit { putBoolean("oldAppSeen", true) } }
    private const val OLD_ID = "com.example.amped3controller"
    fun changeStageLocked(on: Boolean) { stageLocked = on; prefs?.edit { putBoolean("stageLocked", on) } }
}
