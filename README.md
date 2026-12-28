# MarineNav V3 — carte, pilote ST2000 et données NMEA

Application Android de navigation maritime qui fusionne l'ancienne **MarineNav** (carte MBTiles, routes, waypoints, traces)
et **Pilote ST2000** (contrôle du pilote Raymarine ST2000+ via la passerelle Wi-Fi NMEA/SeaTalk).

## Fonctionnalités

- **Carte marine hors-ligne** : cartes MBTiles locales (plusieurs cartes superposables avec ordre de priorité), zoom au geste (pinch), recentrage sur le bateau.
- **Position du bateau** : GPS interne du téléphone **ou** passerelle NMEA Wi-Fi (TCP/UDP) — une seule liaison, ouverte seulement si nécessaire.
- **Routes, waypoints, traces** : création sur la carte (appui long), routes automatiques, traces GPX ; **échange GPX** export/import entre deux applis (téléphone/tablette, stable/beta).
- **Mode navigation** : la carte suit le bateau, bandeau personnalisable (vitesse, VMC, distances/temps restants, ETA), flèche de cap et ligne vers le prochain waypoint.
- **Cibles AIS** : triangles orientés sur la carte avec fiche détaillée au toucher (MMSI, route, vitesse, destination…).
- **Pilote automatique ST2000+** : panneau latéral avec boussole, Standby / Auto / Track / Wind, ±1° / ±10°, virement de bord ; guidage de la route active en mode navigation (cap à tenir, XTE avec visu « autoroute »).
- **Données NMEA** : volet personnalisable (vitesse, route, cap, vents apparent/réel + rose des vents, température de l'eau, **profondeur**, position, état du pilote) + journal des trames.
- **Profondeur sur la carte** : pastille au-dessus du bouton MOB (option dans Réglages > Affichage).
- **Montre Garmin** : commandes du pilote et affichage des données depuis la montre (PiloteWatch).
- **MOB (Man Over Board)** : bouton d'urgence rouge sur la carte (appui court = MOB, appui long = annulation), commande MOB depuis la montre, **MOB automatique** sur perte d'un périphérique Bluetooth choisi (délai réglable) ; position marquée sur la carte avec distance/relèvement, **alarme sonore** et **SMS de détresse** avec position GPS en option (Réglages > MOB).
- **Alarme de mouillage** : surveillance du rayon d'ancre avec alarme sonore + SMS/e-mail d'alerte.
- **Mode démo** : bateau et pilote simulés pour tester sans équipement.

## Ce qui a changé

- **Une seule liaison** avec la passerelle du bateau (TCP ou UDP). Elle sert à la position sur la carte, au pilote et à l'affichage NMEA.
  Elle n'est ouverte que si quelque chose en a besoin : source de position = passerelle, panneau pilote ou NMEA ouvert, ou montre Garmin activée.
- **Panneau latéral à la demande** : deux icônes dans la barre de la carte ouvrent le panneau « Pilote automatique » et le panneau « Données NMEA ». Dans **Réglages > Affichage**, tu choisis les éléments du volet NMEA (vitesse/route/cap, vents, température, **profondeur**, **écart de route XTE + visu autoroute**, position, pilote, rose des vents).
  - En **paysage** : le panneau prend environ 45 % de la largeur, à droite de la carte.
  - En **portrait** : il s'affiche sous la carte.
  - Fermé, la carte reprend tout l'écran.
  - Les deux sections peuvent être ouvertes ensemble (le panneau défile).
- **Pilote** : boussole à carte tournante (ou cap en grands chiffres), vitesse fond, Standby (immédiat), Auto / Track / Wind (avec confirmation), ±1° et ±10°.
  Les règles d'activation des boutons sont celles de l'appli pilote d'origine.
  En **mode navigation**, le panneau affiche en plus le **guidage de la route active** : cap à tenir vers le prochain waypoint (gisement vrai), distance jusqu'au waypoint visé et distance restante jusqu'à la destination. L'écart de route (XTE) est dans le volet **Données NMEA** (ligne optionnelle + visualisation « autoroute » : voie au centre, curseur décalé à gauche/droite selon le XTE, pleine échelle 0,5 NM).)
- **Données NMEA** : rose des vents (apparent / réel), vitesse fond, route fond, cap, températures de l'eau, **profondeur (sondeur, phrases DBT/DPT)**, position, état du pilote.
- **Profondeur sur la carte** : une pastille affiche la profondeur du sondeur au-dessus du bouton MOB (mesure de moins de 30 s) ; option « Afficher la profondeur au-dessus du bouton MOB » dans **Réglages > Affichage** pour la masquer.
  Bouton « Trames » : journal des trames reçues / envoyées et envoi d'une trame de test.
- La séparation carte | panneau se fait glisser au doigt pour agrandir ou réduire le panneau (proportion mémorisée séparément en paysage et en portrait).
- **Mode navigation** : la carte se centre sur la position du bateau et le suit. Faire glisser ou zoomer la carte suspend le suivi 15 s ; il reprend seul, ou tout de suite avec « Position GPS ».
- **Flèche de cap** (mode navigation) : une flèche orange part du bateau dans la direction de son cap, avec le cap en degrés au bout. Une ligne pointillée violette va du bateau au prochain waypoint : si la flèche est dans son prolongement, le cap est bon.
  Le cap vient du compas (pilote ou NMEA) s'il est reçu, sinon de la route fond du GPS tant que le bateau avance (au moins 0,5 nd).
- **Mode démo** (menu ⋮ > « Mode démo ») : un bateau et un pilote ST2000 simulés remplacent la passerelle. Il alimente les panneaux, la carte (le bateau part du centre de la carte affichée), le mode navigation et la montre Garmin. Les commandes du pilote, depuis le panneau ou depuis la montre, agissent sur le pilote simulé (Standby, Auto, Wind, Track, ±1°, ±10°, virement de bord de 90°). Un bandeau orange « MODE DÉMO » reste affiché sur la carte. Le mode démo n'est jamais mémorisé : il est toujours coupé au lancement de l'appli, et aucune trame n'est envoyée sur le réseau.
  Pour tester la montre : activer « Montre Garmin » dans les réglages, lancer PiloteWatch sur la montre, puis démarrer le mode démo. Le panneau pilote affiche l'état de la montre et la dernière commande reçue ; le journal (Données NMEA > Trames) liste chaque commande reçue de la montre (« Montre -> Auto », « Montre -> Virement 90° Bâbord »). Sur la montre, SELECT ouvre le menu Pilote (Standby/Auto/Wind/±1°/±10°), MENU ouvre le menu Virement (Standby/Auto/Wind/90° Bâbord/90° Tribord) ; Wind et les virements demandent une confirmation.
  Un virement de bord envoie 9 commandes de 10° à la suite (≈150 ms d'écart) : il n'existe pas de commande SeaTalk native confirmée pour un virement direct en un seul envoi. N'importe quelle autre commande envoyée entretemps (panneau ou montre) arrête la suite immédiatement.
- Les appuis dans le panneau ne sont jamais retenus par le masquage automatique de la barre de la carte (une commande ne se perd pas).
- L'écran reste allumé tant que le panneau pilote est ouvert.
- **Réglages** : connexion (adresse, port, TCP/UDP, port d'écoute UDP), thème Auto/Clair/Sombre, boussole, tailles, messages de diagnostic, montre Garmin.
- **Réglages > Navigation** : choix de l'icône du bateau sur la carte — voile (icône de base), voilier ou bateau à moteur (la rotation suit toujours le cap) —, **éléments du bandeau de navigation** (3 max : vitesse, **vitesse de rapprochement vers le WP (VMC)**, temps/dist. prochain WP, temps/dist. arrivée, ETA) — et **taille du bandeau de navigation** (70–200 %).
- La passerelle NMEA lit désormais aussi la position dans RMC **et** GGA, plus VTG, HDT/HDM/HDG, MWV/VWR/VWT, MTW et DBT/DPT (profondeur).
- **Cibles AIS** (phrases `!AIVDM` / `!AIVDO` reçues de la passerelle) : chaque navire est affiché sur la carte sous forme de **triangle orienté** dans sa direction (cap vrai, sinon route fond), avec son nom à côté quand il est connu ; gris quand il est à l'ancre ou amarré. Un **appui sur le triangle** ouvre sa fiche : MMSI, position, indicatif, type de navire, route et vitesse, cap, état de navigation, destination, dimensions, tirant d'eau et ancienneté de la position. Les cibles sans message depuis 5 minutes disparaissent. En **mode démo**, deux cibles fictives (un cargo et un voilier à l'ancre) permettent de tester l'affichage.
- **MOB (Man Over Board)** : bouton d'urgence rouge sur la carte (appui court = MOB à la position actuelle, appui long = annulation), commande **MOB depuis la montre Garmin**, et **MOB automatique** après la perte du signal d'un périphérique Bluetooth choisi dans **Réglages > MOB** (délai réglable 5–280 s ; la reconnexion du périphérique avant la fin du délai annule le déclenchement). La position MOB est marquée sur la carte (icône + ligne pointillée vers le bateau) avec la distance et le relèvement affichés en haut de l'écran, jusqu'à annulation. En option dans **Réglages > MOB** : **alarme sonore** en boucle jusqu'à annulation, et **SMS de détresse automatique** avec la position GPS (permission SEND_SMS demandée au déclenchement).
- **Échange GPX entre deux applis** (Réglages > Carte marine : « Exporter waypoints, routes et traces (GPX) » / « Importer un fichier GPX ») : l'export écrit tous les waypoints, routes et traces sauvegardés dans un fichier GPX standard, à l'emplacement choisi via le sélecteur de fichiers (Téléchargements, carte SD, cloud…) ; l'import relit ce fichier (y compris ceux produits par d'autres applis GPS) et recrée waypoints, routes et traces — horodatages des traces compris — un nom déjà existant étant mis à jour. Permet de transférer WP, routes et traces entre MarineNav et Marinavbeta, ou entre téléphone et tablette, sans compte ni réseau.

## Valeurs par défaut de connexion

Reprises de l'appli pilote : `192.168.1.1`, port `2000`, **TCP**. (L'ancienne MarineNav utilisait `192.168.4.1`, `10110`, UDP.)
Les réglages déjà enregistrés sont conservés.

## Marinavbeta — bêta installable À CÔTÉ de MarineNav

Le projet produit **deux applications** à partir du même code (product flavors) :

| Variante | ID d'application | Nom affiché | Signature |
|----------|------------------|-------------|-----------|
| `stable` | `com.figo.marinenav` | MarineNav | clé de release habituelle (`release-key.jks`) |
| `beta` | `com.figo.marinenav.beta` | Marinavbeta | `beta-key.jks` si présent, sinon keystore de débogage |

L'ID d'application différent suffit pour installer les deux applis **en même temps**,
chacune avec ses propres réglages, cartes, routes et traces. Les signatures sont
aussi distinctes.

Pour une clé de signature beta dédiée et permanente (recommandé) :

```
keytool -genkeypair -v -keystore app/beta-key.jks -alias marinavbeta -keyalg RSA -keysize 2048 -validity 10000
```

Mots de passe attendus par `app/build.gradle` : `marinavbeta` (modifiables dans le
bloc `signingConfigs.beta`). Sans `beta-key.jks`, la variante beta est signée avec
le keystore de débogage (`~/.android/debug.keystore`) — différent de la clé de
release, donc les deux applis cohabitent aussi. `beta-key.jks` et `release-key.jks`
ne sont **pas versionnés** : ces clés privées doivent rester en local.

## Compiler

Projet **Views classiques** (pas de Jetpack Compose), Groovy DSL, Kotlin 1.9.24, AGP 8.5.2 : même socle que la MarineNav d'origine.

```
./gradlew assembleStableDebug     # MarineNav   (debug)
./gradlew assembleBetaDebug       # Marinavbeta (debug)
./gradlew assembleStableRelease   # MarineNav   (release, APK non signé : signer avec release-key.jks)
./gradlew assembleBetaRelease     # Marinavbeta (release, signée automatiquement avec la clé beta)
./gradlew test
```

APK : `app/build/outputs/apk/<variante>/<type>/`. JDK 17 et SDK Android 34 requis.

Après un premier `git clone` :
- `chmod +x gradlew` (le bit exécutable n'est pas conservé par Git via cette importation) ;
- `gradle/wrapper/gradle-wrapper.jar` n'est pas dans ce dépôt (fichier binaire) : le copier
  depuis le dossier d'origine, ou le régénérer avec `gradle wrapper`.

## À vérifier au premier essai

- Le **pont Garmin** (`GarminBridge.kt`) est repris tel quel de l'appli pilote et n'a jamais été compilé ici : si une erreur apparaît, elle sera dans ce fichier.
- Le décodage du vent SeaTalk brut (datagrammes 10/11) reste « best-effort », comme dans l'appli d'origine.
- Le mode **Wind** (`86 11 23 DC`) est à valider sur ton ST2000+.
- Le **Track** ne fonctionne que si des données de navigation (datagramme 85) circulent sur le bus SeaTalk : MarineNav n'en envoie pas encore.

## Structure

```
app/src/main/java/com/figo/marinenav/
  MainActivity.kt          carte, menus, bateau sur la carte, ouverture des panneaux
  SidePanelController.kt   panneau latéral : pilote + données NMEA + journal des trames
  PilotViewModel.kt        liaison passerelle, décodage NMEA/SeaTalk, envoi des commandes, GPS du téléphone, Garmin
  Nmea.kt / SeaTalk.kt     décodage des phrases NMEA 0183 et des datagrammes SeaTalk
  Ais.kt                   décodage des phrases AIS (!AIVDM/!AIVDO) : cibles suivies
  AisTargetsOverlay.kt     triangles orientés des cibles AIS dessinés sur la carte
  InstrumentViews.kt       boussole et rose des vents (Canvas)
  PilotPalette.kt          couleurs clair/sombre et choix du thème
  PhoneGps.kt              GPS interne du téléphone
  GarminBridge.kt          pont Bluetooth vers la montre Garmin
  MobManager.kt            MOB : bouton d'urgence, commande montre, MOB auto sur perte Bluetooth
  GpxExchange.kt           échange GPX (export/import waypoints + routes + traces) entre deux installations
  TrackStore.kt / GpxWriter.kt   traces GPX : liste, renommage, écriture de fichier
  AppPrefs.kt / SettingsActivity.kt   réglages
  (RouteStore, WaypointStore, ChartStore, AutoRouter, MbtilesInfo : inchangés)

app/src/beta/res/values/strings.xml   label « Marinavbeta » (variante beta uniquement)
```
