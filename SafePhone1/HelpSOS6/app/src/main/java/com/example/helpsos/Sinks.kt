package com.example.helpsos

import android.content.Context
import android.location.Location
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.SmsManager

/**
 * A "connector": one way of delivering the phone's location.
 * To add another (Telegram, your own server, ...), implement this
 * interface and return it from [Sinks.pick].
 */
interface LocationSink {
    fun send(ctx: Context, l: Location, replyTo: String)
}

/** Online connector: overwrites a single record in Firebase on every call (every 5 s). */
object FirebaseSink : LocationSink {
    override fun send(ctx: Context, l: Location, replyTo: String) {
        Thread {
            try {
                val cx = java.net.URL("${Config.DB_URL}/loc/${Config.DB_KEY}.json")
                    .openConnection() as java.net.HttpURLConnection
                cx.requestMethod = "PUT"; cx.doOutput = true; cx.connectTimeout = 5000
                val json = """{"lat":${l.latitude},"lon":${l.longitude},"acc":${l.accuracy},"t":${System.currentTimeMillis()}}"""
                cx.outputStream.use { it.write(json.toByteArray()) }
                cx.responseCode; cx.disconnect()
            } catch (_: Exception) {}
        }.start()
    }
}

/** Offline connector: SMS back to the sender, throttled to stay under Android's SMS limit. */
object SmsSink : LocationSink {
    private var last = 0L
    @Volatile var announce = true   // true = next fix is sent to every trusted number
    override fun send(ctx: Context, l: Location, replyTo: String) {
        val now = System.currentTimeMillis()
        if (now - last < Config.SMS_EVERY_MS - 500) return
        last = now
        // Plain ASCII only (no special characters) so it stays a normal 160-char SMS
        val txt = "Phone location: https://maps.google.com/?q=${l.latitude},${l.longitude} (+-${l.accuracy.toInt()}m)\n${l.latitude},${l.longitude}"
        val targets = if (announce) { announce = false; (Trusted.all(ctx) + replyTo).distinctBy { Trusted.key(it) } }
                      else listOf(replyTo)
        for (t in targets) smsReply(ctx, t, txt)
    }
}

object Sinks {
    private fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    /** Pick the connector for right now. Edit this to change or add connectors. */
    fun pick(ctx: Context): LocationSink =
        if (Config.USE_DATABASE && Config.DB_URL.isNotEmpty() && online(ctx)) FirebaseSink else SmsSink
}
