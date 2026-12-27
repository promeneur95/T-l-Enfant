package fr.promeneur.telenfant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.location.Location
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Zone(val name: String, val lat: Double, val lon: Double, val radius: Int)

/** Côté parent : zones (maison, école…) et mémoire des alertes déjà signalées. */
object ParentStore {
    private fun p(c: Context) = c.applicationContext.getSharedPreferences("parent", Context.MODE_PRIVATE)

    fun zones(c: Context): List<Zone> = Zones.parse(try { JSONArray(p(c).getString("zones", "[]")) } catch (e: Exception) { null })

    /**
     * Transmet les zones au téléphone de l'enfant, qui prévient alors par SMS à chaque arrivée et départ.
     * Renvoyées tant que l'enfant n'a pas confirmé les avoir reçues (au plus toutes les 10 minutes).
     */
    fun syncZones(c: Context) {
        val code = Store.parentCode(c)
        if (code.isBlank()) return
        val hash = Zones.hash(zones(c))
        val childHash = lastStatus(c)?.optString("zh", "") ?: ""
        if (childHash == hash) return
        val now = System.currentTimeMillis()
        val sent = get(c, "zones_sent") == hash
        if (sent && (childHash.isEmpty() || now - getLong(c, "zones_sent_t") < 10 * 60_000L)) return
        put(c, "zones_sent", hash)
        putLong(c, "zones_sent_t", now)
        val app = c.applicationContext
        val json = zonesJson(app)
        Thread {
            val ok = try { Remote.send(code, JSONObject().put("cmd", "zones").put("zones", json)) } catch (e: Exception) { false }
            if (!ok) put(app, "zones_sent", "")
        }.start()
    }

    fun saveZones(c: Context, list: List<Zone>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("n", it.name).put("lat", it.lat).put("lon", it.lon).put("r", it.radius)) }
        p(c).edit().putString("zones", a.toString()).apply()
    }

    fun zonesJson(c: Context): JSONArray {
        val a = JSONArray()
        zones(c).forEach { a.put(JSONObject().put("n", it.name).put("lat", it.lat).put("lon", it.lon).put("r", it.radius)) }
        return a
    }

    fun get(c: Context, k: String) = p(c).getString(k, "") ?: ""
    fun put(c: Context, k: String, v: String) = p(c).edit().putString(k, v).apply()
    fun getLong(c: Context, k: String) = p(c).getLong(k, 0L)
    fun putLong(c: Context, k: String, v: Long) = p(c).edit().putLong(k, v).apply()

    /** Dernier état reçu du téléphone de l'enfant (contacts, applis, journal). */
    fun lastStatus(c: Context): JSONObject? = try {
        get(c, "status").takeIf { it.isNotEmpty() }?.let { JSONObject(it) }
    } catch (e: Exception) { null }
}

/** Vérification périodique en arrière-plan (toutes les 15 min) sur le téléphone parent. */
class ParentJob : JobService() {
    companion object {
        private const val JOB_ID = 4242

        fun schedule(c: Context) {
            val js = c.getSystemService(JobScheduler::class.java) ?: return
            if (js.allPendingJobs.any { it.id == JOB_ID }) return
            js.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(c, ParentJob::class.java))
                    .setPeriodic(15 * 60_000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build()
            )
        }

        fun notify(c: Context, id: Int, title: String, text: String, urgent: Boolean) {
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel("alertes", "Alertes Tél Enfant", NotificationManager.IMPORTANCE_HIGH))
            nm.createNotificationChannel(NotificationChannel("infos", "Infos Tél Enfant", NotificationManager.IMPORTANCE_DEFAULT))
            val pi = PendingIntent.getActivity(c, 0, Intent(c, ParentActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(c, if (urgent) "alertes" else "infos")
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setSmallIcon(if (urgent) android.R.drawable.stat_sys_warning else android.R.drawable.ic_menu_mylocation)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            try { nm.notify(id, n) } catch (_: Exception) {}
        }

        /** Analyse les derniers messages et prévient le parent si besoin. */
        fun check(c: Context, points: List<JSONObject>) {
            if (points.isEmpty()) return
            points.filter { it.optString("type") == "status" }.maxByOrNull { it.optLong("t") }?.let {
                if (it.optLong("t") > (ParentStore.lastStatus(c)?.optLong("t") ?: 0)) ParentStore.put(c, "status", it.toString())
            }
            val latest = points.maxByOrNull { it.optLong("t") } ?: return
            val name = latest.optString("name").ifBlank { "Votre enfant" }
            val fmt = SimpleDateFormat("HH:mm", Locale.FRANCE)

            // SOS
            points.filter { it.optBoolean("sos") }.maxByOrNull { it.optLong("t") }?.let { sos ->
                if (sos.optLong("t") > ParentStore.getLong(c, "sos_t")) {
                    ParentStore.putLong(c, "sos_t", sos.optLong("t"))
                    notify(c, 1, "🆘 SOS de $name", "Alerte déclenchée à ${fmt.format(Date(sos.optLong("t")))}. Ouvrez la carte pour voir sa position.", true)
                }
            }

            // Zones
            points.filter { it.has("lat") }.maxByOrNull { it.optLong("t") }?.let { pos ->
                val before = ParentStore.get(c, "zone")
                // Zone vérifiée par le téléphone de l'enfant ; sinon (ancienne version) calcul prudent ici
                val stale = pos.optLong("t") - pos.optLong("lt", pos.optLong("t")) > 5 * 60_000L
                val here = when {
                    pos.has("z") -> pos.optString("z")
                    stale -> before
                    else -> ZoneLogic.decide(before, ParentStore.zones(c).map { z ->
                        val d = FloatArray(1)
                        Location.distanceBetween(pos.optDouble("lat"), pos.optDouble("lon"), z.lat, z.lon, d)
                        ZoneLogic.Near(z.name, d[0], z.radius)
                    }, pos.optDouble("acc", 0.0).toFloat()) ?: before
                }
                if (here != before && pos.optLong("t") > ParentStore.getLong(c, "zone_t")) {
                    ParentStore.put(c, "zone", here)
                    ParentStore.putLong(c, "zone_t", pos.optLong("t"))
                    val time = fmt.format(Date(pos.optLong("lt", pos.optLong("t"))))
                    if (here.isNotEmpty()) notify(c, 2, "📍 $name est arrivé·e : $here", "À $time.", false)
                    else if (before.isNotEmpty()) notify(c, 2, "🚶 $name a quitté : $before", "À $time.", false)
                }
            }

            // Batterie faible
            val bat = latest.optInt("bat", 100)
            if (bat in 0..15 && ParentStore.get(c, "bat_alert") != "1") {
                ParentStore.put(c, "bat_alert", "1")
                notify(c, 3, "🪫 Batterie faible ($bat %)", "Le téléphone de $name va bientôt s'éteindre.", false)
            } else if (bat >= 30) ParentStore.put(c, "bat_alert", "")

            // Sans nouvelles depuis 2 h
            val age = System.currentTimeMillis() - latest.optLong("t")
            if (age > 2 * 3600_000L && ParentStore.getLong(c, "silence_t") != latest.optLong("t")) {
                ParentStore.putLong(c, "silence_t", latest.optLong("t"))
                notify(c, 4, "❓ Pas de nouvelles de $name",
                    "Aucune position depuis ${fmt.format(Date(latest.optLong("t")))}. Téléphone éteint, sans réseau ou données coupées ?", true)
            }
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val code = Store.parentCode(this)
        if (code.isBlank()) return false
        Thread {
            try { check(applicationContext, Tracker.poll(code, "12h")) } catch (_: Exception) {}
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?) = true
}
