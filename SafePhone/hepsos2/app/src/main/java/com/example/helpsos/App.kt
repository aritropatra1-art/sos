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
        val token = c.getSharedPreferences("p", 0).getString("tok", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
        if (token != null) d.resetPasswordWithToken(admin(c), Secrets.lockPw(c), token, 0)
    } catch (_: Exception) {}
    d.lockNow()
}

fun runCommand(c: Context, cmd: String, from: String) {
    try {
        when (cmd) {
            "help-locate" -> {
                enableLocation(c)
                lockDevice(c)
                try {
                    ContextCompat.startForegroundService(c,
                        Intent(c, TrackerService::class.java).putExtra("to", from))
                } catch (e: Exception) { Status.log(c, "Tracking failed to start: ${e.javaClass.simpleName}") }
                Status.log(c, "help-locate done (admin=${dpm(c).isAdminActive(admin(c))})")
            }
            "help-stop" -> { c.stopService(Intent(c, TrackerService::class.java)); Status.log(c, "help-stop done") }
            "help-reset" -> if (dpm(c).isAdminActive(admin(c))) dpm(c).wipeData(0)
                            else Status.log(c, "help-reset: device admin not enabled")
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
        row("Notifications", Build.VERSION.SDK_INT < 33 || has(Manifest.permission.POST_NOTIFICATIONS)) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4)
        }
        row("Device admin", dpm(this).isAdminActive(admin(this))) {
            startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin(this)))
        }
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
