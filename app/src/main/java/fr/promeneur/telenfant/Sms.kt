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
 * Commandes par SMS, réservées aux contacts SOS (les parents) : le SMS réveille le téléphone
 * même en veille profonde et la réponse revient par SMS, sans internet ni appli côté parent.
 *   #position : répond avec la position, l'adresse et la batterie
 *   #sonne    : fait sonner fort le téléphone pendant 30 secondes
 */
object SmsCommands {
    private val POSITION = setOf("position", "pos", "loc", "localise", "localiser", "localisation", "ou")
    private val RING = setOf("sonne", "sonner", "sonnerie")

    /** Mot de commande si le SMS n'est rien d'autre qu'une commande (« #position », « # Position ? »…). */
    fun parse(body: String): String? {
        val plain = java.text.Normalizer.normalize(body, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").lowercase().trim()
        val word = Regex("^#\\s*([a-z]+)\\s*[?!.]*$").find(plain)?.groupValues?.get(1) ?: return null
        return when (word) {
            in POSITION -> "position"
            in RING -> "sonne"
            else -> null
        }
    }

    /** Renvoie true si le SMS était une commande (il n'est alors pas montré à l'enfant). */
    fun handle(c: Context, sender: String, body: String): Boolean {
        val cmd = parse(body) ?: return false
        val app = c.applicationContext
        // Mêmes destinataires que le SOS : contacts marqués SOS, ou tous si aucun ne l'est
        if (Sos.targets(app).none { Store.key(it.number) == Store.key(sender) }) return false
        when (cmd) {
            "position" -> position(app, sender)
            "sonne" -> {
                Wake.hold(app, 40_000L)
                Handler(Looper.getMainLooper()).post { Ringer.ring(app, 30) }
                Thread { SmsStore.send(app, sender, "Le telephone de ${name(app)} sonne pendant 30 secondes.", visible = false) }.start()
            }
        }
        return true
    }

    private fun name(c: Context) = Store.childName(c).ifBlank { "votre enfant" }

    private fun position(app: Context, sender: String) {
        Wake.hold(app, 70_000L)
        TrackingService.sync(app)
        Handler(Looper.getMainLooper()).post {
            Locator.current(app, 40_000) { loc ->
                Thread {
                    val now = System.currentTimeMillis()
                    val text = buildString {
                        append("Position de ${name(app)}")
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
                        append("\nHeure : ").append(java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE).format(java.util.Date(now)))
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
