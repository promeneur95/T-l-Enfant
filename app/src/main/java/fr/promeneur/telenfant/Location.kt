package fr.promeneur.telenfant

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Localisation du téléphone. */
object Locator {
    fun hasPermission(c: Context) =
        c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun lastKnown(c: Context): Location? {
        if (!hasPermission(c)) return null
        val lm = c.getSystemService(LocationManager::class.java) ?: return null
        return lm.getProviders(true).mapNotNull {
            try { lm.getLastKnownLocation(it) } catch (_: Exception) { null }
        }.maxByOrNull { it.time }
    }

    /** Âge réel d'une position (insensible aux changements d'heure). */
    fun ageMs(loc: Location) = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L

    /**
     * Position actuelle : écoute toutes les sources et garde la plus précise. S'arrête dès 20 m de précision,
     * après 15 s si l'on a 50 m, sinon au bout du délai. À défaut, dernière position connue.
     */
    @SuppressLint("MissingPermission")
    fun current(c: Context, timeoutMs: Long, cb: (Location?) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val lm = c.getSystemService(LocationManager::class.java)
        if (!hasPermission(c) || lm == null) { main.post { cb(null) }; return }
        main.post {
            var best: Location? = null
            var done = false
            var settled = false
            var listener: LocationListener? = null
            fun finish() {
                if (done) return
                done = true
                listener?.let { try { lm.removeUpdates(it) } catch (_: Exception) {} }
                cb(best ?: lastKnown(c))
            }
            fun goodEnough() = best?.let { it.accuracy <= 20f || (settled && it.accuracy <= 50f) } == true
            val l = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    // Une position gardée en mémoire par le système n'est pas la position actuelle
                    if (done || !location.hasAccuracy() || ageMs(location) > 20_000L) return
                    if (best.let { it == null || location.accuracy <= it.accuracy }) best = location
                    if (goodEnough()) finish()
                }
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            }
            listener = l
            val started = lm.getProviders(true).count { p ->
                try { lm.requestLocationUpdates(p, 1_000L, 0f, l, Looper.getMainLooper()); true } catch (_: Exception) { false }
            }
            if (started == 0) finish()
            else {
                main.postDelayed({ settled = true; if (goodEnough()) finish() }, 15_000L)
                main.postDelayed({ finish() }, timeoutMs)
            }
        }
    }

    @Suppress("DEPRECATION")
    fun address(c: Context, loc: Location): String? = try {
        Geocoder(c, Locale.FRANCE).getFromLocation(loc.latitude, loc.longitude, 1)
            ?.firstOrNull()?.getAddressLine(0)
    } catch (_: Exception) { null }

    fun mapsLink(loc: Location) =
        "https://maps.google.com/?q=%.6f,%.6f".format(Locale.US, loc.latitude, loc.longitude)

    fun battery(c: Context): Int =
        c.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
}

/** Alerte SOS : SMS avec position et adresse aux contacts SOS. */
object Sos {
    fun targets(c: Context): List<Contact> {
        val all = Store.contacts(c)
        return all.filter { it.sos }.ifEmpty { all }
    }

    fun send(c: Context, onStatus: (String) -> Unit) {
        val app = c.applicationContext
        val main = Handler(Looper.getMainLooper())
        val targets = targets(app)
        if (targets.isEmpty()) { onStatus("Aucun contact à prévenir"); return }
        onStatus("Recherche de ta position…")
        // Un premier SMS part tout de suite, la position suit dès qu'elle est trouvée
        Thread { targets.forEach { SmsStore.send(app, it.number, "SOS de ${name(app)} ! Envoi de ma position en cours...") } }.start()
        Locator.current(app, 30_000) { loc ->
            Thread {
                val text = buildString {
                    append("SOS de ${name(app)} !")
                    if (loc != null) {
                        append("\nPosition : ").append(Locator.mapsLink(loc))
                        append(" (precision ${loc.accuracy.toInt()} m)")
                        Locator.address(app, loc)?.let { append("\nAdresse : ").append(it) }
                    } else {
                        append("\nPosition introuvable (GPS indisponible).")
                    }
                    append("\nBatterie : ${Locator.battery(app)} %")
                    append("\nHeure : ").append(SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date()))
                }
                targets.forEach { SmsStore.send(app, it.number, text) }
                Tracker.publish(app, loc, sos = true)
                main.post { onStatus("SOS envoyé à " + targets.joinToString(", ") { it.name }) }
            }.start()
        }
    }

    private fun name(c: Context) = Store.childName(c).ifBlank { "ton enfant" }
}

/**
 * Partage de position chiffré via le relais n8n (le serveur ne voit que des messages chiffrés).
 * Le « code de suivi » est le seul secret : il donne le canal et la clé de chiffrement (AES-GCM).
 */
object Tracker {
    /** Relais chiffré sur le serveur n8n de Stellaris (workflow « Tél Enfant - Relais des téléphones »). */
    private const val RELAY = "https://n8n.stellaris-gestion.com/webhook/telenfant"
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun newCode(): String {
        val r = SecureRandom()
        return (1..16).map { ALPHABET[r.nextInt(ALPHABET.length)] }.chunked(4).joinToString("-") { it.joinToString("") }
    }

    fun normalize(code: String) = code.uppercase().filter { it in ALPHABET }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())

    fun topic(code: String) = "te" + sha("topic:" + normalize(code)).joinToString("") { "%02x".format(it) }.take(30)

    private fun key(code: String) = SecretKeySpec(sha("key:" + normalize(code)), "AES")

    fun encrypt(code: String, plain: String): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(code), GCMParameterSpec(128, iv))
        return Base64.encodeToString(iv + cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    fun decrypt(code: String, b64: String): String? = try {
        val all = Base64.decode(b64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(code), GCMParameterSpec(128, all.copyOfRange(0, 12)))
        String(cipher.doFinal(all.copyOfRange(12, all.size)))
    } catch (_: Exception) { null }

    fun encryptBytes(code: String, data: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(code), GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(data)
    }

    fun decryptBytes(code: String, all: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(code), GCMParameterSpec(128, all.copyOfRange(0, 12)))
        return cipher.doFinal(all.copyOfRange(12, all.size))
    }

    /** Raison du dernier échec d'envoi (affichée au parent pour diagnostic). */
    @Volatile var lastError: String = ""

    private fun describe(e: Exception) = when (e) {
        is java.net.UnknownHostException -> "pas d'internet ou serveur introuvable"
        is java.net.SocketTimeoutException -> "délai dépassé"
        else -> e.javaClass.simpleName + (e.message?.let { " : $it" } ?: "")
    }

    /** Appel JSON au relais n8n ; renvoie la réponse, ou null (raison dans lastError). */
    private fun call(path: String, body: JSONObject?, timeout: Int = 20000): JSONObject? = try {
        val conn = (URL("$RELAY/$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = timeout
            if (body != null) {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        if (body != null) conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val rc = conn.responseCode
        if (rc !in 200..299) {
            lastError = if (rc == 404) "relais n8n inactif (HTTP 404)" else "réponse du serveur HTTP $rc"
            conn.disconnect()
            null
        } else {
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            lastError = ""
            JSONObject(text.ifBlank { "{}" })
        }
    } catch (e: Exception) { lastError = describe(e); null }

    /** Dépose un fichier chiffré sur le relais (conservé 24 h) et renvoie son lien. */
    fun uploadFile(code: String, data: ByteArray): String? {
        val d = Base64.encodeToString(encryptBytes(code, data), Base64.NO_WRAP)
        val k = call("file", JSONObject().put("d", d), 120000)?.optString("k")?.takeIf { it.isNotEmpty() } ?: run {
            if (lastError.isEmpty()) lastError = "réponse inattendue du relais"
            return null
        }
        return "$RELAY/fget?k=$k"
    }

    fun downloadFile(code: String, url: String): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 120000
        }
        val d = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("d")
        if (d.isEmpty()) throw IllegalStateException("fichier expiré")
        return decryptBytes(code, Base64.decode(d, Base64.NO_WRAP))
    }

    /** Envoie un message chiffré sur un canal (à appeler hors du fil principal). */
    fun post(code: String, topic: String, json: JSONObject): Boolean =
        call("pub", JSONObject().put("topic", topic).put("m", encrypt(code, json.toString()))) != null

    /** Envoie la position (à appeler hors du fil principal). */
    fun publish(c: Context, loc: Location?, sos: Boolean, kind: String = "pos") {
        if (!Store.trackingEnabled(c)) return
        val code = Store.trackingCode(c)
        val json = JSONObject()
            .put("type", kind)
            .put("name", Store.childName(c))
            .put("t", System.currentTimeMillis())
            .put("bat", Locator.battery(c))
            .put("sos", sos)
        // Zone confirmée par ce téléphone : le téléphone parent s'y fie au lieu de la recalculer
        Store.currentZone(c)?.let { json.put("z", it) }
        if (loc != null) {
            json.put("lat", loc.latitude).put("lon", loc.longitude).put("acc", loc.accuracy.toDouble())
            // Heure réelle du relevé : une ancienne position ne doit pas passer pour une position fraîche
            if (loc.time > 0) json.put("lt", loc.time)
        }
        post(code, topic(code), json)
    }

    /**
     * Messages reçus sur un canal : (identifiant, contenu déchiffré).
     * [since] : identifiant du dernier message déjà traité, ou durée (« 12h », « 1h », « 30s »).
     */
    fun pollEvents(code: String, topic: String, since: String): List<Pair<String, JSONObject>> {
        val now = System.currentTimeMillis()
        val after = since.toLongOrNull() ?: 0L
        val window = if (after > 0) 12 * 3600_000L else {
            val n = since.dropLast(1).toLongOrNull() ?: 12
            when (since.lastOrNull()) { 'h' -> n * 3600_000L; 'm' -> n * 60_000L; 's' -> n * 1000L; else -> 12 * 3600_000L }
        }
        val resp = call("poll", JSONObject().put("topic", topic).put("after", after).put("minT", now - window), 30000)
            ?: throw java.io.IOException(lastError)
        val out = mutableListOf<Pair<String, JSONObject>>()
        val msgs = resp.optJSONArray("msgs") ?: return out
        for (i in 0 until msgs.length()) {
            try {
                val ev = msgs.getJSONObject(i)
                decrypt(code, ev.optString("m").trim())?.let { out += ev.optLong("id").toString() to JSONObject(it) }
            } catch (_: Exception) {}
        }
        return out
    }

    /** Côté parent : positions et états reçus. */
    fun poll(code: String, since: String): List<JSONObject> = pollEvents(code, topic(code), since).map { it.second }
}

/**
 * Service « gardien » du téléphone de l'enfant, toujours actif :
 * suivi de position (si activé), plages horaires, temps d'écran, alertes batterie, commandes à distance.
 */
class TrackingService : Service() {
    companion object {
        private const val MIN_INTERVAL = 6 * 60_000L
        private const val HEARTBEAT = 30 * 60_000L
        private const val MIN_DISTANCE = 100f
        private const val TICK = 60_000L
        /** Réveil programmé : le téléphone en veille continue de lire les commandes et d'envoyer sa position. */
        private const val WAKE_PERIOD = 5 * 60_000L
        const val ACTION_WAKE = "fr.promeneur.telenfant.WAKE"

        fun sync(c: Context, action: String? = null) {
            val i = Intent(c, TrackingService::class.java).setAction(action)
            try {
                if (Store.mode(c) == "child" && Locator.hasPermission(c)) c.startForegroundService(i) else c.stopService(i)
            } catch (_: Exception) {}
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastSent: Location? = null
    private var lastSentAt = 0L
    private var listening = false
    /** Dernière position reçue mais pas encore envoyée (intervalle minimal non écoulé). */
    private var pending: Location? = null
    private var locating = false
    /** Dernière position retenue, pour écarter les relevés nettement moins bons qui la suivent. */
    private var lastFix: Location? = null
    private val polling = AtomicBoolean(false)

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = consider(location)
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, TICK)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("suivi", "Protection du téléphone", NotificationManager.IMPORTANCE_MIN))
        val notif = Notification.Builder(this, "suivi")
            .setContentTitle("Tél Enfant veille sur ce téléphone")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(7, notif)
        updateListening()
        handler.post(ticker)
        scheduleWake()
        try { registerReceiver(shutdown, android.content.IntentFilter(Intent.ACTION_SHUTDOWN)) } catch (_: Exception) {}
    }

    private val shutdown = ShutdownReceiver()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Store.mode(this) != "child") { stopSelf(); return START_STICKY }
        updateListening()
        if (intent?.action == ACTION_WAKE) tick()
        scheduleWake()
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        try { unregisterReceiver(shutdown) } catch (_: Exception) {}
        stopListening()
        super.onDestroy()
    }

    /** GPS uniquement quand le suivi est activé (économie de batterie). */
    @SuppressLint("MissingPermission")
    private fun updateListening() {
        val want = Store.trackingEnabled(this)
        if (want == listening) return
        if (!want) { stopListening(); return }
        val lm = getSystemService(LocationManager::class.java) ?: return
        lm.getProviders(true).forEach { p ->
            try { lm.requestLocationUpdates(p, 60_000L, 30f, listener, Looper.getMainLooper()) } catch (_: Exception) {}
        }
        listening = true
    }

    private fun stopListening() {
        try { getSystemService(LocationManager::class.java)?.removeUpdates(listener) } catch (_: Exception) {}
        listening = false
    }

    private fun tick() {
        val app = applicationContext
        updateListening()
        try {
            Rules.flushUsage(app)
            Rules.enforce(app)
        } catch (_: Exception) {}
        checkBattery()
        if (!Store.trackingEnabled(app)) return
        flushPosition()
        pollNow()
    }

    private fun pollNow() {
        val app = applicationContext
        if (!Store.trackingEnabled(app)) return
        if (polling.compareAndSet(false, true)) {
            Thread { try { Remote.pollCommands(app) } catch (_: Exception) {} finally { polling.set(false) } }.start()
        }
    }

    /** Prochain réveil : dès que la position en attente peut partir, sinon toutes les 5 minutes. */
    private fun scheduleWake() {
        val wait = if (pending != null) MIN_INTERVAL - (System.currentTimeMillis() - lastSentAt) + 2_000L else WAKE_PERIOD
        Wake.schedule(this, wait.coerceIn(15_000L, WAKE_PERIOD))
    }

    /** Envoie la position restée en attente, ou un point régulier si rien n'est parti depuis 30 minutes. */
    private fun flushPosition() {
        val now = System.currentTimeMillis()
        val p = pending
        if (p != null && now - lastSentAt >= MIN_INTERVAL) {
            send(p)
        } else if (now - lastSentAt >= HEARTBEAT && !locating) {
            locating = true
            Wake.hold(this, 45_000L)
            Locator.current(this, 30_000) { loc ->
                locating = false
                if (loc != null) try { Zones.check(this, loc) } catch (_: Exception) {}
                send(loc)
            }
        }
    }

    private fun checkBattery() {
        val app = applicationContext
        val level = Locator.battery(app)
        val charging = getSystemService(BatteryManager::class.java)?.isCharging == true
        if (charging || level >= 30) { Store.setBatteryAlerted(app, false); return }
        if (level in 0..15 && !Store.batteryAlerted(app) && Store.alertsEnabled(app)) {
            Store.setBatteryAlerted(app, true)
            Alerts.sms(app, "Batterie faible ($level %) sur le téléphone de ${Alerts.name(app)}. Pensez à le recharger.")
            Thread { Tracker.publish(app, Locator.lastKnown(app), sos = false) }.start()
        }
    }

    private fun consider(loc: Location) {
        if (!loc.hasAccuracy() || loc.accuracy > ZoneLogic.MAX_ACCURACY) return
        if (lastFix?.let { ZoneLogic.isWorse(it.accuracy, it.time, loc.accuracy, loc.time) } == true) return
        lastFix = loc
        try { Zones.check(this, loc) } catch (_: Exception) {}
        val now = System.currentTimeMillis()
        val prev = lastSent
        val moved = prev == null || prev.distanceTo(loc) >= MIN_DISTANCE
        when {
            (moved && now - lastSentAt >= MIN_INTERVAL) || now - lastSentAt >= HEARTBEAT -> send(loc)
            // Trop tôt pour renvoyer : on la garde. Sans cela, la position d'arrivée était perdue
            // (le téléphone ne bouge plus, donc plus aucune position n'est reçue ensuite).
            moved -> { pending = loc; scheduleWake() }
            else -> pending = null
        }
    }

    private fun send(loc: Location?) {
        lastSentAt = System.currentTimeMillis()
        if (loc != null) lastSent = loc
        pending = null
        Wake.hold(this, 20_000L)
        Thread { Tracker.publish(applicationContext, loc, sos = false) }.start()
    }
}

/**
 * Zones (maison, école…) créées sur le téléphone parent et transmises à celui de l'enfant,
 * qui prévient alors lui-même les contacts SOS par SMS à chaque arrivée et départ, sans internet.
 */
object Zones {
    fun parse(a: JSONArray?): List<Zone> = try {
        (0 until (a?.length() ?: 0)).map {
            val o = a!!.getJSONObject(it)
            Zone(o.getString("n"), o.getDouble("lat"), o.getDouble("lon"), o.optInt("r", 150))
        }
    } catch (e: Exception) { emptyList() }

    /** Empreinte identique sur les deux téléphones : le parent sait si l'enfant a bien reçu les zones. */
    fun hash(list: List<Zone>): String = list.joinToString("|") {
        "${it.name};${"%.5f".format(Locale.US, it.lat)};${"%.5f".format(Locale.US, it.lon)};${it.radius}"
    }.hashCode().toString()

    private const val CONFIRM_DELAY = 60_000L
    private const val MAX_TRIES = 4

    /** Changement de zone vu une fois, en cours de vérification (fil principal uniquement). */
    private var candidate: String? = null
    private var confirmed = 0
    private var tries = 0
    private var checking = false

    private fun zoneAt(c: Context, loc: Location): String? {
        if (!loc.hasAccuracy() || Locator.ageMs(loc) > 3 * 60_000L) return null
        return ZoneLogic.decide(Store.currentZone(c), Store.zones(c).map {
            val d = FloatArray(1)
            Location.distanceBetween(loc.latitude, loc.longitude, it.lat, it.lon, d)
            ZoneLogic.Near(it.name, d[0], it.radius)
        }, loc.accuracy)
    }

    /**
     * À chaque nouvelle position : si l'enfant semble avoir changé de zone, on vérifie avec de nouveaux relevés
     * avant de prévenir. Une position isolée et fausse ne déclenche donc plus d'alerte.
     */
    fun check(c: Context, loc: Location) {
        val app = c.applicationContext
        if (checking || Store.zones(app).isEmpty()) return
        val now = zoneAt(app, loc) ?: return
        if (now == Store.currentZone(app)) return
        candidate = now
        confirmed = 0
        tries = 0
        checking = true
        verifyLater(app)
    }

    private fun verifyLater(app: Context) {
        Wake.hold(app, CONFIRM_DELAY + 45_000L)
        Handler(Looper.getMainLooper()).postDelayed({
            Locator.current(app, 30_000L) { loc ->
                try { verify(app, loc) } catch (_: Exception) { checking = false }
            }
        }, CONFIRM_DELAY)
    }

    private fun verify(app: Context, loc: Location?) {
        tries++
        val now = loc?.let { zoneAt(app, it) }
        when {
            now != null && now != candidate -> { checking = false; return } // fausse alerte
            now != null -> confirmed++
        }
        if (confirmed >= ZoneLogic.confirmations(candidate ?: "")) {
            checking = false
            commit(app, candidate ?: "", loc)
        } else if (tries < MAX_TRIES) verifyLater(app)
        else checking = false // toujours incertain : la prochaine position relancera la vérification
    }

    private fun commit(c: Context, now: String, loc: Location?) {
        val before = Store.currentZone(c)
        if (now == before) return
        Store.setCurrentZone(c, now)
        Wake.hold(c, 20_000L)
        Thread { try { Tracker.publish(c, loc, sos = false) } catch (_: Exception) {} }.start()
        // Première détermination après réception des zones : rien à signaler
        if (before == null || !Store.alertsEnabled(c)) return
        val parts = mutableListOf<String>()
        if (before.isNotEmpty()) parts += "a quitte : $before"
        if (now.isNotEmpty()) parts += "est arrive : $now"
        if (parts.isEmpty()) return
        val time = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date())
        val text = "${Alerts.name(c)} ${parts.joinToString(" et ")} ($time)."
        Thread { Store.contacts(c).filter { it.sos }.forEach { SmsStore.send(c, it.number, text, visible = false) } }.start()
    }
}

/** SMS automatiques aux parents (contacts SOS). */
object Alerts {
    fun name(c: Context) = Store.childName(c).ifBlank { "votre enfant" }

    fun sms(c: Context, text: String) {
        Thread { Sos.targets(c).forEach { SmsStore.send(c, it.number, text) } }.start()
    }
}

/** Extinction du téléphone : prévenir les parents. */
class ShutdownReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Store.mode(context) != "child" || !Store.alertsEnabled(context)) return
        val text = "Le téléphone de ${Alerts.name(context)} s'éteint (batterie ${Locator.battery(context)} %)."
        Sos.targets(context).forEach { SmsStore.send(context, it.number, text) }
    }
}

/** Garde le téléphone éveillé le temps d'un travail, et programme le prochain réveil du service gardien. */
object Wake {
    private var lock: PowerManager.WakeLock? = null
    private var heldUntil = 0L

    @Synchronized
    fun hold(c: Context, ms: Long) {
        try {
            val l = lock ?: c.applicationContext.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "telenfant:travail")
                .also { it.setReferenceCounted(false); lock = it }
            // Une demande courte ne doit pas écourter une demande plus longue déjà en cours
            val now = SystemClock.elapsedRealtime()
            heldUntil = maxOf(heldUntil, now + ms)
            l.acquire(heldUntil - now)
        } catch (_: Exception) {}
    }

    fun schedule(c: Context, delayMs: Long) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            c, 77, Intent(c, WakeReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val at = SystemClock.elapsedRealtime() + delayMs
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                return
            }
        } catch (_: Exception) {}
        try { am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) } catch (_: Exception) {}
    }
}

/** Réveil programmé : relance le service gardien même quand le téléphone dort au fond du cartable. */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Store.mode(context) != "child") return
        Wake.hold(context, 30_000L)
        // Le réveil suivant est programmé d'abord : la chaîne ne s'interrompt jamais
        Wake.schedule(context, 5 * 60_000L)
        TrackingService.sync(context, TrackingService.ACTION_WAKE)
    }
}
