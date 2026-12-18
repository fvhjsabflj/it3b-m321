# M321 — Chat-App (Klasse IT3b)

Lernprojekt zum Modul **M321 Verteilte Systeme / Microservices**. Wir bauen gemeinsam eine
Chat-Anwendung aus mehreren Services, die über eine Message Queue miteinander reden und mit
docker-compose gestartet werden.

## Für Lernende: so startest du

1. Dieses Repository **forken** (Button «Fork» oben rechts).
2. Deinen Fork klonen:
   ```bash
   git clone https://github.com/<dein-benutzername>/it3b-m321.git
   cd it3b-m321
   ```
3. Voraussetzungen installieren: **Java 21**, **Maven**, **Docker Desktop**, **Git**.
4. Umgebungsvariablen anlegen und Stack starten:
   ```bash
   cp .env.example .env
   docker compose up -d --build
   ```
5. Chat-Oberfläche im Browser öffnen: **<http://localhost:8080>** (einziger offener Port).
   * Beim Öffnen erscheint das Login-Popup: einfach einen **Benutzernamen** eingeben (Passwort ist optional) und auf **Anmelden** klicken, danach links einen Raum wählen (z. B. **Allgemein**).
   * Für den Zwei-Fenster-Test einfach ein zweites Browserfenster auf `http://localhost:8080` öffnen und einen zweiten Namen eingeben.
6. Tests ausführen:
   * Backend (`batch-writer` & `chat-service`):
     ```bash
     mvn clean test
     ```
   * Chat-Oberfläche (`web-ui`, ohne `npm` / ohne `node_modules`):
     ```bash
     node --test web-ui/tests/chat.test.mjs
     ```

Alle Aufgaben werden in **deinem Fork** gelöst. Das Original-Repository bleibt die Referenz.

## Was gebaut wird

| Baustein | Technologie | Aufgabe |
|---|---|---|
| gateway + web-ui | nginx, HTML/CSS/JS | Einziger nach aussen offener Port (`8080`), liefert die Chat-Oberfläche aus und proxyt `/api/` und `/stream` ohne CORS |
| chat-service | Spring Boot 3, Java 21 | REST-API (`POST /api/messages`, `GET /api/messages`), verteilt über Fanout-Exchange und liefert Nachrichten live per SSE (`GET /stream`) |
| batch-writer | Spring Boot 3, Java 21 | Einziger Schreiber in die Datenbank, speichert Nachrichten gebündelt und idempotent aus `chat.persist` |
| keycloak | Keycloak | Login (OIDC) |
| rabbitmq | RabbitMQ | Message Queue zwischen den Services (`chat.persist`, `chat.dlq`, Fanout `chat.delivery`) |
| postgres | PostgreSQL | Speichert den Chat-Verlauf (Tabelle `message`) |
| Desktop-UI | JavaFX | Zweiter Client gegen dieselbe API |

Alles unterhalb des Gateways läuft in einem internen Docker-Netzwerk (`chat-net`) und ist von
aussen nicht erreichbar.

## Dokumente

- [`PLANUNG.md`](PLANUNG.md) — Stack, Architektur, Nachrichtenfluss, Datenmodell, offene Punkte.
- [`docs/spec-batch-writer.md`](docs/spec-batch-writer.md) & [`docs/plan-batch-writer.md`](docs/plan-batch-writer.md) — Spezifikation und Plan für den `batch-writer` (Bewertung 1).
- [`docs/spec-live-zustellung.md`](docs/spec-live-zustellung.md) & [`docs/plan-live-zustellung.md`](docs/plan-live-zustellung.md) — Spezifikation und Plan für die Live-Zustellung (Bewertung 2).
- [`docs/spec-chat-oberflaeche.md`](docs/spec-chat-oberflaeche.md) & [`docs/plan-chat-oberflaeche.md`](docs/plan-chat-oberflaeche.md) — Spezifikation und Plan für Chat-Oberfläche und Gateway (Bewertung 3).
- [`docs/design/2026-08-28-chat-app-architektur.html`](docs/design/2026-08-28-chat-app-architektur.html)
  — grafische Fassung der Architekturdiagramme, lokal im Browser öffnen (funktioniert ohne Internet).
- [`CLAUDE.md`](CLAUDE.md) — Codestil-Regeln für dieses Projekt. Gelten auch für dich.
- `docs/skizze-architektur.heic` — die Handskizze aus dem Unterricht, von der die Planung ausgeht.

## Stand

| Baustein | Status | Bemerkung |
|---|---|---|
| `postgres` + `db/01-schema.sql` | Umgesetzt | Tabelle `message` mit Primärschlüssel `id` und Index `idx_message_room_time` im Netz `chat-net` |
| `rabbitmq` | Umgesetzt | `chat.persist` (durable), `chat.dlq` (durable), Fanout-Exchange `chat.delivery` |
| `batch-writer` (Bewertung 1) | Umgesetzt & getestet | Consumer-Batching (500 / 200 ms, Prefetch 500), `@Transactional`, `ON CONFLICT (id) DO NOTHING`, Retry bei DB-Ausfall, Poison-Pill-Isolierung |
| `chat-service` (Bewertung 2) | Umgesetzt & getestet | `POST`/`GET /api/messages`, `GET /stream?roomId=...` (SSE), exklusive Instanz-Queues (`x-max-length: 980`, `prefetch: 20`), `Last-Event-ID`-Nachlieferung inkl. DB-Fallback |
| `gateway` + `web-ui` (Bewertung 3) | Umgesetzt & getestet | Einziger offener Port `8080`, nginx-Proxy mit `proxy_buffering off` für SSE, minimalistisches Light/Dark Web-UI mit Raumwechsel, Reconnect-Deduplizierung, XSS-Schutz und Fehlerbehandlung |
| `keycloak` | Offen | Geplant für späteren Schritt |
| Desktop-UI (JavaFX) | Offen | Geplant für späteren Schritt |
