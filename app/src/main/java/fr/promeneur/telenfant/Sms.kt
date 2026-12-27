package fr.promeneur.telenfant

import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Telephony
import android.telephony.SmsManager

data class Sms(val id: Long, val body: String, val date: Long, val incoming: Boolean)

/** Lecture / écriture dans la base SMS du téléphone (rôle « SMS par défaut »). */
object SmsStore {
    const val ACTION_CHANGED = "fr.promeneur.telenfant.SMS_CHANGED"

    fun changed(c: Context) = c.sendBroadcast(Intent(ACTION_CHANGED).setPackage(c.packageName))

    fun insert(c: Context, address: String, body: String, incoming: Boolean, sentAt: Long = System.currentTimeMillis()) {
        val v = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address)
            put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.DATE_SENT, sentAt)
            put(Telephony.Sms.READ, if (incoming) 0 else 1)
            put(Telephony.Sms.SEEN, if (incoming) 0 else 1)
            put(Telephony.Sms.TYPE, if (incoming) Telephony.Sms.MESSAGE_TYPE_INBOX else Telephony.Sms.MESSAGE_TYPE_SENT)
        }
        val uri = if (incoming) Telephony.Sms.Inbox.CONTENT_URI else Telephony.Sms.Sent.CONTENT_URI
        try { c.contentResolver.insert(uri, v) } catch (_: Exception) {}
    }

    /** Conversation avec un numéro (comparaison sur les 9 derniers chiffres). */
    fun conversation(c: Context, number: String): List<Sms> {
        val key = Store.key(number)
        val out = mutableListOf<Sms>()
        try {
            c.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE),
                null, null, Telephony.Sms.DATE + " DESC"
            )?.use { cur ->
                var n = 0
                while (cur.moveToNext() && n < 2000) {
                    n++
                    if (Store.key(cur.getString(1)) != key) continue
                    out += Sms(cur.getLong(0), cur.getString(2) ?: "", cur.getLong(3),
                        cur.getInt(4) == Telephony.Sms.MESSAGE_TYPE_INBOX)
                    if (out.size >= 300) break
                }
            }
        } catch (_: Exception) {}
        return out.reversed()
    }

    fun unreadByKey(c: Context): Map<String, Int> {
        val map = mutableMapOf<String, Int>()
        PhotoLog.all(c).filter { it.incoming && it.status == "new" }.forEach { map[it.key] = (map[it.key] ?: 0) + 1 }
        try {
            c.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS),
                Telephony.Sms.READ + "=0", null, null
            )?.use { cur ->
                while (cur.moveToNext()) {
                    val k = Store.key(cur.getString(0))
                    map[k] = (map[k] ?: 0) + 1
                }
            }
        } catch (_: Exception) {}
        return map
    }

    fun markRead(c: Context, ids: List<Long>) {
        if (ids.isEmpty()) return
        val v = ContentValues().apply {
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
        }
        try {
            c.contentResolver.update(
                Telephony.Sms.CONTENT_URI, v,
                Telephony.Sms._ID + " IN (" + ids.joinToString(",") + ")", null
            )
        } catch (_: Exception) {}
    }

    /**
     * Envoi d'un SMS (uniquement vers un numéro autorisé).
     * visible = false : réponse automatique à une commande, absente de la conversation de l'enfant.
     */
    @Suppress("DEPRECATION")
    fun send(c: Context, number: String, body: String, visible: Boolean = true): Boolean {
        if (!Store.isAllowed(c, number) || body.isBlank()) return false
        return try {
            val sm: SmsManager = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(SmsManager::class.java)
            else SmsManager.getDefault()
            val parts = sm.divideMessage(body)
            if (parts.size > 1) sm.sendMultipartTextMessage(number, null, parts, null, null)
            else sm.sendTextMessage(number, null, body, null, null)
            if (visible) {
                insert(c, number, body, incoming = false)
                changed(c)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    fun alert(c: Context) {
        try { RingtoneManager.getRingtone(c, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play() } catch (_: Exception) {}
        try {
            val v = c.getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }
}

/** Réception des SMS : seuls ceux des contacts autorisés sont conservés. */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (msgs.isEmpty()) return
        val sender = msgs[0].originatingAddress ?: return
        val body = msgs.joinToString("") { it.messageBody ?: "" }
        if (!Store.isAllowed(context, sender)) {
            Store.logBlocked(context, "sms", sender, body)
            return
        }
        // Commande d'un parent (#position, #sonne) : traitée sans rien afficher à l'enfant
        if (try { SmsCommands.handle(context, sender, body) } catch (_: Exception) { false }) return
        SmsStore.insert(context, sender, body, incoming = true, sentAt = msgs[0].timestampMillis)
        SmsStore.alert(context)
        SmsStore.changed(context)
    }
}

/**
 * Commandes par SMS envoyées par les parents : le SMS réveille le téléphone même en veille profonde
 * et la réponse revient par SMS, sans internet ni appli côté parent. L'enfant ne voit pas ces échanges.
 *
 * Contacts SOS (ou tous les contacts si aucun n'est marqué SOS) :
 *   #position, #sonne, #etat, #diag, #aide
 * Contacts marqués SOS uniquement (ces commandes modifient le téléphone) :
 *   #urgent <message>, #ecole on|off|auto, #contact <nom> <numéro>
 */
object SmsCommands {
    private val POSITION = setOf("position", "pos", "loc", "localise", "localiser", "localisation", "ou")
    private val RING = setOf("sonne", "sonner", "sonnerie")
    private val STATE = setOf("etat", "statut", "status", "batterie")
    private val HELP = setOf("aide", "help", "commandes")
    private val DIAG = setOf("diag", "diagnostic", "reseau", "internet", "test")
    private val CALL = setOf("appel", "appelle", "video", "visio")
    private val ON = setOf("on", "oui", "active", "activer", "marche")
    private val OFF = setOf("off", "non", "stop", "fin", "suspend", "suspendre", "pause", "arret")
    private val AUTO = setOf("auto", "normal", "horaires")
    private val STRICT = setOf("urgent", "ecole", "contact", "appel")

    private const val HELP_TEXT = "Commandes Tel Enfant :\n#position\n#sonne\n#etat\n#diag (test internet)\n#appel (appel video)\n#urgent votre message\n" +
        "#ecole on / #ecole off\n#contact Nom 0612345678"

    class Command(val name: String, val arg: String)

    /** Sans accents ni majuscules, pour reconnaître « #École », « # Où ? »… */
    private fun plain(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").lowercase().trim()

    /** Commande contenue dans le SMS, ou null si c'est un message ordinaire. */
    fun parse(body: String): Command? {
        val text = java.text.Normalizer.normalize(body.trim(), java.text.Normalizer.Form.NFC)
        val m = Regex("^#\\s*(\\p{L}+)(.*)$", RegexOption.DOT_MATCHES_ALL).find(text) ?: return null
        val word = plain(m.groupValues[1])
        val arg = m.groupValues[2].trim().trimStart(':').trim()
        // Les commandes sans paramètre doivent être seules dans le SMS (« #position stp » reste un message)
        val bare = arg.all { it in "?!. " }
        return when {
            word in POSITION && bare -> Command("position", "")
            word in RING && bare -> Command("sonne", "")
            word in STATE && bare -> Command("etat", "")
            word in HELP && bare -> Command("aide", "")
            word in DIAG && bare -> Command("diag", "")
            word in CALL && bare -> Command("appel", "")
            word == "urgent" -> Command("urgent", arg)
            word == "ecole" -> Command("ecole", plain(arg).trim('?', '!', '.', ' '))
            word == "contact" -> Command("contact", arg)
            else -> null
        }
    }

    /** Renvoie true si le SMS était une commande (il n'est alors pas montré à l'enfant). */
    fun handle(c: Context, sender: String, body: String): Boolean {
        val cmd = parse(body) ?: return false
        val app = c.applicationContext
        val contact = Store.find(app, sender) ?: return false
        val allowed = if (cmd.name in STRICT) contact.sos
        else Sos.targets(app).any { Store.key(it.number) == Store.key(sender) }
        if (!allowed) return false
        Wake.hold(app, 30_000L)
        when (cmd.name) {
            "position" -> position(app, sender)
            "sonne" -> {
                Wake.hold(app, 40_000L)
                val ok = Ringer.ring(app, 30)
                reply(app, sender, if (ok) "Le telephone de ${name(app)} sonne pendant 30 secondes."
                else "Impossible de faire sonner le telephone de ${name(app)} (aucun son disponible).")
            }
            "etat" -> reply(app, sender, state(app))
            "diag" -> {
                Wake.hold(app, 60_000L)
                Thread {
                    val text = try { NetDiag.report(app) } catch (e: Exception) { "Diagnostic impossible : ${e.javaClass.simpleName}" }
                    SmsStore.send(app, sender, text, visible = false)
                }.start()
            }
            "aide" -> reply(app, sender, HELP_TEXT)
            "appel" -> { Wake.hold(app, 60_000L); VideoCallActivity.ring(app) }
            "urgent" -> urgent(app, contact, sender, cmd.arg)
            "ecole" -> school(app, sender, cmd.arg)
            "contact" -> addContact(app, contact, sender, cmd.arg)
        }
        return true
    }

    private fun name(c: Context) = Store.childName(c).ifBlank { "votre enfant" }

    private fun hour() = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE).format(java.util.Date())

    /** Réponse automatique, absente de la conversation de l'enfant. */
    private fun reply(app: Context, number: String, text: String) {
        Thread { SmsStore.send(app, number, text, visible = false) }.start()
    }

    // ---------- #etat ----------
    private fun network(app: Context): String = try {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> "aucun"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "donnees mobiles"
            else -> "oui"
        }
    } catch (_: Exception) { "inconnu" }

    private fun state(app: Context): String {
        val charging = app.getSystemService(android.os.BatteryManager::class.java)?.isCharging == true
        val mode = when (Rules.mode(app)) {
            Rules.Mode.SCHOOL -> "ecole"
            Rules.Mode.NIGHT -> "nuit"
            Rules.Mode.NORMAL -> "normal"
        }
        val version = try { Updater.currentVersion(app).toString() } catch (_: Exception) { "?" }
        return "Telephone de ${name(app)} a ${hour()}" +
            "\nBatterie : ${Locator.battery(app)} %" + (if (charging) " (en charge)" else "") +
            "\nMode : $mode" +
            "\nSon : " + (if (Sound.isVibrate(app)) "vibreur" else "sonnerie") +
            "\nInternet : ${network(app)}" +
            "\nSuivi de position : " + (if (Store.trackingEnabled(app)) "actif" else "coupe") +
            "\nVersion : $version"
    }

    // ---------- #urgent ----------
    private fun urgent(app: Context, contact: Contact, sender: String, text: String) {
        if (text.isBlank()) {
            reply(app, sender, "Ecrivez le message apres la commande, par exemple : #urgent Rentre tout de suite")
            return
        }
        // Le message reste aussi dans la conversation, pour le relire plus tard
        SmsStore.insert(app, sender, "🚨 $text", incoming = true)
        SmsStore.changed(app)
        Wake.hold(app, 60_000L)
        Handler(Looper.getMainLooper()).post {
            Ringer.ring(app, 30)
            try {
                app.startActivity(
                    Intent(app, UrgentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(UrgentActivity.EXTRA_NAME, contact.name)
                        .putExtra(UrgentActivity.EXTRA_NUMBER, sender)
                        .putExtra(UrgentActivity.EXTRA_TEXT, text)
                )
            } catch (_: Exception) {}
        }
        reply(app, sender, "Message urgent affiche en plein ecran sur le telephone de ${name(app)}. Vous serez prevenu quand il sera lu.")
    }

    // ---------- #ecole ----------
    private fun school(app: Context, sender: String, arg: String) {
        val value = when (arg) {
            in ON -> "on"
            in OFF -> "off"
            in AUTO -> ""
            else -> null
        }
        if (value == null) {
            val now = if (Rules.mode(app) == Rules.Mode.SCHOOL) "actif" else "inactif"
            reply(app, sender, "Mode ecole $now en ce moment. #ecole off le suspend jusqu'a ce soir, #ecole on l'active jusqu'a ce soir, #ecole auto revient aux horaires habituels.")
            return
        }
        Store.setSchoolOverride(app, value)
        try { Rules.enforce(app) } catch (_: Exception) {}
        SmsStore.changed(app) // rafraîchit l'accueil
        reply(app, sender, when (value) {
            "on" -> "Mode ecole active jusqu'a ce soir sur le telephone de ${name(app)} (#ecole auto pour annuler)."
            "off" -> "Mode ecole suspendu jusqu'a ce soir sur le telephone de ${name(app)} (#ecole auto pour annuler)."
            else -> "Mode ecole : retour aux horaires habituels."
        })
    }

    // ---------- #contact ----------
    private fun addContact(app: Context, by: Contact, sender: String, arg: String) {
        val m = Regex("^(.+?)[\\s:,;]+((?:\\+|0)[\\d .-]{8,})$").find(arg.trim())
        val newName = m?.groupValues?.get(1)?.trim()?.take(30) ?: ""
        val number = m?.groupValues?.get(2)?.filter { it.isDigit() || it == '+' } ?: ""
        if (newName.isEmpty() || Store.key(number).length < 9) {
            reply(app, sender, "Format attendu : #contact Nom 0612345678")
            return
        }
        Store.find(app, number)?.let {
            reply(app, sender, "Ce numero est deja enregistre : ${it.name}.")
            return
        }
        Store.saveContacts(app, Store.contacts(app) + Contact(newName, number))
        SmsStore.changed(app) // rafraîchit l'accueil
        // Tous les contacts SOS sont prévenus : un ajout ne peut pas passer inaperçu
        val text = "Contact ajoute sur le telephone de ${name(app)} : $newName $number (demande par SMS de ${by.name})."
        Thread {
            Store.contacts(app).filter { it.sos }.forEach { SmsStore.send(app, it.number, text, visible = false) }
            try { Remote.publishStatus(app) } catch (_: Exception) {}
        }.start()
    }

    // ---------- Position ----------
    /** Deux appels manqués d'un contact SOS en dix minutes : sa position lui est envoyée d'office. */
    fun onMissedCall(c: Context, number: String?) {
        val app = c.applicationContext
        if (!Store.alertsEnabled(app)) return
        val contact = Store.find(app, number) ?: return
        if (!contact.sos) return
        val now = System.currentTimeMillis()
        val k = Store.key(number)
        if (Store.missed(app).count { Store.key(it.first) == k && now - it.second < 10 * 60_000L } < 2) return
        if (!Store.autoPositionDue(app, k)) return
        position(app, contact.number, "Appels manques. ")
    }

    private fun position(app: Context, sender: String, prefix: String = "") {
        Wake.hold(app, 70_000L)
        TrackingService.sync(app)
        Handler(Looper.getMainLooper()).post {
            Locator.current(app, 40_000) { loc ->
                Thread {
                    val now = System.currentTimeMillis()
                    val text = buildString {
                        append(prefix).append("Position de ${name(app)}")
                        if (loc != null) {
                            val age = if (loc.time > 0) (now - loc.time) / 60_000 else 0
                            if (age >= 3) append(" (derniere connue, il y a $age min)")
                            append(" : ").append(Locator.mapsLink(loc))
                            append(" (precision ${loc.accuracy.toInt()} m)")
                            Locator.address(app, loc)?.let { append("\nAdresse : ").append(it) }
                        } else {
                            append(" introuvable (GPS indisponible).")
                        }
                        append("\nBatterie : ${Locator.battery(app)} %")
                        append("\nHeure : ").append(hour())
                    }
                    SmsStore.send(app, sender, text, visible = false)
                    try { Tracker.publish(app, loc, sos = false) } catch (_: Exception) {}
                }.start()
            }
        }
    }
}

/** « Répondre par message » depuis un appel entrant : limité aux contacts autorisés. */
class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val number = intent?.data?.schemeSpecificPart
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
        if (number != null && text != null) SmsStore.send(this, number, text)
        stopSelf(startId)
        return START_NOT_STICKY
    }
}


/** Diagnostic de la connexion internet (réponse au SMS #diag), sans accents pour tenir dans les SMS. */
object NetDiag {
    private fun yn(b: Boolean?) = when (b) { true -> "oui"; false -> "NON"; null -> "?" }

    private fun netType(t: Int) = when (t) {
        android.telephony.TelephonyManager.NETWORK_TYPE_NR -> "5G"
        android.telephony.TelephonyManager.NETWORK_TYPE_LTE -> "4G"
        android.telephony.TelephonyManager.NETWORK_TYPE_HSPAP, android.telephony.TelephonyManager.NETWORK_TYPE_HSPA,
        android.telephony.TelephonyManager.NETWORK_TYPE_HSDPA, android.telephony.TelephonyManager.NETWORK_TYPE_HSUPA,
        android.telephony.TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
        android.telephony.TelephonyManager.NETWORK_TYPE_EDGE, android.telephony.TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
        android.telephony.TelephonyManager.NETWORK_TYPE_UNKNOWN -> "aucun"
        else -> "type $t"
    }

    /** Essai réel : résolution DNS puis requête HTTPS, sur un réseau donné. */
    private fun probe(net: android.net.Network?, host: String, url: String): String {
        val t0 = System.currentTimeMillis()
        try {
            if (net != null) net.getAllByName(host) else java.net.InetAddress.getAllByName(host)
        } catch (e: Exception) { return "DNS echoue" }
        return try {
            val u = java.net.URL(url)
            val conn = (if (net != null) net.openConnection(u) else u.openConnection()) as java.net.HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = false
            val rc = conn.responseCode
            conn.disconnect()
            "OK (HTTP $rc, ${System.currentTimeMillis() - t0} ms)"
        } catch (e: java.net.SocketTimeoutException) { "delai depasse"
        } catch (e: Exception) { e.javaClass.simpleName }
    }

    fun report(c: android.content.Context): String {
        val cm = c.getSystemService(android.net.ConnectivityManager::class.java)
        val tm = c.getSystemService(android.telephony.TelephonyManager::class.java)
        val sb = StringBuilder("Diagnostic internet ${Alerts.name(c)}")

        // Ligne mobile
        sb.append("\nOperateur : ").append(try { tm.networkOperatorName.ifBlank { "aucun" } } catch (_: Exception) { "?" })
        sb.append(" (SIM ").append(try { tm.simOperatorName.ifBlank { "?" } } catch (_: Exception) { "?" }).append(")")
        sb.append("\nReseau : ").append(try { netType(tm.dataNetworkType) } catch (_: Exception) { "?" })
        sb.append(", signal ").append(try { "${tm.signalStrength?.level ?: "?"}/4" } catch (_: Exception) { "?" })
        sb.append("\nItinerance : ").append(try { yn(tm.isNetworkRoaming) } catch (_: Exception) { "?" })
        sb.append("\nDonnees mobiles activees : ").append(try { yn(tm.isDataEnabled) } catch (_: Exception) { "?" })
        sb.append("\nEtat donnees : ").append(try {
            when (tm.dataState) {
                android.telephony.TelephonyManager.DATA_CONNECTED -> "connecte"
                android.telephony.TelephonyManager.DATA_CONNECTING -> "connexion en cours"
                android.telephony.TelephonyManager.DATA_SUSPENDED -> "SUSPENDU"
                else -> "DECONNECTE"
            }
        } catch (_: Exception) { "?" })
        sb.append("\nEconomiseur de donnees : ").append(try {
            when (cm.restrictBackgroundStatus) {
                android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "ACTIF (appli bridee)"
                android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "actif (appli autorisee)"
                else -> "non"
            }
        } catch (_: Exception) { "?" })

        // Réseaux vus par Android
        var cell: android.net.Network? = null
        var wifi: android.net.Network? = null
        @Suppress("DEPRECATION")
        val nets = try { cm.allNetworks.toList() } catch (_: Exception) { emptyList() }
        nets.forEach { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@forEach
            val kind = when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> { cell = n; "4G/mobile" }
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> { wifi = n; "Wi-Fi" }
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                else -> "autre"
            }
            val internet = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val valid = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val dns = try { cm.getLinkProperties(n)?.let { lp ->
                (if (lp.isPrivateDnsActive) "DNS prive ${lp.privateDnsServerName ?: "auto"}" else "DNS ${lp.dnsServers.size}")
            } } catch (_: Exception) { null }
            sb.append("\n$kind : internet ${yn(internet)}, valide ${yn(valid)}").append(dns?.let { ", $it" } ?: "")
        }
        if (nets.isEmpty()) sb.append("\nAucun reseau internet vu par le telephone")
        val active = try { cm.getNetworkCapabilities(cm.activeNetwork) } catch (_: Exception) { null }
        sb.append("\nReseau utilise : ").append(when {
            active == null -> "AUCUN"
            active.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            active.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "4G/mobile"
            else -> "autre"
        })

        // Essais réels, sur la 4G en priorité
        val target = cell ?: wifi
        val via = if (cell != null) "4G" else if (wifi != null) "Wi-Fi" else "defaut"
        sb.append("\nTest Google ($via) : ").append(probe(target, "www.google.com", "https://www.google.com/generate_204"))
        sb.append("\nTest relais n8n ($via) : ").append(probe(target, "n8n.stellaris-gestion.com", "https://n8n.stellaris-gestion.com/webhook/telenfant/poll"))
        sb.append("\nTest mises a jour ($via) : ").append(probe(target, "github.com", "https://github.com"))
        return sb.toString()
    }
}
