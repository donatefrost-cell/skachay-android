package ru.skachay.app.updates

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import androidx.core.content.edit

internal object ReleaseStore {
    private const val PREFS = "updates"

    fun available(context: Context): ReleaseInfo? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tag = prefs.getString("tag", null) ?: return null
        val url = prefs.getString("url", null) ?: return null
        val digest = prefs.getString("sha256", null)
        val size = prefs.getLong("size", 0L)
        val notes =
            prefs
                .getString("notes", null)
                ?.split('\n')
                ?.filter { it.isNotBlank() }
                .orEmpty()
        return ReleaseParser.stored(tag, url, digest, currentVersion(context), size, notes)
    }

    fun check(context: Context): ReleaseCheck {
        val result = ReleaseFetcher().check(currentVersion(context))
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        when (result) {
            is ReleaseCheck.Found -> {
                prefs
                    .edit {
                        putString("tag", result.release.tag)
                        putString("url", result.release.downloadUrl)
                        putString("sha256", result.release.sha256)
                        putLong("size", result.release.sizeBytes ?: 0L)
                        putString("notes", result.release.notes.joinToString("\n"))
                    }
            }

            ReleaseCheck.UpToDate -> {
                prefs.edit { clear() }
            }

            ReleaseCheck.Unavailable -> {
                Unit
            }
        }
        return result
    }

    @Suppress("DEPRECATION")
    fun currentVersion(context: Context): Int = version(context.packageManager.getPackageInfo(context.packageName, 0))

    @Suppress("DEPRECATION")
    fun version(info: PackageInfo): Int =
        if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            info.versionCode
        }
}
