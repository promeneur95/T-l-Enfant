# CLAUDE.md — Tél Enfant

> Contexte et mémoire du projet, versés dans Git le 25/12/2026 à partir de la mémoire de Claude, des conversations
> de développement et du dépôt. À lire avant toute intervention ; à **tenir à jour** à chaque décision ou
> changement important (le README décrit le fonctionnement, ce fichier garde le *pourquoi*, les règles et les pièges).
> Aucun mot de passe, jeton ni clé ici : les identifiants vivent chiffrés sur les postes, dans les secrets GitHub
> ou dans les fichiers `.env` des serveurs.

## Objet

Appli Android qui bride un téléphone (testée sur Samsung Galaxy A16) : l'enfant n'appelle et n'échange des SMS
qu'avec une liste de numéros définie par le parent (numéros d'urgence toujours permis). L'appli devient
**propriétaire de l'appareil** (Device Owner) par QR code d'installation, remplace l'accueil, le téléphone et la
messagerie, en mode kiosque. Appli des parents associée. Release `v30`.

**Dépôt public** : n'y mettre aucune donnée personnelle (numéros, noms, adresses, opérateur, positions) ni aucun
secret ; la clé de signature est chiffrée (`app/release.jks.enc`), son mot de passe vit dans les secrets GitHub.

## Décisions et raisons

- Installation par QR code (Device Owner), sans ADB, protégée par un code admin ; bridage **réversible**, APK
  modifiable et mis à jour.
- Fonctions : MMS photo, thèmes au choix de l'enfant, bouton SOS (SMS avec position), suivi de position depuis
  l'appli des parents, déblocage sélectif d'applis, appels manqués des contacts sur l'accueil, commandes par SMS
  (ex. position, `#sonne`, `#diag` diagnostic réseau) avec mémo des commandes dans l'appli des parents.
- Déc. 2026 : relais de données entre téléphones (positions, état, sonneries MP3) par son **n8n** au lieu de
  ntfy.sh ; les SMS restent pour « Faire sonner » (action immédiate).
- Déc. 2026 : moins de fausses alertes de zone. Positions à plus de 100 m de précision ignorées ; un changement de
  zone n'est annoncé qu'après de nouveaux relevés concordants (1 pour une arrivée, 2 pour un départ, à une minute
  d'écart). Le téléphone de l'enfant décide seul et transmet la zone confirmée (`z`) ; le parent ne la recalcule plus.
  Règles dans `ZoneLogic.kt` (sans dépendance Android).
- Déc. 2026 : appel vidéo bidirectionnel (micro + caméra des deux côtés), WebRTC (`io.getstream:stream-webrtc-android`),
  signalisation via le relais n8n (topic `…v`), STUN Google + TURN optionnel (réglages Store `turn_*`). **Jamais discret par
  principe** : refus assumé d'un accès micro/caméra caché (mouchard) ; côté enfant l'appel s'ouvre en plein écran avec
  sonnerie forte (`VideoCallActivity`), déclenché par SMS `#appel` (contact SOS), lancé par
  bouton « 📹 Appel vidéo » dans Piloter. CAMERA/RECORD_AUDIO auto-accordées en Device Owner (Policy) ; demandées à
  l'exécution côté parent. Code dans `VideoCall.kt`. Pour un usage fiable en 4G↔4G, prévoir un serveur TURN (coturn) sur le VPS
  (l'écran de réglage TURN reste à faire). Piège : chaque message d'appel porte un identifiant `call` ; ignorer ceux des essais
  précédents (`CallLogic.kt`), sinon un ancien « end » coupe le nouvel appel. La raison d'une coupure est affichée.
- Déc. 2026 : le bridage pose `DISALLOW_UNINSTALL_APPS` → impossible de désinstaller **quoi que ce soit** sur le téléphone de
  l'enfant (ni une appli concurrente installée par erreur, ex. Qustodio). Menu parent → « Retirer une appli » : le propriétaire
  de l'appareil lève le verrou et désinstalle en silence (`Policy.uninstall`, résultat via broadcast `UNINSTALL_ACTION`) ; repli
  « Désactiver » = `setApplicationHidden` si l'appli résiste en tant qu'administrateur de l'appareil. Une appli tierce protégée
  par son propre code parent peut demander de désactiver d'abord sa protection.
- Déc. 2026 : filtrage web par **DNS filtrant forcé** (pas de base maison). Device Owner impose un Private DNS (DoT) non
  désactivable : `setGlobalPrivateDnsModeSpecifiedHost` (`Policy.applyWebFilter`, hôte dans Store `web_dns`, réappliqué dans
  `apply()`, levé dans `release()`). Menu parent → « 🌐 Filtrage web » : presets Cloudflare Familles / CleanBrowsing, ou adresse
  NextDNS (`<id>.dns.nextdns.io`). **Autoriser/bloquer des sites précis = listes gérées chez le fournisseur (NextDNS), pas dans
  l'appli** ; Cloudflare/CleanBrowsing = catégories fixes, sans liste perso. Limite : un navigateur à DoH intégré (Chrome, Firefox)
  contourne le DNS système → n'autoriser qu'un navigateur qui respecte le DNS. SafeSearch/YouTube restreint = via le fournisseur DNS.

## Contexte (projet personnel)

- **Utilisateur** : Romuald Lemarchand (projet perso, hors activité du cabinet Stellaris Gestion). Répondre en
  **français**, simplement ; il écrit court et teste lui-même sur son appareil.
- Il veut recevoir l'appli **prête à installer** (APK ou installeur) compilée par **GitHub Actions** et publiée en
  release, sans rien compiler sur son PC. Son PC est un Windows 11 **ARM64** (Snapdragon X2 Plus, 16 Go) ; une
  version Windows doit donc être ARM64 (ou x64 + ARM64).
- Git : commit et push quand il le demande. Jamais de secret dans le code (clés dans les réglages de l'appli ou
  les secrets GitHub).

## Sources de ce contexte

Mémoire de Claude (compte claude.ai de Romuald), conversations de développement, README et historique Git du dépôt.
Les conversations détaillées restent dans l'historique Claude de Romuald ; ce fichier en garde l'essentiel.
