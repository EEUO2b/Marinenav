# MarineNav V3 — carte, pilote ST2000 et données NMEA

Application Android de navigation maritime qui fusionne l'ancienne **MarineNav** (carte MBTiles, routes, waypoints, traces)
et **Pilote ST2000** (contrôle du pilote Raymarine ST2000+ via la passerelle Wi-Fi NMEA/SeaTalk).

## Ce qui a changé

- **Une seule liaison** avec la passerelle du bateau (TCP ou UDP). Elle sert à la position sur la carte, au pilote et à l'affichage NMEA.
  Elle n'est ouverte que si quelque chose en a besoin : source de position = passerelle, panneau pilote ou NMEA ouvert, ou montre Garmin activée.
- **Panneau latéral à la demande** : deux icônes dans la barre de la carte ouvrent le panneau « Pilote automatique » et le panneau « Données NMEA ».
  - En **paysage** : le panneau prend environ 45 % de la largeur, à droite de la carte.
  - En **portrait** : il s'affiche sous la carte.
  - Fermé, la carte reprend tout l'écran.
  - Les deux sections peuvent être ouvertes ensemble (le panneau défile).
- **Pilote** : boussole à carte tournante (ou cap en grands chiffres), vitesse fond, Standby (immédiat), Auto / Track / Wind (avec confirmation), ±1° et ±10°.
  Les règles d'activation des boutons sont celles de l'appli pilote d'origine.
- **Données NMEA** : rose des vents (apparent / réel), vitesse fond, route fond, cap, températures de l'eau, position, état du pilote.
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
- La passerelle NMEA lit désormais aussi la position dans RMC **et** GGA, plus VTG, HDT/HDM/HDG, MWV/VWR/VWT et MTW.

## Valeurs par défaut de connexion

Reprises de l'appli pilote : `192.168.1.1`, port `2000`, **TCP**. (L'ancienne MarineNav utilisait `192.168.4.1`, `10110`, UDP.)
Les réglages déjà enregistrés sont conservés.

## Compiler

Projet **Views classiques** (pas de Jetpack Compose), Groovy DSL, Kotlin 1.9.24, AGP 8.5.2 : même socle que la MarineNav d'origine.

```
./gradlew assembleDebug
./gradlew test
```

APK : `app/build/outputs/apk/debug/`. JDK 17 et SDK Android 34 requis.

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
  InstrumentViews.kt       boussole et rose des vents (Canvas)
  PilotPalette.kt          couleurs clair/sombre et choix du thème
  PhoneGps.kt              GPS interne du téléphone
  GarminBridge.kt          pont Bluetooth vers la montre Garmin
  AppPrefs.kt / SettingsActivity.kt   réglages
  (RouteStore, TrackStore, WaypointStore, ChartStore, AutoRouter, MbtilesInfo, GpxWriter : inchangés)
```
