package com.example.helpsos

import android.Manifest
import android.app.*
import android.app.admin.*
import android.content.*
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.*
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import android.text.InputType
import android.util.Base64
import android.provider.Telephony
import android.view.Gravity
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
    const val CALL_SECONDS = 30             // how long each alert call rings before the next number
    const val USE_DATABASE = false          // database connector is OFF for now (see Sinks.kt)
}

class AdminReceiver : DeviceAdminReceiver()

fun dpm(c: Context) = c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
fun admin(c: Context) = ComponentName(c, AdminReceiver::class.java)

/** Small on-device log so you can see WHY a text was or wasn't acted on (PIN is never logged). */
object Status {
    fun log(c: Context, m: String) {
        val p = c.getSharedPreferences("log", 0)
        val old = p.getString("l", "")!!.lines().filter { it.isNotBlank() }.takeLast(7)
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        p.edit().putString("l", (old + "$t $m").joinToString("\n")).apply()
    }
    fun read(c: Context) = c.getSharedPreferences("log", 0).getString("l", "")!!.ifBlank { "(no texts seen yet)" }
}

/** Numbers allowed to send commands: built-in (secrets.properties) + ones added in the app. */
object Trusted {
    private fun prefs(c: Context) = c.getSharedPreferences("trusted", 0)
    private fun digits(n: String) = n.filter { it.isDigit() }
    fun added(c: Context): Set<String> = prefs(c).getStringSet("n", emptySet())!!.toSet()
    fun all(c: Context): Set<String> = Config.TRUSTED + added(c)
    fun add(c: Context, raw: String): Boolean {
        val n = raw.filter { it.isDigit() || it == '+' }
        if (digits(n).length < 7) return false
        prefs(c).edit().putStringSet("n", added(c) + n).apply()
        return true
    }
    fun remove(c: Context, n: String) { prefs(c).edit().putStringSet("n", added(c) - n).apply() }
    fun key(n: String) = digits(n).takeLast(10)
    fun matches(c: Context, from: String): Boolean {
        val f = digits(from)
        return f.length >= 7 && all(c).any { f.takeLast(10) == digits(it).takeLast(10) }
    }
}

/** Your own PIN and lock password, saved on this phone only (never in git). Fall back to build placeholders. */
object Secrets {
    private fun prefs(c: Context) = c.getSharedPreferences("secrets", 0)
    fun pin(c: Context): String = prefs(c).getString("pin", null) ?: Config.PIN
    fun lockPw(c: Context): String = prefs(c).getString("lock", null) ?: Config.LOCK_PASSWORD
    fun imei(c: Context): String = prefs(c).getString("imei", "")!!
    fun setImei(c: Context, v: String): Boolean {
        if (v.length !in 14..17 || !v.all { it.isDigit() }) return false
        prefs(c).edit().putString("imei", v).apply(); return true
    }
    fun pinIsCustom(c: Context) = prefs(c).contains("pin")
    fun lockIsCustom(c: Context) = prefs(c).contains("lock")
    fun setPin(c: Context, v: String): Boolean {
        if (v.length !in 4..12 || !v.all { it.isDigit() }) return false
        prefs(c).edit().putString("pin", v).apply(); return true
    }
    fun setLock(c: Context, v: String): Boolean {
        if (v.length !in 4..16 || !v.all { it.isDigit() }) return false
        prefs(c).edit().putString("lock", v).apply(); return true
    }
}

/** Which functions are switched on. All default to ON; change them in the app. */
object Features {
    private fun p(c: Context) = c.getSharedPreferences("features", 0)
    fun get(c: Context, k: String) = p(c).getBoolean(k, true)
    fun set(c: Context, k: String, v: Boolean) { p(c).edit().putBoolean(k, v).apply() }
}

/** Options for help-reset. Stored on the phone. */
object ResetOpts {
    private fun p(c: Context) = c.getSharedPreferences("reset", 0)
    fun enabled(c: Context) = p(c).getBoolean("on", true)
    fun sd(c: Context) = p(c).getBoolean("sd", false)
    fun esim(c: Context) = p(c).getBoolean("esim", false)
    fun set(c: Context, key: String, v: Boolean) { p(c).edit().putBoolean(key, v).apply() }
    fun flags(c: Context): Int {
        var f = 0
        if (sd(c)) f = f or DevicePolicyManager.WIPE_EXTERNAL_STORAGE
        if (esim(c) && Build.VERSION.SDK_INT >= 28) f = f or DevicePolicyManager.WIPE_EUICC
        return f
    }
}

fun smsReply(c: Context, to: String, msg: String) {
    try {
        val sm = c.getSystemService(SmsManager::class.java) ?: SmsManager.getDefault()
        sm.sendMultipartTextMessage(to, null, sm.divideMessage(msg), null, null)
    } catch (_: Exception) {}
}

object AlertOpts {
    private fun p(c: Context) = c.getSharedPreferences("alerts", 0)
    fun calls(c: Context) = p(c).getBoolean("calls", true)
    fun texts(c: Context) = p(c).getBoolean("texts", true)
    fun set(c: Context, k: String, v: Boolean) { p(c).edit().putBoolean(k, v).apply() }
}

/** IMEI you saved in the app; otherwise tries to read it (only works as device owner on Android 10+). */
fun deviceImei(c: Context): String {
    val saved = Secrets.imei(c)
    if (saved.isNotBlank()) return saved
    return try {
        if (c.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED)
            c.getSystemService(TelephonyManager::class.java).imei ?: "not available"
        else "not available"
    } catch (e: Exception) { "not available" }
}

/** On help-locate: text every trusted number, then ring them one by one. */
object Alerts {
    private val h = Handler(Looper.getMainLooper())

    fun textAll(c: Context, from: String) {
        if (!AlertOpts.texts(c)) return
        val msg = "LOST PHONE - please help. Phone: ${Build.MANUFACTURER} ${Build.MODEL}. IMEI: ${deviceImei(c)}. Its location will be texted to you."
        for (n in (Trusted.all(c) + from).distinctBy { Trusted.key(it) }) smsReply(c, n, msg)
        Status.log(c, "Alert texts sent")
    }

    fun callAll(c: Context, sender: String, done: () -> Unit = {}) {
        if (!AlertOpts.calls(c) || c.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            Status.log(c, "Alert calls skipped (switched off or no call permission)"); done(); return
        }
        val list = Trusted.all(c).filter { Trusted.key(it) != Trusted.key(sender) }.distinctBy { Trusted.key(it) }
        step(c, list, 0, done)
    }

    private fun step(c: Context, list: List<String>, i: Int, done: () -> Unit) {
        if (i >= list.size) { done(); return }
        val tm = c.getSystemService(TelecomManager::class.java)
        try {
            tm.placeCall(Uri.fromParts("tel", list[i], null), Bundle())
            Status.log(c, "Calling ${list[i]}")
        } catch (e: Exception) { Status.log(c, "Call failed: ${e.javaClass.simpleName}") }
        h.postDelayed({
            try {
                if (Build.VERSION.SDK_INT >= 28 &&
                    c.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) tm.endCall()
            } catch (_: Exception) {}
            h.postDelayed({ step(c, list, i + 1, done) }, 3000)
        }, Config.CALL_SECONDS * 1000L)
    }
}

fun locationOn(c: Context): Boolean {
    val lm = c.getSystemService(LocationManager::class.java)
    return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
    else Settings.Secure.getInt(c.contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0
}

/** Can the app switch location on without the user? Needs device owner (Android 11+) OR the adb-granted WRITE_SECURE_SETTINGS. */
fun canAutoEnableLocation(c: Context): Boolean =
    (Build.VERSION.SDK_INT >= 30 && dpm(c).isDeviceOwnerApp(c.packageName)) ||
        c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

/** Turns location on if it is off. Android does not allow this for normal apps, hence the two special routes. */
fun enableLocation(c: Context) {
    if (locationOn(c)) return
    try {
        if (Build.VERSION.SDK_INT >= 30 && dpm(c).isDeviceOwnerApp(c.packageName)) {
            dpm(c).setLocationEnabled(admin(c), true)
        } else if (c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
            Settings.Secure.putInt(c.contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_HIGH_ACCURACY)
        }
    } catch (e: Exception) { Status.log(c, "Could not enable location: ${e.javaClass.simpleName}") }
    Status.log(c, if (locationOn(c)) "Location turned on" else "Location is still OFF (see setup: auto-enable)")
}

fun lockDevice(c: Context) {
    val d = dpm(c)
    if (!d.isAdminActive(admin(c))) { Status.log(c, "Lock skipped: device admin is not enabled"); return }
    if (Features.get(c, "net") && d.isDeviceOwnerApp(c.packageName)) {
        val a = admin(c)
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
    if (Features.get(c, "password")) {
        try {
            val token = c.getSharedPreferences("p", 0).getString("tok", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            if (token != null) d.resetPasswordWithToken(admin(c), Secrets.lockPw(c), token, 0)
        } catch (_: Exception) {}
    }
    if (Features.get(c, "lock")) d.lockNow()
}

fun runCommand(c: Context, cmd: String, from: String) {
    try {
        when (cmd) {
            "help-locate" -> {
                if (Features.get(c, "locon")) enableLocation(c)
                lockDevice(c)
                if (Features.get(c, "track") || AlertOpts.calls(c)) {
                    try {
                        ContextCompat.startForegroundService(c,
                            Intent(c, TrackerService::class.java).putExtra("to", from))
                    } catch (e: Exception) { Status.log(c, "Tracking failed to start: ${e.javaClass.simpleName}") }
                }
                Alerts.textAll(c, from)
                Status.log(c, "help-locate done (admin=${dpm(c).isAdminActive(admin(c))})")
            }
            "help-stop" -> { c.stopService(Intent(c, TrackerService::class.java)); Status.log(c, "help-stop done") }
            "help-reset" -> when {
                !ResetOpts.enabled(c) -> {
                    Status.log(c, "help-reset ignored: remote reset is turned off in the app")
                    smsReply(c, from, "Remote reset is turned off on this phone.")
                }
                !dpm(c).isAdminActive(admin(c)) -> {
                    Status.log(c, "help-reset failed: device admin not enabled")
                    smsReply(c, from, "Reset failed: device admin is not enabled on this phone.")
                }
                else -> {
                    smsReply(c, from, "Factory reset started.")
                    Thread.sleep(1500)   // let the confirmation SMS leave first
                    dpm(c).wipeData(ResetOpts.flags(c))
                }
            }
        }
    } catch (e: Exception) { Status.log(c, "Error: ${e.javaClass.simpleName} ${e.message}") }
}

class SmsTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val m = Telephony.Sms.Intents.getMessagesFromIntent(i)
        val from = m.firstOrNull()?.originatingAddress ?: return
        val body = m.joinToString("") { it.messageBody }.trim().lowercase()
        if (!Trusted.matches(c, from)) {
            Status.log(c, "SMS from $from ignored: not in trusted list (${Trusted.all(c).size} saved)"); return
        }
        if (!Secrets.pinIsCustom(c)) {
            Status.log(c, "SMS ignored: set your own command PIN in the app first"); return
        }
        val parts = body.split(Regex("\\s+"))
        if (parts.size != 2 || parts[1] != Secrets.pin(c) || parts[0] !in setOf("help-locate", "help-stop", "help-reset")) {
            Status.log(c, "SMS from $from ignored: wrong command or PIN"); return
        }
        runCommand(c, parts[0], from)
    }
}

class TrackerService : Service() {
    private lateinit var client: FusedLocationProviderClient
    private var cb: LocationCallback? = null

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val sp = getSharedPreferences("p", 0)
        // A restart by the system has no intent: resume sending to the saved number
        val to = i?.getStringExtra("to")?.also { sp.edit().putString("to", it).apply() }
            ?: sp.getString("to", null)
            ?: run { stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("t", "Tracking", NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(1, NotificationCompat.Builder(this, "t")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Help SOS active").build())
        } catch (e: Exception) {
            Status.log(this, "Tracking blocked: ${e.javaClass.simpleName}. Set location to 'Allow all the time'")
            stopSelf(); return START_NOT_STICKY
        }
        Status.log(this, "Tracking started")
        if (i?.getStringExtra("to") != null) {      // fresh trigger, not a system restart
            SmsSink.announce = true                 // first location goes to every trusted number
            Alerts.callAll(this, to) { if (!Features.get(this, "track")) stopSelf() }
        }

        client = LocationServices.getFusedLocationProviderClient(this)
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, Config.INTERVAL_MS).build()
        cb = object : LocationCallback() {
            override fun onLocationResult(r: LocationResult) {
                val l = r.lastLocation ?: return
                // Delivery is handled by a separate connector (see Sinks.kt)
                Sinks.pick(this@TrackerService).send(this@TrackerService, l, to)
            }
        }
        if (Features.get(this, "track"))
            try { client.requestLocationUpdates(req, cb!!, Looper.getMainLooper()) } catch (_: SecurityException) {}
        return START_STICKY
    }

    override fun onDestroy() {
        cb?.let { client.removeLocationUpdates(it) }
        getSharedPreferences("p", 0).edit().remove("to").apply()
    }
}

class MainActivity : Activity() {
    private lateinit var box: LinearLayout

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 80, 32, 32) }
        setContentView(ScrollView(this).apply { addView(box) })
    }

    override fun onResume() { super.onResume(); refresh() }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data ?: return
        if (req == 10 && res == RESULT_OK) {
            // Picking a contact gives temporary access to just that row; no contacts permission needed
            contentResolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)
                ?.use { cur -> if (cur.moveToFirst()) { Trusted.add(this, cur.getString(0)) }; Unit }
            refresh()
        }
    }
    override fun onRequestPermissionsResult(r: Int, p: Array<out String>, g: IntArray) { refresh() }

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun settings() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:$packageName")))

    private fun row(label: String, ok: Boolean, onClick: () -> Unit) {
        box.addView(Button(this).apply {
            text = (if (ok) "✅  " else "❌  ") + label
            isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { onClick() }
        })
    }

    private fun refresh() {
        box.removeAllViews()
        box.addView(TextView(this).apply { text = "Help SOS setup\nTap each ❌ to fix it.\n"; textSize = 18f })
        val sms = has(Manifest.permission.RECEIVE_SMS) && has(Manifest.permission.SEND_SMS)
        row("SMS permission", sms) {
            requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS), 1)
            Toast.makeText(this, "If nothing appears: App info > ⋮ menu > Allow restricted settings, then try again", Toast.LENGTH_LONG).show()
        }
        row("Location permission", has(Manifest.permission.ACCESS_FINE_LOCATION)) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 2)
        }
        val bg = Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        row("Location: Allow all the time", bg) {
            if (Build.VERSION.SDK_INT >= 30) { settings(); Toast.makeText(this, "Permissions > Location > Allow all the time", Toast.LENGTH_LONG).show() }
            else requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 3)
        }
        row("Call permission (rings your trusted numbers)",
            has(Manifest.permission.CALL_PHONE) && has(Manifest.permission.READ_PHONE_STATE) &&
                (Build.VERSION.SDK_INT < 28 || has(Manifest.permission.ANSWER_PHONE_CALLS))) {
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.ANSWER_PHONE_CALLS), 5)
        }
        row("Notifications", Build.VERSION.SDK_INT < 33 || has(Manifest.permission.POST_NOTIFICATIONS)) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4)
        }
        row("Device admin", dpm(this).isAdminActive(admin(this))) {
            startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin(this)))
        }
        row("Remote reset ready (needs Device admin + switched on below)", dpm(this).isAdminActive(admin(this)) && ResetOpts.enabled(this)) {}
        row("Battery: no restrictions", getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        row("Your own command PIN set (not the placeholder)", Secrets.pinIsCustom(this)) {}
        row("At least one trusted number (${Trusted.all(this).size})", Trusted.all(this).isNotEmpty()) {}
        row("Can turn location on by itself", canAutoEnableLocation(this)) {
            Toast.makeText(this, "Run the WRITE_SECURE_SETTINGS adb command from the README", Toast.LENGTH_LONG).show()
        }
        row("Device owner (optional: new password, force GPS/Wi-Fi)", dpm(this).isDeviceOwnerApp(packageName)) {
            Toast.makeText(this, "Needs the adb command from the README", Toast.LENGTH_LONG).show()
        }
        box.addView(TextView(this).apply { text = "\nFunctions: choose what runs"; textSize = 16f })
        fun fn(label: String, on: Boolean, set: (Boolean) -> Unit) = box.addView(Button(this).apply {
            text = (if (on) "✅  " else "⬜  ") + label; isAllCaps = false
            setOnClickListener { set(!on); refresh() }
        })
        fn("Lock the screen", Features.get(this, "lock")) { Features.set(this, "lock", it) }
        fn("Set new lock password (device owner only)", Features.get(this, "password")) { Features.set(this, "password", it) }
        fn("Send location texts every 5 s", Features.get(this, "track")) { Features.set(this, "track", it) }
        fn("Turn location on if it is off (needs setup)", Features.get(this, "locon")) { Features.set(this, "locon", it) }
        fn("Force Wi-Fi on + block airplane mode (device owner only)", Features.get(this, "net")) { Features.set(this, "net", it) }
        fn("Text trusted numbers: lost phone + IMEI + location", AlertOpts.texts(this)) { AlertOpts.set(this, "texts", it) }
        fn("Call trusted numbers one by one", AlertOpts.calls(this)) { AlertOpts.set(this, "calls", it) }
        fn("Allow remote factory reset (help-reset)", ResetOpts.enabled(this)) { ResetOpts.set(this, "on", it) }
        box.addView(TextView(this).apply { text = "\nCustom lock"; textSize = 16f })
        box.addView(TextView(this).apply {
            textSize = 13f
            text = "Command PIN: " + (if (Secrets.pinIsCustom(context)) "yours ✅" else "placeholder (set yours below)") +
                "\nLock-screen password: " + (if (Secrets.lockIsCustom(context)) "yours ✅" else "placeholder (set yours below)")
        })
        val pinIn = EditText(this).apply {
            hint = "Command PIN, sent after each command (4-12 digits)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        box.addView(pinIn)
        box.addView(Button(this).apply {
            text = "💾  Save command PIN"; isAllCaps = false
            setOnClickListener {
                if (Secrets.setPin(context, pinIn.text.toString())) {
                    Toast.makeText(context, "Command PIN saved", Toast.LENGTH_SHORT).show(); refresh()
                } else Toast.makeText(context, "Use 4-12 digits", Toast.LENGTH_SHORT).show()
            }
        })
        val lockIn = EditText(this).apply {
            hint = "New lock-screen password set on lock (4-16 digits)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        box.addView(lockIn)
        box.addView(Button(this).apply {
            text = "💾  Save lock password"; isAllCaps = false
            setOnClickListener {
                if (Secrets.setLock(context, lockIn.text.toString())) {
                    Toast.makeText(context, "Lock password saved", Toast.LENGTH_SHORT).show(); refresh()
                } else Toast.makeText(context, "Use 4-16 digits", Toast.LENGTH_SHORT).show()
            }
        })
        box.addView(TextView(this).apply { text = "\nRemote reset (help-reset)"; textSize = 16f })
        fun toggle(label: String, key: String, now: Boolean) = box.addView(Button(this).apply {
            text = (if (now) "✅  " else "⬜  ") + label; isAllCaps = false
            setOnClickListener { ResetOpts.set(context, key, !now); refresh() }
        })
        toggle("Also erase SD card", "sd", ResetOpts.sd(this))
        toggle("Also erase eSIM (you would lose that line!)", "esim", ResetOpts.esim(this))
        box.addView(TextView(this).apply { textSize = 13f; text = "Reset needs only Device admin. No adb/PC setup." })
        box.addView(TextView(this).apply { text = "\nIMEI (sent in the alert texts)"; textSize = 16f })
        val imeiIn = EditText(this).apply {
            hint = if (Secrets.imei(context).isBlank()) "Your IMEI (dial *#06# to see it)" else "IMEI saved: ${Secrets.imei(context)}"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        box.addView(imeiIn)
        box.addView(Button(this).apply {
            text = "💾  Save IMEI"; isAllCaps = false
            setOnClickListener {
                if (Secrets.setImei(context, imeiIn.text.toString())) {
                    Toast.makeText(context, "IMEI saved", Toast.LENGTH_SHORT).show(); refresh()
                } else Toast.makeText(context, "IMEI is 14-17 digits", Toast.LENGTH_SHORT).show()
            }
        })
        box.addView(TextView(this).apply { text = "\nTrusted numbers (can send commands)"; textSize = 16f })
        val input = EditText(this).apply { hint = "+91 98765 43210"; inputType = InputType.TYPE_CLASS_PHONE }
        box.addView(input)
        box.addView(Button(this).apply {
            text = "➕  Add this number"; isAllCaps = false
            setOnClickListener {
                if (Trusted.add(context, input.text.toString())) refresh()
                else Toast.makeText(context, "Enter the full number with country code", Toast.LENGTH_SHORT).show()
            }
        })
        box.addView(Button(this).apply {
            text = "👤  Pick from contacts"; isAllCaps = false
            setOnClickListener {
                startActivityForResult(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI), 10)
            }
        })
        for (n in Trusted.all(this)) box.addView(Button(this).apply {
            val builtIn = n in Config.TRUSTED
            text = "🗑  $n" + if (builtIn) "  (built-in)" else ""; isAllCaps = false
            setOnClickListener {
                if (builtIn) Toast.makeText(context, "Built-in numbers change in secrets.properties", Toast.LENGTH_LONG).show()
                else AlertDialog.Builder(context).setMessage("Remove $n?")
                    .setPositiveButton("Remove") { _, _ -> Trusted.remove(context, n); refresh() }
                    .setNegativeButton("Cancel", null).show()
            }
        })
        box.addView(Button(this).apply {
            text = "▶  Test help-locate on this phone (locks it)"; isAllCaps = false
            setOnClickListener {
                val n = Trusted.all(context).firstOrNull()
                if (n == null) Toast.makeText(context, "No trusted number set", Toast.LENGTH_SHORT).show()
                else { runCommand(context, "help-locate", n); refresh() }
            }
        })
        box.addView(TextView(this).apply {
            textSize = 13f; setPadding(0, 32, 0, 0)
            text = "Log:\n" + Status.read(context)
        })
        // Reset-password token (used to set the new lock password). Created once, kept across launches.
        val sp = getSharedPreferences("p", 0)
        if (Build.VERSION.SDK_INT >= 26 && dpm(this).isAdminActive(admin(this)) && sp.getString("tok", null) == null) {
            try {
                val tok = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                if (dpm(this).setResetPasswordToken(admin(this), tok))
                    sp.edit().putString("tok", Base64.encodeToString(tok, Base64.NO_WRAP)).apply()
            } catch (_: Exception) {}
        }
    }
}
