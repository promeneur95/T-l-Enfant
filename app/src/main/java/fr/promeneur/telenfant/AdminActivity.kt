package fr.promeneur.telenfant

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Menu parent (protégé par le code admin). Le kiosque est suspendu tant que ce menu est ouvert. */
class AdminActivity : Activity() {

    companion object { const val PLAY_STORE = "com.android.vending" }

    private lateinit var contactsBox: LinearLayout
    private lateinit var info: TextView
    private lateinit var codeView: TextView
    private lateinit var voicemailBtn: Button
    private var newEmoji = "🙂"

    private val emojis = listOf(
        "👨", "👩", "👴", "👵", "🧔", "👱‍♀️", "👦", "👧", "👶", "🧑‍🏫", "👮", "🧑‍⚕️",
        "🦁", "🐻", "🐼", "🐶", "🐱", "🦊", "🐸", "🐵", "🦄", "🐲", "⭐", "❤️",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ScreenOff.closeOnScreenOff(this)
        val root = Ui.vertical(this, 16).apply { setBackgroundColor(Ui.BG) }

        root.addView(Ui.text(this, "Menu parent", 26f, Ui.GREEN, true))
        info = Ui.text(this, "", 14f, Ui.GREY)
        root.addView(info)

        // --- Enfant
        section(root, "👧 Enfant")
        val nameF = EditText(this).apply {
            hint = "Prénom (affiché à l'accueil et dans les SOS)"
            setText(Store.childName(this@AdminActivity)); textSize = 18f
        }
        root.addView(nameF)
        root.addView(Ui.button(this, "Enregistrer le prénom", Ui.GREY) {
            Store.setChildName(this, nameF.text.toString().trim()); toast("Prénom enregistré")
        }, full())

        // --- Contacts
        section(root, "📒 Contacts autorisés")
        root.addView(Ui.text(this, "« SOS » : ce contact reçoit les alertes SOS avec la position. Sans contact SOS, tous les contacts sont prévenus.", 13f, Ui.GREY))
        contactsBox = Ui.vertical(this, 0)
        root.addView(contactsBox)
        val nameC = EditText(this).apply { hint = "Nom (ex : Papa)"; textSize = 18f }
        val numF = EditText(this).apply {
            hint = "Numéro (ex : 06 12 34 56 78)"; textSize = 18f
            inputType = InputType.TYPE_CLASS_PHONE
        }
        val emojiBtn = Button(this).apply { text = newEmoji; textSize = 26f }
        emojiBtn.setOnClickListener { pickEmoji { e -> newEmoji = e; emojiBtn.text = e } }
        val line = Ui.horizontal(this)
        line.addView(emojiBtn, LinearLayout.LayoutParams(Ui.dp(this, 64), Ui.dp(this, 64)))
        val fields = Ui.vertical(this, 0).apply { addView(nameC); addView(numF) }
        line.addView(fields, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(line)
        @Suppress("DEPRECATION")
        val sosSw = Switch(this).apply { text = "Contact SOS"; textSize = 16f }
        root.addView(sosSw)
        root.addView(Ui.button(this, "➕ Ajouter le contact", Ui.GREEN) {
            val n = nameC.text.toString().trim()
            val num = numF.text.toString().trim()
            if (n.isEmpty() || Store.key(num).length < 9) {
                toast("Nom et numéro complet requis"); return@button
            }
            if (Store.find(this, num) != null) {
                toast("Ce numéro est déjà dans la liste"); return@button
            }
            Store.saveContacts(this, Store.contacts(this) + Contact(n, num, newEmoji, sosSw.isChecked))
            nameC.setText(""); numF.setText(""); sosSw.isChecked = false
            newEmoji = "🙂"; emojiBtn.text = newEmoji
            refresh()
        }, full())

        // --- Localisation
        section(root, "📍 Localisation")
        @Suppress("DEPRECATION")
        val trackSw = Switch(this).apply {
            text = "Partager la position en permanence"
            textSize = 16f
            isChecked = Store.trackingEnabled(this@AdminActivity)
            setOnCheckedChangeListener { _, on ->
                Store.setTrackingEnabled(this@AdminActivity, on)
                TrackingService.sync(this@AdminActivity)
                refresh()
            }
        }
        root.addView(trackSw)
        codeView = Ui.text(this, "", 22f, Ui.TEXT, true).apply {
            gravity = Gravity.CENTER
            background = Ui.rounded(Color.WHITE, Ui.dp(context, 12).toFloat())
            setPadding(0, Ui.dp(context, 12), 0, Ui.dp(context, 12))
            setTextIsSelectable(true)
        }
        root.addView(codeView, full())
        root.addView(Ui.text(this, "Sur le téléphone du parent : installer Tél Enfant (même APK), choisir « Téléphone du parent » puis saisir ce code. La position est chiffrée de bout en bout.", 13f, Ui.GREY))
        root.addView(Ui.text(this, "Par SMS, sans internet : un contact SOS envoie « #position » à ce téléphone et reçoit la position en réponse ; « #sonne » le fait sonner 30 secondes ; « #aide » liste les autres commandes (#etat, #urgent, #ecole, #contact). L'enfant ne voit pas ces messages.", 13f, Ui.GREY), full())
        root.addView(Ui.button(this, "🔁 Générer un nouveau code (l'ancien ne marchera plus)", Ui.GREY, 14f) {
            AlertDialog.Builder(this)
                .setMessage("Changer le code ? Il faudra saisir le nouveau sur le téléphone parent.")
                .setPositiveButton("Changer") { _, _ -> Store.renewTrackingCode(this); refresh() }
                .setNegativeButton("Annuler", null).show()
        }, full())

        // --- Applications
        section(root, "🎮 Applications")
        root.addView(Ui.button(this, "Choisir les applis autorisées / installer une appli", Ui.BLUE) {
            startActivity(Intent(this, AppsActivity::class.java))
        }, full())
        root.addView(Ui.text(this, "Google Play : ajoutez un compte Google (une seule fois), installez les applis depuis le Play Store, puis cochez-les dans « Choisir les applis autorisées ». L'enfant n'a jamais accès au Play Store.", 13f, Ui.GREY).apply {
            setPadding(0, Ui.dp(context, 8), 0, 0)
        })
        root.addView(Ui.button(this, "1. Ajouter un compte Google", Ui.BLUE) { addGoogleAccount() }, full())
        root.addView(Ui.button(this, "2. Ouvrir Google Play", Ui.BLUE) { openPlayStore() }, full())

        // --- Son et appareil photo
        section(root, "🔔 Son et 📷 appareil photo")
        @Suppress("DEPRECATION")
        val vibSw = Switch(this).apply {
            text = "Vibreur au démarrage du téléphone (sinon sonnerie)"
            textSize = 16f
            isChecked = Store.defaultVibrate(this@AdminActivity)
            setOnCheckedChangeListener { _, on ->
                Store.setDefaultVibrate(this@AdminActivity, on)
                Sound.setVibrate(this@AdminActivity, on)
            }
        }
        root.addView(vibSw)
        root.addView(Ui.text(this, "L'enfant peut toujours basculer entre sonnerie et vibreur depuis l'accueil (jamais en silence total).", 13f, Ui.GREY))
        @Suppress("DEPRECATION")
        val camSw = Switch(this).apply {
            text = "Appli Appareil photo sur l'accueil"
            textSize = 16f
            isChecked = Store.cameraEnabled(this@AdminActivity)
            setOnCheckedChangeListener { _, on -> Store.setCameraEnabled(this@AdminActivity, on) }
        }
        root.addView(camSw)
        val detected = try {
            getSystemService(android.telephony.TelephonyManager::class.java)?.voiceMailNumber ?: ""
        } catch (_: Exception) { "" }
        val vmF = EditText(this).apply {
            hint = "Numéro du répondeur" + if (detected.isNotBlank()) " (détecté : $detected)" else " (ex : 888, 123, 660, 666)"
            setText(Store.voicemailOverride(this@AdminActivity))
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 16f
        }
        root.addView(vmF)
        root.addView(Ui.button(this, "Enregistrer le numéro du répondeur", Ui.GREY) {
            Store.setVoicemailOverride(this, vmF.text.toString().trim())
            toast(if (CallManager.voicemail(this) != null) "Bouton Répondeur affiché sur l'accueil" else "Aucun numéro de répondeur")
        }, full())
        root.addView(Ui.text(this, "Répondeur chez l'opérateur : les appels rejetés des numéros inconnus y arrivent. Le couper évite qu'un inconnu laisse un message.", 13f, Ui.GREY).apply {
            setPadding(0, Ui.dp(context, 8), 0, 0)
        })
        voicemailBtn = Ui.button(this, "", Ui.RED) { toggleVoicemail() }
        root.addView(voicemailBtn, full())
        root.addView(Ui.text(this, "La galerie reste bloquée : les photos se consultent et s'envoient depuis les messages.", 13f, Ui.GREY))

        // --- Plages horaires
        section(root, "🕘 Plages horaires")
        root.addView(Ui.text(this, "Mode école : seuls les contacts SOS (parents) sont joignables et les applis sont en pause. Mode nuit : applis en pause, appels possibles.", 13f, Ui.GREY))
        @Suppress("DEPRECATION")
        val schoolSw = Switch(this).apply { text = "🏫 Mode école"; textSize = 16f; isChecked = Store.schoolEnabled(this@AdminActivity) }
        root.addView(schoolSw)
        val dayNames = listOf(2 to "Lun", 3 to "Mar", 4 to "Mer", 5 to "Jeu", 6 to "Ven", 7 to "Sam", 1 to "Dim")
        val days = Store.schoolDays(this).toMutableSet()
        val dayRow = Ui.horizontal(this)
        dayNames.forEach { (d, label) ->
            val b = Button(this).apply { text = label; textSize = 12f; isAllCaps = false }
            fun paint() { b.alpha = if (d in days) 1f else 0.35f }
            paint()
            b.setOnClickListener { if (d in days) days -= d else days += d; paint() }
            dayRow.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root.addView(dayRow)
        val schoolStart = timeField(Store.schoolStart(this), "Début (08:15)")
        val schoolEnd = timeField(Store.schoolEnd(this), "Fin (16:30)")
        root.addView(Ui.horizontal(this).apply {
            addView(schoolStart, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(schoolEnd, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        })
        @Suppress("DEPRECATION")
        val nightSw = Switch(this).apply { text = "🌙 Mode nuit (tous les jours)"; textSize = 16f; isChecked = Store.nightEnabled(this@AdminActivity) }
        root.addView(nightSw)
        val nightStart = timeField(Store.nightStart(this), "Début (21:00)")
        val nightEnd = timeField(Store.nightEnd(this), "Fin (07:00)")
        root.addView(Ui.horizontal(this).apply {
            addView(nightStart, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(nightEnd, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        })
        root.addView(Ui.button(this, "Enregistrer les plages horaires", Ui.GREEN) {
            val times = listOf(schoolStart, schoolEnd, nightStart, nightEnd).map { it.text.toString().trim() }
            if (times.any { !Rules.validTime(it) }) { toast("Heures au format HH:MM, ex : 08:15"); return@button }
            Store.setSchool(this, schoolSw.isChecked, days, times[0], times[1])
            Store.setNight(this, nightSw.isChecked, times[2], times[3])
            Rules.enforce(this)
            toast("Plages horaires enregistrées")
        }, full())

        // --- Alertes et journal
        section(root, "🚨 Alertes et journal")
        @Suppress("DEPRECATION")
        val alertSw = Switch(this).apply {
            text = "SMS automatiques aux contacts SOS : batterie faible (15 %), extinction du téléphone, arrivée ou départ d'une zone, position après 2 appels manqués d'un parent"
            textSize = 15f
            isChecked = Store.alertsEnabled(this@AdminActivity)
            setOnCheckedChangeListener { _, on -> Store.setAlertsEnabled(this@AdminActivity, on) }
        }
        root.addView(alertSw)
        root.addView(Ui.button(this, "📋 Voir les appels et messages bloqués", Ui.BLUE) { showJournal() }, full())

        // --- Réglages
        section(root, "⚙️ Réglages")
        root.addView(Ui.button(this, "🔑 Changer le code admin", Ui.BLUE) {
            Ui.createPin(this, cancellable = true) { toast("Code modifié") }
        }, full())
        root.addView(Ui.button(this, "⬇️ Vérifier les mises à jour", Ui.BLUE) {
            toast("Vérification…")
            Updater.check(this, silent = false) { toast(it) }
        }, full())
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) != true) {
            root.addView(Ui.button(this, "🔋 Autoriser l'appli à rester active (sonnerie immédiate)", Ui.BLUE) {
                openOutside(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
            }, full())
        }
        root.addView(Ui.button(this, "⚙️ Ouvrir les Réglages (Wi-Fi, son…) 10 min", Ui.GREY) {
            openOutside(Intent(Settings.ACTION_SETTINGS))
        }, full())
        root.addView(Ui.button(this, "🛡️ Réappliquer la protection", Ui.GREY) {
            Store.lockSuspendedUntil = 0
            Policy.apply(this)
            toast("Protection réappliquée")
            refresh()
        }, full())
        root.addView(Ui.button(this, "Remettre à zéro le compteur de blocages", Ui.GREY) {
            Store.resetBlocked(this); refresh()
        }, full())

        section(root, "🌐 Filtrage web")
        root.addView(Ui.text(this, "Impose un DNS filtrant que l'enfant ne peut pas désactiver : bloque les sites adultes et dangereux dans toutes les applis. Pour autoriser ou bloquer des sites précis, crée un compte NextDNS et colle son adresse (ex. abcdef.dns.nextdns.io) ; les listes (autorisés / bloqués) se gèrent sur nextdns.io.", 13f, Ui.GREY), full())
        val dnsF = EditText(this).apply {
            hint = "Adresse du DNS filtrant (DoT)"
            textSize = 16f
            setText(Store.webDnsHost(this@AdminActivity))
        }
        root.addView(dnsF, full())
        val dnsRow = Ui.horizontal(this)
        dnsRow.addView(Ui.button(this, "Cloudflare Familles", Ui.GREY, 13f) { dnsF.setText("family.cloudflare-dns.com") },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = Ui.dp(this@AdminActivity, 4) })
        dnsRow.addView(Ui.button(this, "CleanBrowsing Famille", Ui.GREY, 13f) { dnsF.setText("family-filter-dns.cleanbrowsing.org") },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(dnsRow, full())
        root.addView(Ui.button(this, "Activer le filtrage web", Ui.GREEN) {
            val host = dnsF.text.toString().trim()
            if (host.isEmpty()) { toast("Choisissez un fournisseur ou collez une adresse"); return@button }
            Store.setWebDnsHost(this, host)
            toast(Policy.applyWebFilter(this, host))
        }, full())
        root.addView(Ui.button(this, "Désactiver le filtrage web", Ui.GREY) {
            Store.setWebDnsHost(this, "")
            dnsF.setText("")
            toast(Policy.applyWebFilter(this, ""))
        }, full())

        section(root, "🧹 Retirer une appli")
        root.addView(Ui.button(this, "Retirer une appli installée (ex. Qustodio)", Ui.BLUE) { removeAppDialog() }, full())
        root.addView(Ui.text(this, "Le bridage interdit normalement toute désinstallation. Ce bouton retire une appli choisie sans défaire le bridage. Si elle résiste (administrateur de l'appareil), « Désactiver » la neutralise.", 13f, Ui.GREY), full())

        section(root, "⛔ Zone sensible")
        root.addView(Ui.button(this, "Désactiver définitivement le bridage", Ui.RED) { confirmRelease() }, full())
        root.addView(Ui.space(this, 12))
        root.addView(Ui.button(this, "Fermer", Ui.GREEN) { finish() }, full())

        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        // Parent présent : on sort du kiosque (sélecteurs de fichiers, Réglages…). L'accueil le remet en place.
        leaveKiosk()
        refresh()
        ensureUninstallReceiver()
    }

    private var uninstallReg = false
    private val uninstallReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -1)) {
                android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    try { startActivity(confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                }
                android.content.pm.PackageInstaller.STATUS_SUCCESS -> {
                    toast("Appli désinstallée"); Policy.apply(this@AdminActivity); refresh()
                }
                else -> {
                    val msg = i.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)
                    toast("Désinstallation impossible : ${msg ?: "refusée"}. Essayez « Désactiver ».")
                    Policy.apply(this@AdminActivity)
                }
            }
        }
    }

    private fun ensureUninstallReceiver() {
        if (uninstallReg) return
        val f = IntentFilter(Policy.UNINSTALL_ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(uninstallReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(uninstallReceiver, f)
        uninstallReg = true
    }

    /** Liste les applis installées (hors système) et propose de les retirer. */
    private fun removeAppDialog() {
        val pm = packageManager
        val apps = pm.getInstalledApplications(0)
            .filter { it.packageName != packageName && (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { it.packageName to pm.getApplicationLabel(it).toString() }
            .sortedBy { it.second.lowercase() }
        if (apps.isEmpty()) { toast("Aucune appli installée à retirer"); return }
        AlertDialog.Builder(this)
            .setTitle("Retirer une appli")
            .setItems(apps.map { "${it.second}\n${it.first}" }.toTypedArray()) { _, i -> confirmRemoveApp(apps[i].first, apps[i].second) }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun confirmRemoveApp(pkg: String, label: String) {
        AlertDialog.Builder(this)
            .setTitle(label)
            .setMessage("« Désinstaller » supprime l'appli. Si elle est protégée (administrateur de l'appareil, code parent), « Désactiver » la neutralise sans la supprimer.")
            .setPositiveButton("Désinstaller") { _, _ -> Policy.uninstall(this, pkg); toast("Désinstallation de $label…") }
            .setNeutralButton("Désactiver") { _, _ ->
                toast(if (Policy.setHidden(this, pkg, true)) "$label désactivée" else "Désactivation impossible (administrateur de l'appareil ?)")
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun leaveKiosk() {
        HomeActivity.unlockAll()
        try { stopLockTask() } catch (_: Exception) {}
    }

    /** Ouvre une appli du système hors du kiosque, suspendu 10 minutes (Réglages, Play Store, compte Google). */
    private fun openOutside(intent: Intent) {
        Store.lockSuspendedUntil = System.currentTimeMillis() + 10 * 60_000L
        leaveKiosk()
        val locked = try {
            getSystemService(android.app.ActivityManager::class.java).lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE
        } catch (_: Exception) { false }
        if (locked) {
            // Dernier recours : le kiosque reste actif, mais l'appli demandée y est admise pendant la pause
            val pkg = intent.`package` ?: intent.resolveActivity(packageManager)?.packageName
            Policy.allowInKiosk(this, listOfNotNull(pkg, "com.android.settings").distinct())
        }
        try {
            startActivity(intent)
            if (locked) toast("Le mode kiosque n'a pas pu être levé complètement : certains écrans peuvent rester bloqués.")
        } catch (e: Exception) {
            toast("Ouverture impossible : ${e.message}")
        }
    }

    override fun onDestroy() {
        if (uninstallReg) { try { unregisterReceiver(uninstallReceiver) } catch (_: Exception) {}; uninstallReg = false }
        ScreenOff.release(this)
        super.onDestroy()
    }

    private fun section(root: LinearLayout, title: String) {
        root.addView(Ui.space(this, 20))
        root.addView(Ui.text(this, title, 20f, Ui.TEXT, true))
    }

    private fun full() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = Ui.dp(this@AdminActivity, 8)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun addGoogleAccount() {
        AlertDialog.Builder(this)
            .setTitle("Ajouter un compte Google")
            .setMessage(
                "Important : une fois un compte Google ajouté, la protection antivol de Google s'active. " +
                    "En cas de réinitialisation (code admin oublié, réinstallation…), le téléphone demandera ce compte et son mot de passe.\n\n" +
                    "Utilisez de préférence un compte créé pour l'enfant ou pour ce téléphone, et notez ses identifiants."
            )
            .setPositiveButton("Continuer") { _, _ ->
                if (Policy.isOwner(this)) {
                    try {
                        Policy.dpm(this).clearUserRestriction(Policy.admin(this), android.os.UserManager.DISALLOW_MODIFY_ACCOUNTS)
                    } catch (_: Exception) {}
                }
                openOutside(Intent(Settings.ACTION_ADD_ACCOUNT).putExtra(Settings.EXTRA_ACCOUNT_TYPES, arrayOf("com.google")))
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun openPlayStore() {
        if (Policy.isOwner(this)) {
            try { Policy.dpm(this).enableSystemApp(Policy.admin(this), PLAY_STORE) } catch (_: Exception) {}
        }
        val launch = packageManager.getLaunchIntentForPackage(PLAY_STORE)
        if (launch == null) { toast("Google Play n'est pas disponible sur ce téléphone"); return }
        openOutside(launch)
    }

    /** Coupe ou rétablit le répondeur via les codes standards de renvoi d'appel (GSM). */
    private fun toggleVoicemail() {
        val off = Store.voicemailDisabled(this)
        if (!off) {
            AlertDialog.Builder(this)
                .setTitle("Couper le répondeur ?")
                .setMessage("Le téléphone envoie le code ##002# à l'opérateur : tous les renvois d'appel sont annulés, donc plus de répondeur. " +
                    "Les appels rejetés sonneront simplement « occupé ». Une confirmation de l'opérateur s'affiche ensuite.")
                .setPositiveButton("Couper") { _, _ ->
                    CallManager.sendOperatorCode(this, "##002#")
                    Store.setVoicemailDisabled(this, true)
                    refresh()
                }
                .setNegativeButton("Annuler", null)
                .show()
        } else {
            val vm = CallManager.voicemailNumber(this)
            val field = EditText(this).apply {
                hint = "Numéro de renvoi du répondeur"
                inputType = InputType.TYPE_CLASS_PHONE
                setText(vm ?: "")
            }
            AlertDialog.Builder(this)
                .setTitle("Rétablir le répondeur ?")
                .setMessage("Les appels non répondus, occupés ou injoignables seront renvoyés vers ce numéro (code **004*numéro#). " +
                    "Si l'opérateur demande un numéro long (ex : +33 6 95 00 08 88 chez Orange), consultez son site.")
                .setView(field)
                .setPositiveButton("Rétablir") { _, _ ->
                    val n = field.text.toString().filter { it.isDigit() || it == '+' }
                    if (n.isNotEmpty()) CallManager.sendOperatorCode(this, "**004*$n#")
                    Store.setVoicemailDisabled(this, false)
                    refresh()
                }
                .setNegativeButton("Annuler", null)
                .show()
        }
    }

    private fun timeField(value: String, hint: String) = EditText(this).apply {
        setText(value); this.hint = hint; textSize = 18f
        inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
        gravity = Gravity.CENTER
    }

    private fun showJournal() {
        val j = Store.journal(this)
        val fmt = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE)
        val lines = (j.length() - 1 downTo 0).map { i ->
            val o = j.getJSONObject(i)
            val icon = when (o.optString("k")) { "appel" -> "📞"; "sms" -> "💬"; "photo" -> "🖼️"; else -> "•" }
            val txt = o.optString("x").let { if (it.isNotBlank()) "\n   « $it »" else "" }
            "$icon ${fmt.format(java.util.Date(o.optLong("t")))}  ${o.optString("n")}  (${o.optString("r")})$txt"
        }
        AlertDialog.Builder(this)
            .setTitle("Bloqués (${j.length()})")
            .setMessage(if (lines.isEmpty()) "Rien de bloqué pour l'instant." else lines.joinToString("\n\n"))
            .setPositiveButton("Fermer", null)
            .setNeutralButton("Effacer") { _, _ -> Store.clearJournal(this); refresh() }
            .show()
    }

    private fun pickEmoji(onPick: (String) -> Unit) {
        var dlg: AlertDialog? = null
        val grid = Ui.vertical(this, 8)
        emojis.chunked(6).forEach { chunk ->
            val row = Ui.horizontal(this)
            chunk.forEach { e ->
                row.addView(Button(this).apply {
                    text = e; textSize = 24f
                    setOnClickListener { onPick(e); dlg?.dismiss() }
                }, LinearLayout.LayoutParams(0, Ui.dp(this, 56), 1f))
            }
            grid.addView(row)
        }
        dlg = AlertDialog.Builder(this).setTitle("Choisir un avatar").setView(grid).show()
    }

    private fun refresh() {
        val owner = Policy.isOwner(this)
        info.text = "Version ${Updater.currentVersion(this)} · " +
            (if (owner) "Bridage ACTIF" else "Bridage INACTIF (pas propriétaire)") +
            " · Appels/SMS bloqués : ${Store.blockedCount(this)}"
        val vmOff = Store.voicemailDisabled(this)
        voicemailBtn.text = if (vmOff) "📼 Répondeur coupé · Rétablir" else "📵 Couper le répondeur (opérateur)"
        voicemailBtn.background = Ui.rounded(if (vmOff) Ui.GREEN else Ui.RED, Ui.dp(this, 14).toFloat())
        codeView.text = if (Store.trackingEnabled(this)) "Code de suivi\n${Store.trackingCode(this)}" else "Suivi désactivé"

        contactsBox.removeAllViews()
        val list = Store.contacts(this)
        if (list.isEmpty()) contactsBox.addView(Ui.text(this, "Aucun contact.", 16f, Ui.GREY))
        list.forEach { c ->
            val row = Ui.horizontal(this).apply {
                background = Ui.rounded(Color.WHITE, Ui.dp(context, 10).toFloat())
                setPadding(Ui.dp(context, 12), Ui.dp(context, 6), Ui.dp(context, 6), Ui.dp(context, 6))
            }
            row.addView(Ui.text(this, "${c.emoji} ${c.name}\n${c.number}", 16f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(Ui.button(this, if (c.sos) "🆘 SOS" else "SOS", if (c.sos) Ui.RED else Ui.GREY, 13f) {
                Store.saveContacts(this, Store.contacts(this).map { if (it == c) it.copy(sos = !it.sos) else it })
                refresh()
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = Ui.dp(this@AdminActivity, 4) })
            row.addView(Ui.button(this, "✕", Ui.RED, 14f) {
                AlertDialog.Builder(this)
                    .setMessage("Retirer ${c.name} de la liste ?")
                    .setPositiveButton("Retirer") { _, _ ->
                        Store.saveContacts(this, Store.contacts(this).filter { it != c })
                        refresh()
                    }
                    .setNegativeButton("Annuler", null)
                    .show()
            })
            contactsBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = Ui.dp(this@AdminActivity, 6)
            })
        }
    }

    private fun confirmRelease() {
        AlertDialog.Builder(this)
            .setTitle("Désactiver le bridage ?")
            .setMessage(
                "Le téléphone redeviendra normal : tous les verrous sont levés et l'appli pourra être désinstallée.\n\n" +
                    "Pour remettre le bridage ensuite, il faudra réinitialiser le téléphone et rescanner le QR code."
            )
            .setPositiveButton("Désactiver") { _, _ ->
                Store.setTrackingEnabled(this, false)
                TrackingService.sync(this)
                Policy.release(this)
                toast("Bridage désactivé. Choisissez votre écran d'accueil habituel.")
                startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }
}
