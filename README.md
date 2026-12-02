# MP3-Aufnahme

Android-App, die den **Ton des Handys** (z. B. ein laufendes Video) direkt als **MP3** aufnimmt – ohne Mikrofon.

- Aufnahme startet erst, wenn wirklich Ton kommt (keine Stille am Anfang)
- Auto-Stopp bei Stille, Stille am Ende wird abgeschnitten
- Läuft im Hintergrund weiter, Steuerung über Benachrichtigung und Kachel im Kontrollzentrum
- Qualität 128 / 192 / 320 kbps, Stereo oder Mono
- Dateien liegen in **Musik › MP3-Aufnahmen**

**Installieren:** Rechts unter „Releases“ die neueste Version öffnen und `MP3-Aufnahme-….apk` herunterladen.
Android fragt einmal, ob der Browser „unbekannte Apps“ installieren darf – erlauben.

Die APK wird bei jeder Änderung automatisch von GitHub gebaut (siehe „Aktionen“).

MP3-Kodierung: [LAME](https://lame.sourceforge.io) 3.100 (LGPL), Quelltext in `app/src/main/cpp/lame`.
