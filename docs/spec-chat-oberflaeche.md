# Spezifikation: Chat-Oberflaeche & Gateway (Bewertung 3)

## 1. Zweck und Abgrenzung

### Zweck
Abgabe 3 macht die Chat-App im Browser benutzbar. Das **Gateway (`gateway/`, nginx)** ist der
einzige nach aussen geoeffnete Einstiegspunkt auf Port `8080`. Es liefert die minimalistische
Web-Oberflaeche (`web-ui/`) aus und leitet alle API- und SSE-Aufrufe intern im Docker-Netz
`chat-net` an den `chat-service` weiter.

### Technologie (in drei Saetzen)
Die Chat-Oberflaeche ist mit schlichtem **HTML5, CSS3 und reinem JavaScript (`web-ui/`)** gebaut
und kommt komplett ohne Build-Werkzeug, ohne `node_modules` und ohne externe CDNs aus. Dadurch ist
jede Zeile im Code-Review direkt lesbar und die Oberflaeche startet direkt im `gateway`-Container
(nginx) ohne zusaetzlichen Bau-Schritt. Fuer die automatisierten Frontend-Tests nutzen wir das in
Node.js eingebaute Test-Modul (`node --test`).

### Bewusst nicht Teil dieser Aufgabe
- Keycloak / OIDC-Authentifizierung
- Serverseitige Raumverwaltung / Mitgliedschaftspruefung (`POST /api/rooms`)
- JavaFX-Desktop-Client

## 2. Bildschirme (Skizzen)

### Bildschirm 1: Login-Popup (beim Oeffnen & Account-Wechsel)
```text
+--------------------------------------------+
|               [ 💬 Anmelden ]              |
|     [ Anmelden ]  |  [ Account erstellen ] |
|                                            |
|   Benutzername: [ pizzi                ]   |
|   Passwort (opt): [                    ]   |
|             [    Anmelden    ]             |
|   Gespeicherte Accounts: [pizzi] [alice]   |
+--------------------------------------------+
```

### Bildschirm 2: Chat-Oberflaeche (2-Spalten-Layout)
```text
+--------------------+---------------------------------------------+
| Nachrichten 🎨 ✎ ☾ | [AL] Allgemein  ● Verbunden (Live)   ↻ 📋 ⓘ |
+--------------------+---------------------------------------------+
| [●] pizzi       ⎋  |      [AL] alice                             |
| [🔍 Räume suchen ] |      +-----------------------------+        |
+--------------------+      | Hallo zusammen!       10:12 |        |
| > [AL] Allgemein   |      +-----------------------------+        |
|   [PM] Projekt M321|                 +-------------------------+ |
|   [OF] Off-Topic   |                 | Hi Alice!         10:13 | |
|                    |                 +-------------------------+ |
|                    | [Fehlerbanner nur bei Sendefehler (S7)]     |
|                    +---------------------------------------------+
|                    | [ Nachricht schreiben...      ] [ Senden ▶] |
+--------------------+---------------------------------------------+
```

## 3. Vertrag und Architektur (Same-Origin ueber Gateway)

Der Browser spricht ausschliesslich ueber **relative Pfade** mit `http://localhost:8080`:

| Pfad am Gateway (`:8080`) | Ziel | Zweck |
|---|---|---|
| `/` | statische Dateien aus `web-ui/` | HTML, CSS und JavaScript der Chat-Oberflaeche |
| `POST /api/messages` (und `/messages`) | `chat-service:8080` | Neue Nachricht senden (`{roomId, sender, text}` -> `202 Accepted`) |
| `GET /api/messages?roomId=<uuid>&limit=100` | `chat-service:8080` | Chronologischen Verlauf eines Raums laden (DB + In-Memory-Puffer) |
| `GET /stream?roomId=<uuid>` | `chat-service:8080` | Live-Nachrichten per Server-Sent Events (`text/event-stream`) |

**Warum kein CORS noetig ist (S1):**
Die Web-Oberflaeche, die REST-API und der SSE-Stream laufen ueber exakt dieselbe Herkunft
(`http://localhost:8080`). Damit ist die Same-Origin-Policy des Browsers automatisch erfuellt.

## 3. Verhalten (Normalfall und alle Fehlerfaelle)

### Proxy-Pufferung fuer SSE verhindern (`gateway/nginx.conf`)
Nginx puffert Antworten standardmaessig im Arbeitsspeicher, bevor sie an den Browser gehen.
Bei kurzen SSE-Events wuerde der Stream hinter dem Proxy haengen bleiben. Deshalb setzt
`location /stream` in `gateway/nginx.conf`:
- `proxy_buffering off;` und `add_header X-Accel-Buffering no;` (Events fliessen sofort durch)
- `proxy_http_version 1.1;` und `proxy_set_header Connection "";` (Keep-Alive ohne Buffering)
- `proxy_read_timeout 24h;` (verhindert Abbruch nach 60 s Stille)
- `resolver 127.0.0.11 valid=5s ipv6=off;` (loest `chat-service` nach Neustarts neu auf)

### Senden und Live-Empfang in mehreren Browserfenstern
Beim Klick auf **Senden** oder Druck auf **Enter** ruft `sendMessage()` in `web-ui/app.js`
`POST /api/messages` auf. Der `chat-service` publiziert an `chat.persist` (fuer `batch-writer` ->
PostgreSQL) und an den Fanout-Exchange `chat.delivery`. Alle geoeffneten Browserfenster im
selben Raum erhalten die Nachricht sofort ueber ihren SSE-Stream.

### Raumwechsel (S4)
Wechselt die Benutzerin in der Seitenleiste den Raum (`selectRoom(roomId)`), ruft
`openRoomStream(roomId)` zuerst `closeActiveStream()` auf. Dort schliesst `activeEventSource.close()`
die alte SSE-Verbindung sauber, bevor ein neuer `EventSource` fuer den neuen Raum geoeffnet wird.
So laufen keine alten Streams im Hintergrund weiter und keine Nachrichten aus alten Raeumen
vermischen sich mit dem neuen Raum.

### Neuverbindung nach Neustart ohne Doppelte (S5)
Wird `chat-service` neu gestartet, bricht die SSE-Verbindung ab (`eventSource.onerror` zeigt
«Verbindung unterbrochen – verbinde neu...»). Der Browser-`EventSource` verbindet sich automatisch
neu und sendet dabei den HTTP-Header `Last-Event-ID` mit der zuletzt empfangenen Nachrichten-ID.
Nach einem Neustart des `chat-service` greift zusaetzlich der lesende PostgreSQL-Fallback in
`RoomStreamRegistry` / `MessageHistoryRepository`, und beim `onopen` nach Unterbruch gleicht
`loadRoomHistory(roomId)` den Verlauf ab. In `web-ui/app.js` prueft `addMessageIfNew(room, message)`
mit `room.seenIds.has(message.id)`, sodass jede Nachricht garantiert nur **einmal** angezeigt wird.

### Fremder Text / XSS-Schutz, lange Nachrichten & leere Nachrichten (S6)
Alle Nachrichtentexte, Absendernamen und Raumnamen werden in `web-ui/app.js` (`createMessageElement`
und `renderRoomList`) per `document.createElement(...)` erzeugt und ausschliesslich ueber
**`.textContent`** eingesetzt — niemals ueber `.innerHTML`. Eingeschleuste Tags wie
`<script>alert(1)</script>` oder `<img src=x onerror=alert(1)>` werden sicher als reiner Text
dargestellt und nie ausgefuehrt. Lange Nachrichten ohne Leerzeichen (z. B. 2000 Zeichen) brechen
durch `min-width: 0` an `.message-group` und `overflow-wrap: anywhere; word-break: break-word` an
`.message-bubble` sauber um, ohne das Layout zu sprengen. Leere Nachrichten (`text.length === 0`)
werden in `sendMessage()` abgefangen und gar nicht erst abgesendet.

### Fehler beim Senden (S7)
In `sendMessage()` wird `messageInputEl.value = ""` **erst nach** erfolgreicher Server-Antwort
(`response.ok`) ausgefuehrt. Liefert `POST /api/messages` einen Fehler (z. B. `502`/`503` bei
gestopptem `chat-service`) oder schlaegt `fetch` wegen Netzwerkfehler fehl, bleibt der getippte
Text unveraendert im Eingabefeld stehen, und ein gut sichtbares Fehlerbanner informiert die
Benutzerin.

### Extras in der Oberflaeche
- **Einfaches lokales Login / Account-Wechsel:** Accounts (Benutzername, lokaler Passwort-Pruefwert,
  eigenes Profilbild) liegen lokal in `localStorage` (`m321_chat_accounts`), die aktive Tab-Sitzung
  in `sessionStorage` (`m321_chat_active_user`) — so koennen in zwei Browser-Tabs gleichzeitig zwei
  verschiedene Accounts angemeldet sein, ohne dass ein Account den anderen ueberschreibt. Beim
  Abmelden schliesst `closeActiveStream()` den SSE-Stream. Landet bewusst **nicht** in PostgreSQL
  (Platzhalter bis Keycloak folgt).
- **Design- & Farbschablonen-Menue (Vorlagen, eigene Farben, Schriftgroesse, Dichte):** Rein lokal
  im Browser (`localStorage` unter `m321_chat_design`) ueber CSS-Variablen umgesetzt; landet **nicht**
  in der Datenbank und wird nicht an andere Fenster gesendet.
- **Profilbild (Symbole, Initialen oder clientseitig auf 96×96 px komprimiertes Bild):** Rein lokal
  im Browser (`localStorage` unter `m321_chat_avatar`) gespeichert, um Performance und Datenbank-Vertrag
  nicht zu belasten; landet **nicht** in PostgreSQL.
- **Raumsuche & eigener Raum / UUID-Beitritt:** Raum-Metadaten lokal im Browser (`localStorage`);
  Nachrichten laufen normal ueber `chat-service` -> RabbitMQ -> `batch-writer` -> PostgreSQL und
  erreichen jedes andere Browserfenster mit derselben Raum-UUID.

## 4. Abnahmekriterien

| # | Kriterium | Pruefung |
|---|---|---|
| S1 | Einziger offener Port ist `8080` (`gateway`), kein CORS noetig | `docker compose ps` zeigt nur `0.0.0.0:8080->80/tcp`; Browser laedt `http://localhost:8080/` |
| S2 | Zwei Browserfenster im selben Raum sehen Nachrichten sofort live | Fenster 1 sendet, Fenster 2 zeigt Nachricht ohne Reload |
| S3 | Verlauf ueberlebt Browser-Reload | Seite neu laden -> `GET /api/messages` zeigt gespeicherte Nachrichten aus PostgreSQL |
| S4 | Raumwechsel schliesst alten Stream sauber | Raum wechseln -> `closeActiveStream()` beendet alten `EventSource`, keine Fremdnachrichten |
| S5 | `docker compose restart chat-service`: automatischer Reconnect ohne Doppelte | `chat-service` neu starten -> Status wechselt auf Verbunden, keine doppelten Nachrichten |
| S6 | XSS-Test: `<img src=x onerror=alert(1)>` wird als reiner Text angezeigt | Nachricht senden -> kein Alert, Text steht woertlich in der Blase |
| S7 | `chat-service` stoppen, Nachricht senden -> Fehlermeldung, Text bleibt im Eingabefeld | `docker compose stop chat-service` -> Senden klicken -> Eingabefeld behaelt Text |
