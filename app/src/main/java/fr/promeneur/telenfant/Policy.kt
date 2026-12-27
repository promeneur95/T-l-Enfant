package fr.promeneur.telenfant

import android.Manifest
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.os.UserManager
import android.util.Log

/** Application et levée du bridage (nécessite le statut « propriétaire de l'appareil »). */
object Policy {
    private const val TAG = "TelEnfant"

    private val RESTRICTIONS = listOf(
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_ADD_USER,
        UserManager.DISALLOW_DEBUGGING_FEATURES,
        UserManager.DISALLOW_USB_FILE_TRANSFER,
        UserManager.DISALLOW_MODIFY_ACCOUNTS,
        UserManager.DISALLOW_UNINSTALL_APPS,
        UserManager.DISALLOW_CONFIG_CREDENTIALS,
        UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
    )

    private val PERMISSIONS = listOf(
        Manifest.permission.CALL_PHONE,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.SEND_SMS,
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_SMS,
        Manifest.permission.RECEIVE_MMS,
        Manifest.permission.RECEIVE_WAP_PUSH,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        "android.permission.POST_NOTIFICATIONS",
    )

    fun dpm(c: Context) = c.getSystemService(DevicePolicyManager::class.java)!!
    fun admin(c: Context) = ComponentName(c, AdminReceiver::class.java)
    fun isOwner(c: Context) = dpm(c).isDeviceOwnerApp(c.packageName)

    private inline fun safe(what: String, block: () -> Unit) {
        try { block() } catch (e: Throwable) { Log.w(TAG, "$what : ${e.message}") }
    }

    fun apply(c: Context) {
        if (!isOwner(c)) return
        val d = dpm(c)
        val a = admin(c)
        val pkg = c.packageName

        RESTRICTIONS.forEach { r -> safe(r) { d.addUserRestriction(a, r) } }
        safe("uninstall") { d.setUninstallBlocked(a, pkg, true) }

        PERMISSIONS.forEach { perm ->
            safe(perm) { d.setPermissionGrantState(a, pkg, perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED) }
        }

        // Kiosque : seule notre appli peut tourner
        safe("locktask") { d.setLockTaskPackages(a, kioskPackages(c)) }
        safe("locktask features") {
            d.setLockTaskFeatures(
                a,
                DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or   // menu Éteindre
                    DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO or  // heure, batterie, réseau
                    DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD
            )
        }

        // Notre écran devient l'écran d'accueil imposé
        safe("home") {
            val f = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            d.clearPackagePersistentPreferredActivities(a, pkg)
            d.addPersistentPreferredActivity(a, f, ComponentName(c.packageName, c.packageName + ".HomeAlias"))
        }

        // Localisation toujours active (SOS, suivi)
        if (Build.VERSION.SDK_INT >= 30) safe("location") { d.setLocationEnabled(a, true) }
        // Pas d'écran de verrouillage système : l'appli affiche son propre écran de veille avec SOS
        safe("keyguard") { d.setKeyguardDisabled(a, true) }

        // Appli téléphone et SMS par défaut
        if (Build.VERSION.SDK_INT >= 34) safe("dialer") { d.setDefaultDialerApplication(pkg) }
        safe("sms") { d.setDefaultSmsApplication(a, pkg) }

        // Filtrage web : DNS filtrant forcé, non désactivable par l'enfant
        val dns = Store.webDnsHost(c)
        if (dns.isNotBlank()) safe("dns") { d.setGlobalPrivateDnsModeSpecifiedHost(a, dns) }
    }

    /** Active (ou retire, host vide) le DNS filtrant forcé ; renvoie un message pour le parent. */
    fun applyWebFilter(c: Context, host: String): String {
        if (!isOwner(c)) return "Propriétaire de l'appareil requis"
        val d = dpm(c); val a = admin(c)
        return try {
            if (host.isBlank()) { d.setGlobalPrivateDnsModeOpportunistic(a); "Filtrage web désactivé" }
            else when (d.setGlobalPrivateDnsModeSpecifiedHost(a, host)) {
                DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR -> "Filtrage web activé"
                DevicePolicyManager.PRIVATE_DNS_SET_ERROR_HOST_NOT_SERVING -> "Ce serveur DNS ne répond pas : vérifiez l'adresse."
                else -> "Échec de l'activation du filtrage."
            }
        } catch (e: Exception) { "Adresse DNS invalide : ${e.message ?: e.javaClass.simpleName}" }
    }

    /** Applis ouvertes exceptionnellement par le parent (Réglages, Play Store…) pendant la pause du kiosque. */
    var kioskExtras: List<String> = emptyList()
        private set

    private fun kioskPackages(c: Context) =
        (listOf(c.packageName) + mediaPackages(c) + Store.allowedApps(c) + kioskExtras).distinct().toTypedArray()

    /** Si le kiosque n'a pas pu être levé, ces applis y sont admises le temps de la pause (liste vide : retour à la normale). */
    fun allowInKiosk(c: Context, extras: List<String>) {
        kioskExtras = extras
        if (!isOwner(c)) return
        safe("locktask") { dpm(c).setLockTaskPackages(admin(c), kioskPackages(c)) }
    }

    /** Appareil photo et sélecteur de photos du système, autorisés dans le kiosque pour l'envoi de photos. */
    fun mediaPackages(c: Context): List<String> {
        val pm = c.packageManager
        val intents = listOf(
            Intent(MediaStore.ACTION_IMAGE_CAPTURE),
            Intent(if (Build.VERSION.SDK_INT >= 33) MediaStore.ACTION_PICK_IMAGES else Intent.ACTION_GET_CONTENT).setType("image/*"),
        )
        return intents.flatMap { intent ->
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.applicationInfo }
                .filter { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
                .map { it.packageName }
        }.filter { it != "android" && it != c.packageName }.distinct()
    }

    /** Lève tout et rend le téléphone normal (sans réinitialisation). */
    fun release(c: Context) {
        if (!isOwner(c)) return
        val d = dpm(c)
        val a = admin(c)
        val pkg = c.packageName
        RESTRICTIONS.forEach { r -> safe(r) { d.clearUserRestriction(a, r) } }
        safe("uninstall") { d.setUninstallBlocked(a, pkg, false) }
        safe("suspend") {
            val apps = Store.allowedApps(c) + listOfNotNull(CameraApp.packageName(c))
            if (apps.isNotEmpty()) d.setPackagesSuspended(a, apps.toTypedArray(), false)
        }
        safe("home") { d.clearPackagePersistentPreferredActivities(a, pkg) }
        safe("locktask") { d.setLockTaskPackages(a, arrayOf()) }
        safe("keyguard") { d.setKeyguardDisabled(a, false) }
        safe("dns") { d.setGlobalPrivateDnsModeOpportunistic(a) }
        @Suppress("DEPRECATION")
        safe("owner") { d.clearDeviceOwnerApp(pkg) }
    }

    // ---------- Retrait d'une autre appli (ex. une appli concurrente installée par erreur) ----------
    const val UNINSTALL_ACTION = "fr.promeneur.telenfant.UNINSTALL"

    /** Lève ou remet le verrou « désinstallation interdite » (propriétaire de l'appareil uniquement). */
    fun allowUninstall(c: Context, allow: Boolean) {
        if (!isOwner(c)) return
        safe("restriction-uninstall") {
            if (allow) dpm(c).clearUserRestriction(admin(c), UserManager.DISALLOW_UNINSTALL_APPS)
            else dpm(c).addUserRestriction(admin(c), UserManager.DISALLOW_UNINSTALL_APPS)
        }
    }

    /** Désinstalle une appli en silence (le propriétaire de l'appareil passe outre le verrou). Résultat via [UNINSTALL_ACTION]. */
    fun uninstall(c: Context, pkg: String) {
        allowUninstall(c, true)
        try {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val sender = PendingIntent.getBroadcast(
                c, pkg.hashCode(), Intent(UNINSTALL_ACTION).setPackage(c.packageName), flags
            )
            c.packageManager.packageInstaller.uninstall(pkg, sender.intentSender)
        } catch (e: Exception) { Log.w(TAG, "uninstall $pkg : ${e.message}") }
    }

    /** Neutralise une appli sans la supprimer (secours si elle résiste en tant qu'administrateur). */
    fun setHidden(c: Context, pkg: String, hidden: Boolean): Boolean {
        if (!isOwner(c)) return false
        return try { dpm(c).setApplicationHidden(admin(c), pkg, hidden) } catch (_: Exception) { false }
    }
}
