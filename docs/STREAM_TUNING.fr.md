# Réglage du stream pour le GP520 en Wi-Fi

Statut : implémenté le 2026-10-31 ; mesuré sur émulateur, GP520 NOT_TESTED.

## Cible

- BenQ GP520 : DLP 3840×2160 natif (XPR), 60 Hz, HDR10/HDR10+/HLG, Wi-Fi 6,
  Google TV sous Android 11 (API 30). BenQ annonce 17,9 ms d'input lag en
  1080p60 et 4K60, obtenus avec le préréglage d'image **Jeu** et **Game Boost**.
- Réseau : le stream passera surtout par le Wi-Fi.
- FAIT : le Remote Play PS5 plafonne à 1080p60 ; le projecteur met à l'échelle en 4K.

## Ce que fait GPSx

| Domaine | Changement | Pourquoi |
|---|---|---|
| Moteur natif | Pylux construit en `RelWithDebInfo` (`-O2`) au lieu du build debug `-O0`, puis strippé | Déchiffrement, FEC et Opus tournent en logiciel sur le chemin de réception |
| Journalisation | Lignes `DEBUG` par paquet supprimées sauf journalisation verbeuse | Journaliser chaque paquet coûte du CPU au thread de réception |
| Décodeur | `low-latency`, `priority=0` et clés basse latence Qualcomm/MediaTek/Exynos, avec nouvel essai sans elles en cas de refus | Demander au décodeur de sortir chaque image immédiatement |
| Wi-Fi | Verrou `WIFI_MODE_FULL_LOW_LATENCY` (API 29+, high-perf avant) tenu seulement pendant une session | L'économie d'énergie Wi-Fi ajoute des dizaines de ms de gigue |
| Affichage | `preferMinimalPostProcessing` (API 30) et écran maintenu allumé pendant le stream | Demander le mode jeu de l'écran |
| Fréquence | `Surface.setFrameRate(60, FIXED_SOURCE)` (API 30) | Garder l'écran à 60 Hz sans conversion saccadée |
| Codec | Auto préfère HEVC matériel en 1080p60 à froid, H.264 sur émulateur | Voir les conditions de repli ci-dessous |
| Mesures | FPS, débit, RTT, pertes, images perdues et état du son réels affichés pendant le stream | Diagnostiquer le Wi-Fi à l'écran |
| Audio | AAudio, puis OpenSL ES si AAudio s'ouvre sans jamais demander de son pendant 1,5 s (ou OpenSL ES forcé dans les Paramètres) ; flux Oboe partagé (basse latence, puis défaut), usage Jeu, rouvert après un changement de sortie comme une barre de son Bluetooth qui se (re)connecte ; compteurs underflow/overflow/réouverture dans les rapports | Le moteur d'origine ne rouvrait jamais un flux déconnecté et demandait le mode exclusif, absent en Bluetooth A2DP |

## Réglages du propriétaire sur le GP520

- Mode d'image **Jeu** et **Game Boost** activés. On ignore (UNKNOWN) si
  l'indication Android de post-traitement minimal bascule seule le Google TV
  intégré en mode Jeu ; réglez-le donc à la main.
- Préférer le Wi-Fi 5 GHz ou 6 GHz, la PS5 en Ethernet sur la box si possible,
  et le projecteur en vue directe du point d'accès.

## Avant/après (2026-10-31, émulateur Google TV API 36 x86_64, écran d'accueil réel de la PS5)

| Mesure | Moteur debug | Moteur optimisé |
|---|---|---|
| Lignes de journal moteur, stream de 60 s | 1 225 | 287 (−77 %) |
| CPU des threads décodeur (3 × 10 s) | 47,1–48,2 % | 46,3–47,1 % |
| CPU moteur + app (3 × 10 s) | 17,9–18,5 % | 17,1–18,5 % |
| FPS / pertes / images perdues | 60 / 0 % / 0 | 60 / 0 % / 0 |
| Indications basse latence du décodeur | non demandées | acceptées (`AMediaCodec configured with low-latency hints`) |

- FAIT : l'écran d'accueil ne streame qu'à 0,1–0,3 Mbit/s ; le moteur avait peu
  de travail et les écarts CPU restent dans le bruit d'une mesure à l'autre.
  Aucune amélioration CPU n'est revendiquée. Le build `-O2` compte en jeu, vers
  15 Mbit/s, ce qui n'a pas été mesuré.
- FAIT : sur l'émulateur, les threads « décodeur » font un décodage émulé par
  l'hôte ; sur le GP520, ce travail revient au décodeur matériel.
- FAIT : le RTT de l'émulateur (26–155 ms) reflète son NAT, pas le Wi-Fi.
- UNKNOWN : latence, support basse latence du décodeur, bascule en mode Jeu et
  thermique du GP520 tant que le gate physique reste fermé.

## Réglages console et limites du diagnostic

FACT — Les réglages PS5 persistent. Le mode Auto démarre à 15 Mbit/s sans historique. Dans les 24 h, il peut utiliser les 30 à 120 dernières mesures après les cinq premières secondes, par type de réseau (Wi-Fi ou Ethernet). Aucun nom de réseau n’est conservé. Deux réseaux Wi-Fi peuvent donc partager le même conseil. Une anomalie réseau conduit à 720p60 à 10 Mbit/s, une anomalie vidéo à H.264 si le codec est automatique. Les choix explicites de qualité priment sur ces conseils. H.265 nécessite un décodeur matériel déclaré. Le cloud conserve son profil et son tampon de 40 ms.

HYPOTHÈSE — Le diagnostic classe le réseau en premier si au moins 20 % des mesures ont une perte ≥ 1 % ou un RTT ≥ 50 ms, ou si les écarts de RTT ≥ 15 ms atteignent ce seuil. La vidéo est suspectée si le décodage atteint 16,67 ms ou la file quatre unités sur au moins 20 % des mesures, ou en cas de retard répété. Les écarts de RTT ne mesurent pas la gigue paquet par paquet. Ces seuils restent à calibrer. La sonde TCP indépendante commence après deux secondes et attend dix secondes entre essais. Une sonde expirée reste absente. La latence de décodage est lissée. La valeur d’entrée locale s’arrête au retour de la soumission native.

FACT — Une session console en codec Auto sans aucune image présentée peut se reconnecter une fois en H.264 après dix mesures HEVC consécutives avec Surface valide et données mises en file. La reconnexion interrompt le flux. Aucun changement de débit à chaud. Les débits 20, 25 et 30 Mbit/s et le tampon de 25 ms sont expérimentaux. La cible audio est réglable à 25, 40, 60 ou 80 ms. Le niveau mesuré avant lecture exclut la latence Bluetooth. Les anciens moteurs sans ces compteurs affichent une valeur absente. Reconstruire Pylux avec le correctif courant avant de distribuer.

## Manettes

FACT — Les boutons Xbox A/B/X/Y correspondent à Croix/Rond/Carré/Triangle. View et Menu correspondent à Créer et Options. Partage commande le clic tactile si Android le transmet comme MEDIA_RECORD. Le réglage Xbox inverse View et Partage. Le pavé Sony accepte deux contacts quand Android fournit une source tactile et ses plages. Les zones mortes de 0 à 25 % concernent les sticks en streaming et rétro, jusqu’à déconnexion. Les vibrations simplifiées sont désactivées par défaut et ciblent la dernière manette active. Remote Play fusionne les manettes pour un joueur. Le rétro attribue des ports séparés.

UNKNOWN — Les boutons réservés par Android, le pavé, les vibrations et les variantes de pilotes doivent être essayés en USB et Bluetooth sur les deux familles. Les gâchettes adaptatives, le gyroscope et le retour haptique haute fidélité ne sont pas implémentés. Aucune validation physique du GP520 dans cette série.

## Mesures hors ligne du 21 décembre 2026

FACT — Sur l’émulateur Google TV API 36 x86_64, le rejeu de 30 lots de 1 000 entrées après cinq lots de chauffe passe de 3 131 à 2 294 ns par entrée en médiane et de 8 657 à 8 748 ns au P95. Six appels JNI deviennent deux. Le P95 ne montre pas de gain. Recherche JVM sur 50 000 titres synthétiques, même requête « mega » et même chauffe, médiane de 38,5 à 6,3 ms et P95 de 57,2 à 11,1 ms. Construction de l’index de 55 à 200 ms, déplacée hors du fil principal. Un seul passage comparatif. Ces chiffres ne prédisent ni la latence de jeu ni les performances du GP520.

## 0.3.0 · Utilisation et diagnostic

FACT — En plein écran, Retour ou Menu ouvre les commandes rapides. Sur manette, utilisez Créer + Options, ou View + Menu avec le réglage Xbox par défaut. L’ouverture remet les entrées à zéro. La partie continue. Reprendre ferme le panneau et Quitter arrête la session. Le tampon modifié en jeu ne vaut que pour la session. Un remplissage ou un retrait de son peut être audible.

FACT — Dans Manettes, sélectionnez Tester et calibrer. Utilisez la télécommande pendant la capture. Lâchez les sticks pendant trois secondes. Sans cinq mesures distinctes couvrant au moins 500 ms, ou si un axe dépasse 20 %, le réglage reste inchangé. Le seuil proposé ajoute un point au maximum observé arrondi au supérieur. Les échanges des quatre touches de façade et la zone morte sont propres à la connexion. Sur Xbox, maintenez le bouton affecté au clic tactile et déplacez le stick droit pour simuler un geste.

FACT — Le bilan est calculé sur au plus 120 échantillons récents. Il faut au moins 30 mesures après chauffe et des images présentées. Il apparaît dans Réglages PS5 et Diagnostics. Le conseil de débit concerne la prochaine session. La reconnexion, désactivée par défaut, ne vise que la console locale après perte réseau observée dans les 15 dernières secondes et erreur de transport compatible. GPSx attend jusqu’à 20 secondes le même type de réseau, une Surface et le port de la console. Une tentative sans réveil, annulable par Retour. Le type de réseau ne garantit pas la même borne Wi-Fi. Le cloud et les arrêts explicites sont exclus.

### Compte PlayStation Plus

FACT — Un nouveau compte est enregistré dans le stockage chiffré uniquement après réception d’un catalogue structuré depuis le moteur. Un catalogue vide valide suffit. Ce contrôle ne confirme pas l’abonnement ni la possibilité de lancer un titre. Une réponse invalide ne remplace pas le compte enregistré. Après une erreur, réessayez avec le compte existant ou reconnectez-vous. Une erreur explicite d’autorisation pendant la réservation rouvre la connexion. Un simple 401 lors de la libération d’une ancienne partie ne suffit pas.

Le transfert local existant passe en HTTP clair. Utilisez uniquement un réseau privé de confiance. Le relais externe reçoit le secret et exige une confirmation distincte. La saisie manuelle est masquée. Les codes expirent après dix minutes au maximum. Retour ou le passage en arrière-plan ferme la saisie et le serveur local. Les captures Android sont bloquées pendant l’écran de connexion. Aucun mot de passe PlayStation ne doit être saisi dans GPSx.

### Vérification hors ligne

FACT — Tests du 21 décembre 2026 sur émulateur Google TV API 36 x86_64 en mode avion. Le rejeu synthétique de la logique audio avec une source régulière à 48 kHz, blocs de 5 ms, quatre séries de 120 000 appels, conserve 40 ms avec la cible fixe. Le nouveau réglage suit 40, 80 puis 25 ms, sans sous-alimentation comptabilisée. Le remplissage peut produire du silence. Rejeu également exécuté sous ASan. Aucun gain de latence revendiqué.

UNKNOWN — Aucune authentification Sony réelle, session PS5, mesure GP520, manette physique ou liaison Bluetooth testée pour cette version. Les valeurs de batterie et les axes dépendent du pilote.
