package dev.netmerge.android

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * The app's texts in English whatever the phone's language, for NetMerge's own log (EventLog), which stays in English:
 * test scripts look for English words there (an "alert: <title>" line), and reports are read in English.
 */
fun Context.english(): Context =
    createConfigurationContext(Configuration(resources.configuration).apply { setLocale(Locale.ENGLISH) })
