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
5. Tests für alle Module im Wurzelverzeichnis ausführen:
   ```bash
   mvn clean test
   ```

Alle Aufgaben werden in **deinem Fork** gelöst. Das Original-Repository bleibt die Referenz.

## Was gebaut wird

| Baustein | Technologie | Aufgabe |
|---|---|---|
| chat-service | Spring Boot 3, Java 21 | REST-API (`POST /messages`), verteilt über Fanout-Exchange und liefert Nachrichten live per SSE (`GET /stream`) |
| batch-writer | Spring Boot 3, Java 21 | Einziger Schreiber in die Datenbank, speichert Nachrichten gebündelt und idempotent aus `chat.persist` |
| gateway | nginx | Einziger nach aussen offener Port, Reverse Proxy |
| keycloak | Keycloak | Login (OIDC) |
| rabbitmq | RabbitMQ | Message Queue zwischen den Services (`chat.persist`, `chat.dlq`, Fanout `chat.delivery`) |
| postgres | PostgreSQL | Speichert den Chat-Verlauf (Tabelle `message`) |
| Web-UI | React | Browser-Client |
| Desktop-UI | JavaFX | Zweiter Client gegen dieselbe API |

Alles unterhalb des Gateways läuft in einem internen Docker-Netzwerk (`chat-net`) und ist von
aussen nicht erreichbar (kein Dienst veröffentlicht derzeit einen Port).

## Dokumente

- [`PLANUNG.md`](PLANUNG.md) — Stack, Architektur, Nachrichtenfluss, Datenmodell, offene Punkte.
- [`docs/spec-batch-writer.md`](docs/spec-batch-writer.md) — Spezifikation für den `batch-writer` (Bewertung 1).
- [`docs/plan-batch-writer.md`](docs/plan-batch-writer.md) — Umsetzungsplan für den `batch-writer`.
- [`docs/spec-live-zustellung.md`](docs/spec-live-zustellung.md) — Spezifikation für die Live-Zustellung im `chat-service` (Bewertung 2).
- [`docs/plan-live-zustellung.md`](docs/plan-live-zustellung.md) — Umsetzungsplan für die Live-Zustellung.
- [`docs/design/2026-08-28-chat-app-architektur.html`](docs/design/2026-08-28-chat-app-architektur.html)
  — grafische Fassung der Architekturdiagramme, lokal im Browser öffnen (funktioniert ohne Internet).
- [`docs/plan/2026-09-04-chat-service-bootstrap.md`](docs/plan/2026-09-04-chat-service-bootstrap.md)
  — Schritt-für-Schritt-Plan für den ersten Service.
- [`CLAUDE.md`](CLAUDE.md) — Codestil-Regeln für dieses Projekt. Gelten auch für dich.
- `docs/skizze-architektur.heic` — die Handskizze aus dem Unterricht, von der die Planung ausgeht.

## Codestil, kurz

Der Massstab ist: **kann eine lernende Person jede Zeile vorlesen und sagen, was sie tut?**

- Eine Anweisung pro Zeile, Zwischenresultate in benannte Variablen.
- `for`-Schleife statt Stream, `if` statt verschachteltem Ternary.
- Sprechende Namen in ganzen Wörtern.
- Über jeder Klasse und Methode ein bis zwei Sätze: was sie tut und warum es sie gibt.
- Kommentare auf Deutsch, als Erklärung an eine Mitlernende; Code-Bezeichner auf Englisch.

Die vollständigen Regeln stehen in [`CLAUDE.md`](CLAUDE.md).

## Stand

| Baustein | Status | Bemerkung |
|---|---|---|
| `postgres` + `db/01-schema.sql` | Umgesetzt | Tabelle `message` mit Primärschlüssel `id` und Index `idx_message_room_time` im Netz `chat-net` |
| `rabbitmq` | Umgesetzt | `chat.persist` (durable), `chat.dlq` (durable), Fanout-Exchange `chat.delivery` |
| `batch-writer` (Bewertung 1) | Umgesetzt & getestet | Consumer-Batching (500 / 200 ms, Prefetch 500), `@Transactional`, `ON CONFLICT (id) DO NOTHING`, Retry bei DB-Ausfall, Poison-Pill-Isolierung |
| `chat-service` (Bewertung 2) | Umgesetzt & getestet | `POST /messages` + `GET /stream?roomId=...` (SSE), exklusive Instanz-Queues (`x-max-length: 980`, `prefetch: 20`), `Last-Event-ID`-Nachlieferung |
| `gateway` (nginx) | Offen | Geplant für späteren Schritt |
| `keycloak` | Offen | Geplant für späteren Schritt |
| Web-UI (React) / Desktop-UI (JavaFX) | Offen | Geplant für späteren Schritt |
