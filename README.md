# Tél Enfant

Appli Android qui bride un téléphone (testée pour Samsung Galaxy A16) : l'enfant ne peut **appeler, recevoir des appels et échanger des SMS qu'avec une liste de numéros définie par le parent**. Les numéros d'urgence (112, 15, 17, 18…) restent toujours joignables.

## Fonctionnement

- L'appli devient **propriétaire de l'appareil** (Device Owner) grâce au QR code d'installation.
- Elle remplace l'écran d'accueil, le téléphone et la messagerie, et enferme le téléphone en **mode kiosque**.
- Appels et SMS venant de numéros inconnus sont **rejetés silencieusement** (compteur visible dans le menu parent).
- Après un appel au 112 (ou autre urgence), tous les appels entrants sont acceptés pendant 1 h pour que les secours puissent rappeler.
- Verrous : mode sans échec, réinitialisation depuis les Réglages, débogage USB, transfert de fichiers USB, ajout d'utilisateur ou de compte, désinstallation.
- La réinitialisation par le **mode recovery** (boutons physiques) reste possible : c'est la porte de sortie en cas de code oublié.

## Appels manqués

Un appel manqué d'un contact enregistré s'affiche en haut de l'accueil (« Maman t'a appelé ») et sur l'écran de veille, avec un bouton **Rappeler**. L'avis disparaît quand l'enfant rappelle, décroche un nouvel appel de ce contact ou touche ✕. Les appels refusés par le mode école apparaissent à la fin de la plage horaire.

## Commandes par SMS

Les parents pilotent le téléphone par SMS : le SMS le réveille même en veille, fonctionne sans internet, et l'enfant ne voit ni la commande ni la réponse.

Depuis un **contact SOS** (ou n'importe quel contact si aucun n'est marqué SOS) :

- `#position` : réponse avec un lien Google Maps, l'adresse, la précision et la batterie ;
- `#sonne` : sonnerie forte pendant 30 secondes, même en vibreur ;
- `#etat` : batterie, mode en cours, sonnerie ou vibreur, internet, suivi, version ;
- `#aide` : liste des commandes.

Depuis un contact **marqué SOS uniquement** :

- `#urgent Rentre tout de suite` : message en plein écran avec sonnerie ; le parent reçoit un SMS quand l'enfant touche « J'ai lu » ;
- `#ecole off` / `#ecole on` : suspend ou active le mode école jusqu'au soir (`#ecole auto` revient aux horaires) ;
- `#contact Mamie 0612345678` : ajoute un contact ; tous les contacts SOS reçoivent un SMS de confirmation.

Sur le téléphone parent, **Piloter → 📖 Mémo des commandes par SMS** rappelle ces commandes et prépare le SMS d'un appui.

## SMS automatiques

Avec l'option « SMS automatiques » du menu parent, les contacts marqués SOS reçoivent aussi :

- la position du téléphone après **deux appels manqués** de leur part en dix minutes ;
- un SMS à chaque **arrivée ou départ d'une zone** (maison, école…). Les zones se créent sur le téléphone parent (appui long sur la carte) et sont transmises au téléphone de l'enfant, qui les surveille lui-même.

## Menu parent

Sur l'écran d'accueil, **appuyer 5 fois rapidement sur l'heure**, puis saisir le code admin (créé au premier lancement).

- Ajouter / supprimer des contacts autorisés
- Changer le code admin
- Vérifier les mises à jour (installation automatique, sans confirmation)
- Ouvrir les Réglages pendant 10 min (Wi-Fi, volume, etc.)
- Désactiver définitivement le bridage (le téléphone redevient normal, sans réinitialisation)

## Installation sur le téléphone de l'enfant

1. Réinitialiser le téléphone aux paramètres d'usine (ou partir d'un téléphone neuf). **N'ajouter aucun compte Google ni Samsung.**
2. Sur le tout premier écran de bienvenue, **taper 6 fois au même endroit** de l'écran. Un lecteur de QR code s'ouvre (le téléphone peut d'abord demander de se connecter au Wi-Fi).
3. Scanner `QR_installation.png`.
4. Le téléphone télécharge l'appli depuis la dernière version publiée ici, la configure et termine l'installation.
5. Au premier démarrage : créer le **code admin**, puis ajouter les contacts via le menu parent.

> Le QR code pointe toujours vers la **dernière version** publiée (`releases/latest`) et vérifie la **signature** de l'APK, pas un fichier précis : il reste valable après chaque mise à jour.

## Compilation (GitHub Actions)

Chaque `push` sur `main` compile l'APK signé et publie une Release `vN` (N = numéro de build = `versionCode`).

La clé de signature est stockée **chiffrée** dans le dépôt (`app/release.jks.enc`, AES-256). Un seul secret est requis dans **Settings → Secrets and variables → Actions** : `KEYSTORE_PASSWORD` (mot de passe de la clé, qui sert aussi à la déchiffrer).

⚠️ **Conserver précieusement la clé de signature** (`TelEnfant-release.jks`). Sans elle, impossible de publier une mise à jour installable sur le téléphone : il faudrait réinitialiser et réinstaller.

Le dépôt doit être **public** pour que le téléphone puisse télécharger l'APK (installation et mises à jour). Il ne contient aucun secret.
