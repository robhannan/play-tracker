package io.github.robhannan.playtracker.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.Refresh
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.host.Host
import io.github.robhannan.playtracker.core.host.SecretStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant

/** core's [Host] on the SHIELD: the app's db and Keystore store, its files dir, the build's flags, JobScheduler bookings and Android's bitmap decoder. */
class AndroidHost private constructor(private val app: Context) : Host {
    override val db: Db get() = Db.get(app)
    override val secrets: SecretStore get() = KeystoreSecrets.get(app)
    override val filesDir: File get() = app.filesDir
    override val debug: Boolean get() = BuildConfig.DEBUG
    override val buildSteamId: String get() = BuildConfig.STEAM_ID

    override fun bookSoon(why: String) = CollectJob.bookSoon(app, why)

    override fun bookRefresh(console: Refresh.Console): Instant = CollectJob.bookRefresh(app, console)

    override fun reencodeIcon(bytes: ByteArray): ByteArray? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outMimeType != "image/png" || opts.outWidth != 144 || opts.outHeight != 144) return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val png = ByteArrayOutputStream()
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) return null
        } finally {
            bitmap.recycle()
        }
        return png.toByteArray()
    }

    companion object {
        @Volatile private var instance: AndroidHost? = null

        /** The process's host; also sets up the log and the meters ([FileJournal.init]). */
        fun get(c: Context): AndroidHost {
            FileJournal.init(c)
            return instance ?: synchronized(this) { instance ?: AndroidHost(c.applicationContext).also { instance = it } }
        }
    }
}
