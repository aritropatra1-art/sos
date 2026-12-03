package com.example.helpsos

import android.Manifest
import android.app.*
import android.app.admin.*
import android.content.*
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.*
import android.provider.Telephony
import android.telephony.SmsManager
import android.widget.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*

object Config {
    // Values come from secrets.properties (never committed). See README.
    val TRUSTED: Set<String> = BuildConfig.TRUSTED.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    val PIN: String = BuildConfig.PIN
    val LOCK_PASSWORD: String = BuildConfig.LOCK_PASSWORD
    val DB_URL: String = BuildConfig.DB_URL.trimEnd('/')
    val DB_KEY: String = BuildConfig.DB_KEY
    const val INTERVAL_MS = 5_000L          // live update rate when online
    const val SMS_EVERY_MS = 5_000L         // SMS rate
    const val USE_DATABASE = false          // database connector is OFF for now (see Sinks.kt)
}

class AdminReceiver : DeviceAdminReceiver()

fun dpm(c: Context) = c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
fun admin(c: Context) = ComponentName(c, AdminReceiver::class.java)

fun lockDevice(c: Context) {
    val d = dpm(c)
    if (!d.isAdminActive(admin(c))) return
    // Device owner can switch GPS on silently (Android 11+)
    if (d.isDeviceOwnerApp(c.packageName)) {
        val a = admin(c)
        try { if (Build.VERSION.SDK_INT >= 30) d.setLocationEnabled(a, true) } catch (_: Exception) {}
        // Device owner is exempt from the Android 10+ Wi-Fi toggle ban
        try { (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).isWifiEnabled = true } catch (_: Exception) {}
        // Stop the thief from cutting the network or location
        for (r in listOf(UserManager.DISALLOW_AIRPLANE_MODE, UserManager.DISALLOW_CONFIG_WIFI,
                         UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS, UserManager.DISALLOW_CONFIG_LOCATION)) {
            try { d.addUserRestriction(a, r) } catch (_: Exception) {}
        }
    }
    // Setting a new password needs the reset token (set in MainActivity) and
    // only works on Android 8+ when the app is device/profile owner.
    try {
        val token = c.getSharedPreferences("p", 0).getString("tok", null)?.toByteArray(Charsets.ISO_8859_1)
        if (token != null) d.resetPasswordWithToken(admin(c), Config.LOCK_PASSWORD, token, 0)
    } catch (_: Exception) {}
    d.lockNow()
}

class SmsTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val m = Telephony.Sms.Intents.getMessagesFromIntent(i)
        val from = m.firstOrNull()?.originatingAddress ?: return
        val body = m.joinToString("") { it.messageBody }.trim().lowercase()
        if (Config.TRUSTED.none { from.endsWith(it.takeLast(10)) }) return
        val parts = body.split(Regex("\\s+"))
        if (parts.size != 2 || parts[1] != Config.PIN) return   // wrong/missing PIN: ignore silently
        when (parts[0]) {
            "help-locate" -> {
                lockDevice(c)
                ContextCompat.startForegroundService(c,
                    Intent(c, TrackerService::class.java).putExtra("to", from))
            }
            "help-stop" -> c.stopService(Intent(c, TrackerService::class.java))
            "help-reset" -> if (dpm(c).isAdminActive(admin(c))) dpm(c).wipeData(0)
        }
    }
}

class TrackerService : Service() {
    private lateinit var client: FusedLocationProviderClient
    private var cb: LocationCallback? = null

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val to = i?.getStringExtra("to") ?: return START_NOT_STICKY
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("t", "Tracking", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, NotificationCompat.Builder(this, "t")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Help SOS active").build())

        client = LocationServices.getFusedLocationProviderClient(this)
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, Config.INTERVAL_MS).build()
        cb = object : LocationCallback() {
            override fun onLocationResult(r: LocationResult) {
                val l = r.lastLocation ?: return
                // Delivery is handled by a separate connector (see Sinks.kt)
                Sinks.pick(this@TrackerService).send(this@TrackerService, l, to)
            }
        }
        try { client.requestLocationUpdates(req, cb!!, Looper.getMainLooper()) } catch (_: SecurityException) {}
        return START_STICKY
    }

    override fun onDestroy() { cb?.let { client.removeLocationUpdates(it) } }
}

class MainActivity : Activity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val t = TextView(this).apply {
            setPadding(48, 96, 48, 48)
            text = "Help SOS\n\n1. Grant permissions\n2. Enable device admin\n3. Allow location 'All the time'\n\nCommands: help-locate, help-stop, help-reset"
        }
        setContentView(t)
        requestPermissions(arrayOf(
            Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS,
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS), 1)
        if (!dpm(this).isAdminActive(admin(this))) {
            startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin(this)))
        } else if (Build.VERSION.SDK_INT >= 26) {
            val tok = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val str = String(tok, Charsets.ISO_8859_1)
            if (dpm(this).setResetPasswordToken(admin(this), tok)) {
                getSharedPreferences("p", 0).edit().putString("tok", str).apply()
            }
        }
    }
}
