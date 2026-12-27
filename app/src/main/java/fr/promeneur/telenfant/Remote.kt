package fr.promeneur.telenfant

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Pilotage à distance : le téléphone parent envoie des commandes chiffrées
 * sur un second canal ; le téléphone de l'enfant les lit chaque minute.
 */
object Remote {
    fun cmdTopic(code: String) = Tracker.topic(code) + "c"

    // ---------- Côté parent ----------
    fun send(code: String, cmd: JSONObject): Boolean {
        val id = (1..12).map { "abcdefghijklmnopqrstuvwxyz0123456789"[SecureRandom().nextInt(36)] }.joinToString("")
        cmd.put("id", id).put("t", System.currentTimeMillis())
        return Tracker.post(code, cmdTopic(code), cmd)
    }

    // ---------- Côté enfant ----------
    fun pollCommands(c: Context) {
        val code = Store.trackingCode(c)
        val since = Store.lastCommandId(c).ifEmpty { "1h" }
        val events = try { Tracker.pollEvents(code, cmdTopic(code), since) } catch (e: Exception) { return }
        var changed = false
        var statusAsked = false
        events.forEach { (msgId, cmd) ->
            if (msgId.isNotEmpty()) Store.setLastCommandId(c, msgId)
            // Une commande ancienne est ignorée, sauf la liste des zones (simple mise à niveau, sans effet immédiat)
            if (cmd.optString("cmd") != "zones" && System.currentTimeMillis() - cmd.optLong("t") > 2 * 3600_000L) return@forEach
            if (Store.commandSeen(c, cmd.optString("id"))) return@forEach
            when (cmd.optString("cmd")) {
                "ring" -> {
                    Wake.hold(c, 40_000L)
                    Handler(Looper.getMainLooper()).post {
                        val ok = Ringer.ring(c, 30)
                        // Le parent voit si la sonnerie a réellement démarré
                        Store.setLastAction(c, (if (ok) "🔔 Sonnerie lancée à " else "⚠️ Sonnerie impossible à ") + hour())
                        Thread { try { publishStatus(c) } catch (_: Exception) {} }.start()
                    }
                }
                "locate" -> {
                    Wake.hold(c, 50_000L)
                    Store.setLastAction(c, "📍 Localisation demandée à " + hour())
                    statusAsked = true
                    Locator.current(c, 30_000) { loc -> Thread { Tracker.publish(c, loc, sos = false) }.start() }
                }
                "call" -> {
                    Wake.hold(c, 60_000L)
                    Store.setLastAction(c, "📹 Appel vidéo reçu à " + hour())
                    Handler(Looper.getMainLooper()).post { VideoCallActivity.ring(c) }
                }
                "status" -> statusAsked = true
                "contact_add" -> {
                    val number = cmd.optString("number")
                    if (Store.key(number).length >= 9 && Store.find(c, number) == null) {
                        Store.saveContacts(c, Store.contacts(c) + Contact(
                            cmd.optString("name").ifBlank { number }, number,
                            cmd.optString("emoji").ifBlank { "🙂" }, cmd.optBoolean("sos")
                        ))
                        changed = true
                    }
                }
                "contact_del" -> {
                    val k = Store.key(cmd.optString("number"))
                    Store.saveContacts(c, Store.contacts(c).filter { Store.key(it.number) != k })
                    changed = true
                }
                "contact_sos" -> {
                    val k = Store.key(cmd.optString("number"))
                    Store.saveContacts(c, Store.contacts(c).map { if (Store.key(it.number) == k) it.copy(sos = cmd.optBoolean("sos")) else it })
                    changed = true
                }
                "app" -> {
                    val pkg = cmd.optString("pkg")
                    val set = Store.allowedApps(c).toMutableSet()
                    if (cmd.optBoolean("allow")) set += pkg else set -= pkg
                    Store.setAllowedApps(c, set)
                    Policy.apply(c)
                    changed = true
                }
                "limit" -> {
                    Store.setLimit(c, cmd.optString("pkg"), cmd.optInt("minutes"))
                    changed = true
                }
                "camera" -> { Store.setCameraEnabled(c, cmd.optBoolean("on")); changed = true }
                "zones" -> {
                    val list = Zones.parse(cmd.optJSONArray("zones"))
                    if (Zones.hash(list) != Zones.hash(Store.zones(c))) {
                        Store.setZones(c, (cmd.optJSONArray("zones") ?: JSONArray()).toString())
                    }
                    changed = true
                }
                "ringtone" -> {
                    try {
                        val bytes = Tracker.downloadFile(code, cmd.optString("url"))
                        val choice = Ringtones.addCustom(c, cmd.optString("name").ifBlank { "Sonnerie des parents" }, bytes)
                        if (cmd.optBoolean("set")) Ringtones.set(c, choice)
                        changed = true
                    } catch (_: Exception) {}
                }
                else -> {}
            }
        }
        if (changed) {
            Rules.enforce(c)
            SmsStore.changed(c) // rafraîchit l'accueil
        }
        if (changed || statusAsked) publishStatus(c)
    }

    private fun hour() = java.text.SimpleDateFormat("HH:mm", java.util.Locale.FRANCE).format(java.util.Date())

    /** Envoie l'état complet du téléphone (contacts, applis, journal…). */
    fun publishStatus(c: Context) {
        if (!Store.trackingEnabled(c)) return
        val pm = c.packageManager
        val allowed = Store.allowedApps(c)
        val limits = Store.limits(c)
        val usage = Store.usage(c)
        val hidden = setOf(c.packageName, AdminActivity.PLAY_STORE, "com.android.settings") + Policy.mediaPackages(c)
        val apps = JSONArray()
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }.distinct().filter { it !in hidden }
            .forEach { pkg ->
                val label = try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
                apps.put(JSONObject().put("p", pkg).put("l", label).put("a", pkg in allowed)
                    .put("m", limits[pkg] ?: 0).put("u", (usage[pkg] ?: 0L) / 60))
            }
        val contacts = JSONArray()
        Store.contacts(c).forEach {
            contacts.put(JSONObject().put("n", it.name).put("num", it.number).put("e", it.emoji).put("s", it.sos))
        }
        val journal = JSONArray()
        val j = Store.journal(c)
        for (i in maxOf(0, j.length() - 20) until j.length()) journal.put(j.get(i))
        val json = JSONObject()
            .put("type", "status")
            .put("name", Store.childName(c))
            .put("t", System.currentTimeMillis())
            .put("bat", Locator.battery(c))
            .put("ver", Updater.currentVersion(c))
            .put("mode", Rules.mode(c).name)
            .put("cam", Store.cameraEnabled(c))
            .put("rt", Ringtones.currentTitle(c))
            .put("zh", Zones.hash(Store.zones(c)))
            .put("act", Store.lastAction(c))
            .put("contacts", contacts)
            .put("apps", apps)
            .put("journal", journal)
        val code = Store.trackingCode(c)
        Tracker.post(code, Tracker.topic(code), json)
    }
}

/** Sonnerie forte pour retrouver le téléphone (même en mode vibreur). */
object Ringer {
    private var player: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private val handler = Handler(Looper.getMainLooper())

    private fun firstOf(c: Context, type: Int): String? = try {
        val rm = RingtoneManager(c).apply { setType(type) }
        val cur = rm.cursor
        if (cur.moveToFirst()) rm.getRingtoneUri(cur.position)?.toString() else null
    } catch (_: Exception) { null }

    private fun actual(c: Context, type: Int): String? =
        try { RingtoneManager.getActualDefaultRingtoneUri(c, type)?.toString() } catch (_: Exception) { null }

    /** Renvoie true si un son a bien démarré. À appeler sur le fil principal. */
    fun ring(c: Context, seconds: Int): Boolean {
        stop()
        try {
            val am = c.getSystemService(AudioManager::class.java)
            am?.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (_: Exception) {}
        // Sur certains téléphones (Samsung), aucune alarme par défaut n'est définie :
        // on essaie plusieurs sons, puis un bip généré qui ne dépend d'aucun fichier.
        val sources = listOf(
            actual(c, RingtoneManager.TYPE_ALARM),
            Ringtones.current(c),
            actual(c, RingtoneManager.TYPE_RINGTONE),
            firstOf(c, RingtoneManager.TYPE_ALARM),
            firstOf(c, RingtoneManager.TYPE_RINGTONE),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)?.toString(),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)?.toString(),
        ).filterNotNull().filter { it.isNotBlank() }.distinct()
        var started = false
        for (src in sources) {
            try {
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    Ringtones.prepare(c, this, src)
                    isLooping = true
                    prepare()
                    start()
                }
                started = true
                break
            } catch (_: Exception) {
                try { player?.release() } catch (_: Exception) {}
                player = null
            }
        }
        if (!started) {
            try {
                tone = ToneGenerator(AudioManager.STREAM_ALARM, 100).also {
                    started = it.startTone(ToneGenerator.TONE_SUP_RINGTONE, seconds * 1000)
                }
            } catch (_: Exception) {}
        }
        Hold.vibrate(c, 1500)
        handler.postDelayed({ stop() }, seconds * 1000L)
        return started
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        try { tone?.stopTone(); tone?.release() } catch (_: Exception) {}
        tone = null
    }
}
