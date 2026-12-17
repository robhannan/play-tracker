package io.github.robhannan.playtracker.phone.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import io.github.robhannan.playtracker.phone.core.GameRules
import io.github.robhannan.playtracker.phone.core.Pairing
import java.io.ByteArrayOutputStream

/** Only games already seen by the session tracker. A failed upload never changes the session spool. */
object AppIcons {
    private const val SIZE = 144
    private const val PREFS = "sent-icons"

    fun reset(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()

    private fun render(c: Context, pkg: String): ByteArray {
        val icon = c.packageManager.getApplicationIcon(pkg)
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        try {
            icon.setBounds(0, 0, SIZE, SIZE)
            icon.draw(Canvas(bitmap))
            val bytes = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            return bytes.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    @Suppress("DEPRECATION")
    fun sync(c: Context, pairing: Pairing, packages: Set<String>, rules: GameRules) {
        val sent = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var attempts = 0
        var uploaded = 0
        for (pkg in packages.sortedBy { sent.getLong("attempt:$it", 0) }) {
            if (!GameRules.isPackageName(pkg) || !rules.isGame(pkg, Usage.meta(c, pkg))) continue
            val updated = runCatching { c.packageManager.getPackageInfo(pkg, 0).lastUpdateTime }.getOrNull() ?: continue
            if (sent.getLong(pkg, -1) == updated) continue
            if (++attempts > 4) break
            sent.edit().putLong("attempt:$pkg", System.currentTimeMillis()).apply()
            val png = runCatching { render(c, pkg) }.getOrNull() ?: continue
            val result = pairing.urls.firstNotNullOfOrNull { Http.icon("$it/v1/android-icon/$pkg", png, pairing.token) } ?: break
            if (result.status == 200 && result.body == """{"stored":1}""") {
                sent.edit().putLong(pkg, updated).apply()
                uploaded++
            } else if (result.status != 400) break
        }
        if (uploaded > 0) Log.add(c, "sent $uploaded game icon(s)")
    }
}
