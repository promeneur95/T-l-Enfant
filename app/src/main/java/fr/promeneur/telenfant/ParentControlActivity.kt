package fr.promeneur.telenfant

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Téléphone parent : pilotage à distance du téléphone de l'enfant. */
class ParentControlActivity : Activity() {

    private lateinit var body: LinearLayout
    private lateinit var head: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var waitingSince = 0L
    private var renderedT = -1L

    private val poller = object : Runnable {
        override fun run() {
            fetch()
            handler.postDelayed(this, if (System.currentTimeMillis() - waitingSince < 3 * 60_000L) 15_000L else 60_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.vertical(this, 0).apply { setBackgroundColor(Ui.BG) }
        val top = Ui.vertical(this, 12).apply { setBackgroundColor(0xFF6A1B9A.toInt()) }
        top.addView(Ui.text(this, "🎛️ Pilotage à distance", 22f, Color.WHITE, true))
        head = Ui.text(this, "", 14f, Color.WHITE)
        top.addView(head)
        root.addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        body = Ui.vertical(this, 16)
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        render()
        send(JSONObject().put("cmd", "status"), quiet = true)
    }

    override fun onResume() {
        super.onResume()
        handler.post(poller)
    }

    override fun onPause() {
        handler.removeCallbacks(poller)
        super.onPause()
    }

    private fun code() = Store.parentCode(this)

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    /** Envoie une commande ; le téléphone de l'enfant l'applique dans la minute. */
    private fun send(cmd: JSONObject, quiet: Boolean = false) {
        if (code().isBlank()) { toast("Code de suivi manquant"); return }
        waitingSince = System.currentTimeMillis()
        Thread {
            val ok = Remote.send(code(), cmd)
            runOnUiThread {
                if (!quiet) toast(if (ok) "✅ Envoyé : appliqué sous une minute environ" else "❌ Envoi impossible : ${Tracker.lastError.ifBlank { "connexion ?" }}")
                head.text = head.text.toString().substringBefore("\n⏳") + if (ok) "\n⏳ Mise à jour demandée au téléphone…" else ""
            }
        }.start()
    }

    private fun fetch() {
        if (code().isBlank()) return
        Thread {
            val points = try { Tracker.poll(code(), "12h") } catch (e: Exception) { null }
            runOnUiThread {
                if (points != null) try { ParentJob.check(this, points) } catch (_: Exception) {}
                // On ne reconstruit l'écran que si un nouvel état est arrivé (évite d'effacer une saisie)
                val t = ParentStore.lastStatus(this)?.optLong("t") ?: 0L
                if (t != renderedT) render()
            }
        }.start()
    }

    private var pendingSms: String? = null

    /** Envoie une commande par SMS au téléphone de l'enfant (immédiat, même en veille ou sans internet). */
    private fun smsCommand(text: String) {
        val number = ParentStore.get(this, "child_number")
        if (number.isBlank()) {
            val field = EditText(this).apply {
                hint = "Numéro du téléphone de l'enfant"
                inputType = InputType.TYPE_CLASS_PHONE
                textSize = 18f
            }
            AlertDialog.Builder(this).setTitle("Numéro du téléphone de l'enfant")
                .setMessage("Il sert à envoyer les commandes par SMS. Il ne sera demandé qu'une fois.")
                .setView(Ui.vertical(this, 16).apply { addView(field) })
                .setPositiveButton("OK") { _, _ ->
                    val n = field.text.toString().trim()
                    if (n.filter { it.isDigit() }.length < 9) toast("Numéro incomplet")
                    else { ParentStore.put(this, "child_number", n); smsCommand(text) }
                }
                .setNegativeButton("Annuler", null).show()
            return
        }
        if (checkSelfPermission(android.Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingSms = text
            requestPermissions(arrayOf(android.Manifest.permission.SEND_SMS), 42)
            return
        }
        try {
            @Suppress("DEPRECATION")
            val sm = if (android.os.Build.VERSION.SDK_INT >= 31) getSystemService(android.telephony.SmsManager::class.java)
            else android.telephony.SmsManager.getDefault()
            sm.sendTextMessage(number, null, text, null, null)
            toast("✅ SMS « $text » envoyé au $number : réponse par SMS dans un instant")
        } catch (e: Exception) {
            toast("❌ SMS impossible : ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 43) {
            if (grantResults.isNotEmpty() && grantResults.all { it == android.content.pm.PackageManager.PERMISSION_GRANTED }) startVideoCall()
            else toast("Caméra, micro et SMS sont nécessaires pour l'appel vidéo")
            return
        }
        if (requestCode != 42) return
        val text = pendingSms ?: return
        pendingSms = null
        if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) smsCommand(text)
        else toast("Autorisation SMS refusée : utilisez le 📖 Mémo des commandes par SMS")
    }

    /** Lance un appel vidéo vers le téléphone de l'enfant (plein écran et sonnerie de son côté, jamais discret). */
    private fun startVideoCall() {
        val need = listOf(
            android.Manifest.permission.CAMERA,
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.SEND_SMS,
        ).filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), 43); return }
        Thread { try { Remote.send(code(), JSONObject().put("cmd", "call")) } catch (_: Exception) {} }.start()
        try {
            startActivity(Intent(this, VideoCallActivity::class.java).putExtra(VideoCallActivity.EXTRA_MODE, VideoCallActivity.MODE_CALLER))
        } catch (_: Exception) { toast("Appel impossible") }
    }

    /** Mémo des commandes par SMS : un appui prépare le SMS dans la messagerie du parent. */
    private fun smsMemo() {
        val box = Ui.vertical(this, 16)
        box.addView(Ui.text(this, "À envoyer par SMS au téléphone de l'enfant. Il répond par SMS, même en veille ou sans internet, et l'enfant ne voit rien. Touchez une commande pour préparer le SMS.", 14f, Ui.GREY))
        val number = EditText(this).apply {
            hint = "Numéro du téléphone de l'enfant (facultatif)"
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 16f
            setText(ParentStore.get(this@ParentControlActivity, "child_number"))
        }
        box.addView(number, full())

        fun compose(text: String) {
            val n = number.text.toString().trim()
            ParentStore.put(this, "child_number", n)
            try {
                startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(n))).putExtra("sms_body", text))
            } catch (_: Exception) {
                toast("Aucune messagerie trouvée : envoyez « ${text.trim()} » par SMS.")
            }
        }
        fun group(title: String) = box.addView(Ui.text(this, title, 15f, Ui.TEXT, true).apply {
            setPadding(0, Ui.dp(context, 14), 0, 0)
        })
        fun command(sms: String, what: String, color: Int) {
            box.addView(Ui.button(this, sms.trim() + "\n" + what, color, 14f) { compose(sms) }.apply {
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            }, full())
        }

        group("Depuis un contact SOS (ou tout contact si aucun n'est coché SOS)")
        command("#position", "Position, adresse et batterie", Ui.BLUE)
        command("#sonne", "Sonnerie forte pendant 30 secondes", Ui.BLUE)
        command("#diag", "Test de la connexion internet (4G, Wi-Fi, opérateur…)", Ui.BLUE)
        command("#etat", "Batterie, mode, internet, version", Ui.BLUE)
        command("#aide", "Rappel des commandes", Ui.BLUE)

        group("Depuis un contact coché SOS uniquement")
        command("#appel", "Appel vidéo : plein écran et sonnerie chez l'enfant", 0xFF6A1B9A.toInt())
        command("#urgent ", "+ votre message : plein écran avec sonnerie, SMS quand il est lu", 0xFF6A1B9A.toInt())
        command("#ecole off", "Suspend le mode école jusqu'au soir", 0xFF6A1B9A.toInt())
        command("#ecole on", "Active le mode école jusqu'au soir", 0xFF6A1B9A.toInt())
        command("#ecole auto", "Retour aux horaires habituels", 0xFF6A1B9A.toInt())
        command("#contact ", "+ Nom 0612345678 : ajoute un contact", 0xFF6A1B9A.toInt())

        group("SMS envoyés automatiquement aux contacts cochés SOS")
        box.addView(Ui.text(this, "• Position après 2 appels manqués de votre part en 10 minutes\n• Arrivée ou départ d'une zone (partage de position activé)\n• Batterie faible, extinction du téléphone", 14f, Ui.TEXT))

        AlertDialog.Builder(this)
            .setTitle("📖 Commandes par SMS")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Fermer") { _, _ -> ParentStore.put(this, "child_number", number.text.toString().trim()) }
            .show()
    }

    private fun section(title: String) {
        body.addView(Ui.space(this, 16))
        body.addView(Ui.text(this, title, 19f, Ui.TEXT, true))
    }

    private fun full() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = Ui.dp(this@ParentControlActivity, 6) }

    private fun render() {
        body.removeAllViews()
        val st = ParentStore.lastStatus(this)
        renderedT = st?.optLong("t") ?: 0L
        val fmt = SimpleDateFormat("EEE d MMM HH:mm", Locale.FRANCE)
        head.text = if (st == null) "En attente du téléphone de l'enfant (le suivi doit y être activé)…"
        else "${st.optString("name").ifBlank { "Enfant" }} · état du ${fmt.format(Date(st.optLong("t")))} · 🔋 ${st.optInt("bat")} % · v${st.optLong("ver")}" +
            when (st.optString("mode")) { "SCHOOL" -> " · 🏫 école"; "NIGHT" -> " · 🌙 nuit"; else -> "" } +
            // Compte rendu de la dernière commande exécutée par le téléphone de l'enfant
            st.optString("act").let { if (it.isBlank()) "" else "\n$it" }

        // Actions immédiates
        val row = Ui.horizontal(this)
        row.addView(Ui.button(this, "🔔 Faire sonner", Ui.RED, 16f) {
            AlertDialog.Builder(this).setMessage("Faire sonner fort le téléphone pendant 30 secondes (même en vibreur) ?")
                .setPositiveButton("Sonner") { _, _ -> smsCommand("#sonne") }
                .setNegativeButton("Annuler", null).show()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = Ui.dp(this@ParentControlActivity, 4) })
        row.addView(Ui.button(this, "📍 Localiser", Ui.BLUE, 16f) { smsCommand("#position") },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = Ui.dp(this@ParentControlActivity, 4) })
        body.addView(row)
        body.addView(Ui.button(this, "📹 Appel vidéo", 0xFF6A1B9A.toInt(), 16f) { startVideoCall() }, full())
        body.addView(Ui.button(this, "📖 Mémo des commandes par SMS", 0xFF00695C.toInt(), 16f) { smsMemo() }, full())
        body.addView(Ui.text(this, "Ces deux boutons envoient un SMS au téléphone de l'enfant (effet immédiat, même en veille). La réponse arrive par SMS.", 13f, Ui.GREY), full())
        body.addView(Ui.button(this, "🔄 Rafraîchir l'état du téléphone", Ui.GREY, 15f) {
            send(JSONObject().put("cmd", "status"))
        }, full())
        body.addView(Ui.button(this, "⬇️ Mettre à jour cette appli (téléphone parent)", Ui.GREY, 15f) {
            toast("Vérification…")
            Updater.check(this, silent = false) { toast(it) }
        }, full())

        if (st == null) return

        // Contacts
        section("📒 Contacts")
        val contacts = st.optJSONArray("contacts")
        for (i in 0 until (contacts?.length() ?: 0)) {
            val c = contacts!!.getJSONObject(i)
            val line = Ui.horizontal(this).apply {
                background = Ui.rounded(Color.WHITE, Ui.dp(context, 10).toFloat())
                setPadding(Ui.dp(context, 10), Ui.dp(context, 6), Ui.dp(context, 6), Ui.dp(context, 6))
            }
            line.addView(Ui.text(this, "${c.optString("e")} ${c.optString("n")}\n${c.optString("num")}", 15f),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val sos = c.optBoolean("s")
            line.addView(Ui.button(this, if (sos) "🆘 SOS" else "SOS", if (sos) Ui.RED else Ui.GREY, 12f) {
                send(JSONObject().put("cmd", "contact_sos").put("number", c.optString("num")).put("sos", !sos))
            })
            line.addView(Ui.button(this, "✕", Ui.RED, 13f) {
                AlertDialog.Builder(this).setMessage("Retirer ${c.optString("n")} ?")
                    .setPositiveButton("Retirer") { _, _ -> send(JSONObject().put("cmd", "contact_del").put("number", c.optString("num"))) }
                    .setNegativeButton("Annuler", null).show()
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = Ui.dp(this@ParentControlActivity, 4) })
            body.addView(line, full())
        }
        val nameF = EditText(this).apply { hint = "Nom du nouveau contact" }
        val numF = EditText(this).apply { hint = "Numéro"; inputType = InputType.TYPE_CLASS_PHONE }
        @Suppress("DEPRECATION")
        val sosSw = Switch(this).apply { text = "Contact SOS" }
        body.addView(nameF); body.addView(numF); body.addView(sosSw)
        body.addView(Ui.button(this, "➕ Ajouter ce contact", Ui.GREEN, 15f) {
            val n = nameF.text.toString().trim()
            val num = numF.text.toString().trim()
            if (n.isEmpty() || Store.key(num).length < 9) { toast("Nom et numéro complet requis"); return@button }
            send(JSONObject().put("cmd", "contact_add").put("name", n).put("number", num).put("sos", sosSw.isChecked))
        }, full())

        // Sonnerie
        section("🎵 Sonnerie")
        body.addView(Ui.text(this, "Sonnerie actuelle : ${st.optString("rt").ifBlank { "celle du téléphone" }}", 14f, Ui.GREY))
        body.addView(Ui.button(this, "🎁 Envoyer un fichier audio (MP3, M4A, OGG…)", Ui.BLUE, 15f) { pickAudio() }, full())

        // Applications
        section("🎮 Applications")
        @Suppress("DEPRECATION")
        val cam = Switch(this).apply {
            text = "📷 Appareil photo sur l'accueil"
            isChecked = st.optBoolean("cam")
            setOnCheckedChangeListener { _, on -> send(JSONObject().put("cmd", "camera").put("on", on)) }
        }
        body.addView(cam)
        val apps = st.optJSONArray("apps")
        for (i in 0 until (apps?.length() ?: 0)) {
            val a = apps!!.getJSONObject(i)
            val line = Ui.horizontal(this).apply {
                background = Ui.rounded(Color.WHITE, Ui.dp(context, 10).toFloat())
                setPadding(Ui.dp(context, 10), Ui.dp(context, 4), Ui.dp(context, 6), Ui.dp(context, 4))
            }
            val lim = a.optInt("m")
            line.addView(Ui.text(this, a.optString("l") + if (lim > 0) "\n⏳ ${a.optInt("u")} / $lim min" else "", 15f),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            line.addView(Ui.button(this, "⏳", Ui.GREY, 13f) { askLimit(a) })
            @Suppress("DEPRECATION")
            val sw = Switch(this).apply {
                isChecked = a.optBoolean("a")
                setOnCheckedChangeListener { _, on ->
                    send(JSONObject().put("cmd", "app").put("pkg", a.optString("p")).put("allow", on))
                }
            }
            line.addView(sw)
            body.addView(line, full())
        }

        // Journal
        section("🚫 Bloqués récemment")
        val j = st.optJSONArray("journal")
        if (j == null || j.length() == 0) body.addView(Ui.text(this, "Rien de bloqué.", 14f, Ui.GREY))
        else {
            val f2 = SimpleDateFormat("dd/MM HH:mm", Locale.FRANCE)
            for (i in j.length() - 1 downTo 0) {
                val o = j.getJSONObject(i)
                val icon = when (o.optString("k")) { "appel" -> "📞"; "sms" -> "💬"; "photo" -> "🖼️"; else -> "•" }
                val x = o.optString("x").let { if (it.isNotBlank()) "\n« $it »" else "" }
                body.addView(Ui.text(this, "$icon ${f2.format(Date(o.optLong("t")))} · ${o.optString("n")} (${o.optString("r")})$x", 14f).apply {
                    setPadding(0, Ui.dp(context, 4), 0, Ui.dp(context, 4))
                })
            }
        }

        // Zones
        section("📍 Zones")
        val zones = ParentStore.zones(this)
        body.addView(Ui.text(this, if (zones.isEmpty()) "Aucune zone : faites un appui long sur la carte pour en créer (maison, école…)."
            else zones.joinToString("\n") { "• ${it.name} (${it.radius} m)" } + "\nGestion : touchez le bandeau bleu de la carte.", 14f, Ui.GREY))
    }

    private fun pickAudio() {
        val i = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(android.content.Intent.CATEGORY_OPENABLE).setType("audio/*")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, 7)
        } catch (_: Exception) { toast("Sélecteur de fichiers indisponible") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (requestCode != 7 || resultCode != RESULT_OK) return
        var name = "Sonnerie des parents"
        try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0) ?: name
            }
        } catch (_: Exception) {}
        val bytes = try { contentResolver.openInputStream(uri)?.use { it.readBytes() } } catch (_: Exception) { null }
        if (bytes == null) { toast("Fichier illisible"); return }
        if (bytes.size > 5 * 1024 * 1024) { toast("Fichier trop gros (5 Mo maximum)"); return }
        @Suppress("DEPRECATION")
        val setNow = Switch(this).apply { text = "L'utiliser tout de suite comme sonnerie"; isChecked = true }
        val box = Ui.vertical(this, 16).apply { addView(setNow) }
        AlertDialog.Builder(this)
            .setTitle("Envoyer « $name » ?")
            .setMessage("L'enfant pourra aussi le choisir dans 🎵 Sonnerie.")
            .setView(box)
            .setPositiveButton("Envoyer") { _, _ ->
                toast("Envoi du fichier…")
                Thread {
                    val url = Tracker.uploadFile(code(), bytes)
                    runOnUiThread {
                        if (url == null) toast("❌ Envoi du fichier impossible : ${Tracker.lastError.ifBlank { "connexion ?" }}")
                        else send(JSONObject().put("cmd", "ringtone").put("url", url).put("name", name).put("set", setNow.isChecked))
                    }
                }.start()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun askLimit(a: JSONObject) {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Minutes par jour (0 = illimité)"
            if (a.optInt("m") > 0) setText(a.optInt("m").toString())
        }
        AlertDialog.Builder(this)
            .setTitle("Temps d'écran : ${a.optString("l")}")
            .setView(field)
            .setPositiveButton("Envoyer") { _, _ ->
                send(JSONObject().put("cmd", "limit").put("pkg", a.optString("p")).put("minutes", field.text.toString().toIntOrNull() ?: 0))
            }
            .setNegativeButton("Annuler", null)
            .show()
    }
}
