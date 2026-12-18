# Umsetzungsplan: Chat-Oberflaeche & Gateway (Bewertung 3)

Jeder Schritt baut auf dem vorherigen auf, enthaelt eine klare Pruefung und wird sauber dokumentiert.

## Schritt 1: Lesenden Verlaufsendpunkt (`GET /api/messages`) und DB-Fallback im `chat-service` ergaenzen
* **Ziel:** Der `chat-service` liefert gespeicherte Nachrichten eines Raums per `GET /api/messages?roomId=...` aus PostgreSQL (zusammen mit dem Live-Puffer) und nutzt PostgreSQL als fehlertoleranten Fallback fuer `Last-Event-ID` nach einem Neustart (S5), ohne jemals selbst in die DB zu schreiben.
* **Warum an dieser Stelle:** Die Web-Oberflaeche braucht beim Oeffnen, Raumwechsel und nach einem Reload den bisherigen Verlauf, waehrend Bewertung 2 S5 (ohne Postgres) weiterhin stabil laufen muss.
* **KI-Auftrag im Wortlaut:** "Ergaenze im chat-service ein reines Lese-Repository MessageHistoryRepository mit fehlertolerantem PostgreSQL-Zugriff, den Endpunkt GET /api/messages im MessageController und den Last-Event-ID-Fallback in RoomStreamRegistry."
* **Test:** `mvn clean test` prueft `GET /api/messages`, Limit-Validierung und alle bestehenden Bewertung-1/2-Tests.
* **Geprüft und korrigiert:** `hikari.initialization-fail-timeout: -1` und kurzes `connection-timeout: 1500` gesetzt, damit der `chat-service` auch bei gestopptem PostgreSQL sofort startet und live ausliefert.

## Schritt 2: Reverse Proxy `gateway/` (nginx) konfigurieren
* **Ziel:** Ein nginx-Gateway unter `gateway/` erstellen, das als einziger Dienst Port `8080` nach aussen oeffnet, `/` aus `web-ui/` ausliefert und `/api/`, `/messages` sowie `/stream` intern an `chat-service:8080` weiterleitet — mit `proxy_buffering off` fuer SSE und Docker-DNS-Resolver fuer Neustarts.
* **Warum an dieser Stelle:** Ohne das Gateway waere der `chat-service` aus dem Browser nicht erreichbar oder benoetigte CORS-Header.
* **KI-Auftrag im Wortlaut:** "Erstelle gateway/nginx.conf und gateway/Dockerfile fuer ein nginx-Gateway auf Port 80 (Host 8080), das web-ui/ ausliefert, /api/ und /stream an chat-service weiterleitet und SSE-Pufferung abschaltet."
* **Test:** `curl -i http://localhost:8080/` liefert HTTP 200; `curl -N http://localhost:8080/stream?roomId=...` liefert Events sofort ohne Verzoegerung.
* **Geprüft und korrigiert:** `resolver 127.0.0.11 valid=5s ipv6=off` und `proxy_read_timeout 24h` ergaenzt, damit ein Neustart des `chat-service` (S5) keine veraltete Container-IP verursacht und stille Streams offen bleiben.

## Schritt 3: Minimalistische Web-Oberflaeche in `web-ui/` bauen
* **Ziel:** Das gewuenschte minimalistische 2-Spalten-Layout (Hell-/Dunkelmodus, Raum-Seitenleiste, Suche, Raum-Modal, Chat-Blasen) ohne externe CDN-Abhaengigkeiten umsetzen und vollstaendig an `/api/messages` und `/stream` anbinden (inkl. `closeActiveStream()` bei Raumwechsel S4, `seenIds`-Duplikatschutz S5, `.textContent`-XSS-Schutz S6 und Text-Erhalt bei Sendefehler S7).
* **Warum an dieser Stelle:** Baut direkt auf dem lauffaehigen Gateway und den Endpunkten aus Schritt 1 und 2 auf.
* **KI-Auftrag im Wortlaut:** "Implementiere web-ui/index.html, web-ui/styles.css und web-ui/app.js im minimalistischen Light/Dark-Design ohne CDN, angebunden an /api/messages und /stream mit Raumwechsel-Cleanup, Reconnect-Deduplizierung, textContent-XSS-Schutz und Fehlerbehandlung beim Senden."
* **Test:** Live-Pruefung im Docker-Stack fuer S1 bis S7 (Gateway, Live-Zustellung, Verlauf, Raumwechsel, Neustart-Reconnect, XSS-Payload, Sendefehler bei gestopptem `chat-service`).
* **Geprüft und korrigiert:** Statt `innerHTML` aus dem ersten HTML-Entwurf wird konsequent `document.createElement` + `.textContent` genutzt, damit XSS (S6) ausgeschlossen ist; alle externen CDN-Links wurden durch lokales `styles.css` ersetzt.

## Schritt 4: Integration in `docker-compose.yaml`, Dokumentation und Gesamttest
* **Ziel:** `gateway` als einzigen Dienst mit `ports: ["8080:80"]` in `docker-compose.yaml` aufnehmen, `README.md`, `.env.example`, Spezifikation und Plan nachfuehren und sowohl `mvn clean test` als auch den kompletten Docker-Stack durchtesten.
* **Warum an dieser Stelle:** Stellt sicher, dass ein frischer Klon mit `cp .env.example .env && docker compose up -d --build` sofort stabil laeuft und alle bisherigen Bewertung-1/2-Szenarien weiterhin gruen sind.
* **KI-Auftrag im Wortlaut:** "Binde gateway in docker-compose.yaml ein, aktualisiere .env.example und README.md und verifiziere alle Tests und Live-Szenarien."
* **Test:** `mvn clean test` gruen; `docker compose up -d --build` startet alle 5 Dienste, nur Port `8080` ist offen, alle Szenarien S1–S7 bestehen.
* **Geprüft und korrigiert:** Vollstaendiger Durchlauf ueber Maven-Tests (inkl. Testcontainers) und Live-Docker-End-to-End-Pruefung bestaetigt.
