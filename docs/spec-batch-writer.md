# Spezifikation: batch-writer

## 1. Zweck und Abgrenzung

### Zweck
Der `batch-writer` liest Nachrichten aus der dauerhaften RabbitMQ-Queue `chat.persist` und
schreibt sie gebuendelt und transaktional in die PostgreSQL-Tabelle `message`. Er ist der
einzige Dienst, der in diese Tabelle schreibt.

### Bewusst nicht Teil dieses Dienstes
- Lesen der Chat-Historie (`GET /api/messages`)
- Raumverwaltung und Mitgliedschaften
- Authentifizierung / Keycloak
- Das web-gateway
- Der load-generator

### Warum ueberhaupt buendeln?
Laut `PLANUNG.md` ist die Applikation auf **1'667 Nachrichten pro Sekunde** ausgelegt. Ein
einzelnes `INSERT` pro Nachricht erzeugt fuer jede Nachricht einen eigenen Netzwerk-Roundtrip
und einen eigenen Transaktions-Commit. Der `batch-writer` sammelt deshalb bis zu 500
Nachrichten (oder maximal 200 ms) und schreibt sie in einer einzigen `@Transactional`-Batch.

## 2. Vertrag

Was auf `chat.persist` ankommt (Quelle: `PLANUNG.md` Abschnitt 2.2/3,
`docs/plan/2026-09-04-chat-service-bootstrap.md` und `chat-service/MessagePublishService`):

- Header: `content_type: application/json` (ein `__TypeId__`-Header ist ausdruecklich
  **nicht** erforderlich — der `Jackson2JsonMessageConverter` nutzt `TypePrecedence.INFERRED`)
- Body (JSON):

| Feld | Typ | Herkunft |
|---|---|---|
| `id` | UUID (String) | vom `chat-service` vergeben; Primaerschluessel in `message` |
| `roomId` | UUID (String) | vom Client beim `POST /messages` mitgeschickt |
| `sender` | String | Benutzername des Absenders |
| `text` | String | Nachrichtentext |
| `sentAt` | String (ISO-8601 UTC) | vom `chat-service` gesetzt, nicht von der Datenbank |

## 3. Verhalten

### Normalfall (S3)
Der `batch-writer` konsumiert mit aktivierter Consumer-Batch-Funktion (`consumerBatchEnabled=true`),
Batch-Groesse `500`, `prefetchCount = 500` (damit nie vorzeitig ins Timeout gelaufen wird) und
Zeitfenster `200 ms`. Sobald 500 Nachrichten da sind oder 200 ms vergangen sind, schreibt
`MessageWriterRepository.saveAllInBatch` alle gesammelten Nachrichten in einer einzigen
Datenbank-Transaktion (`@Transactional` + `JdbcTemplate.batchUpdate` + `reWriteBatchedInserts=true`).
Erst nach erfolgreichem Commit bestaetigt Spring AMQP (ACK) das gesamte Paket.

### Neustart mit Rueckstau (S4)
`chat.persist` ist dauerhaft (`durable=true`) und wird mit `MessageDeliveryMode.PERSISTENT`
beschrieben. Nachrichten gehen waehrend eines Stopps des `batch-writer` nicht verloren. Beim
Neustart baut der Dienst 1000 wartende Nachrichten in 2 Batches zu je 500 ab — das entspricht
**2 Transaktionen** (weit unter der Obergrenze von 100).

### Doppelte Nachricht (S5)
`id` ist der Primaerschluessel von `message`. Das SQL lautet:
```sql
INSERT INTO message (id, room_id, sender, text, sent_at)
VALUES (?, ?, ?, ?, ?)
ON CONFLICT (id) DO NOTHING
```
Kommt dieselbe Nachricht zweimal (auch ohne `__TypeId__`-Header, nur mit
`content_type: application/json`), fuegt PostgreSQL nur genau eine Zeile ein und wirft keinen
Fehler. Beide Zustellungen werden normal bestaetigt (ACK); nichts landet in `chat.dlq`.

### Zwei Instanzen gleichzeitig (S6)
Bei `--scale batch-writer=2` verteilt RabbitMQ Nachrichten aus `chat.persist` nach dem
Competing-Consumers-Prinzip auf beide Instanzen. Sollte eine Nachricht (z. B. nach einem
Verbindungsabbruch) dennoch an beide Instanzen gelangen, verhindert `ON CONFLICT (id) DO NOTHING`
auf dem Primaerschluessel `id` zuverlaessig jede Dublette.

### Datenbank kurz nicht erreichbar (S7)
Schlaegt `saveAllInBatch` fehl, unterscheidet `MessageListener.isTransientDatabaseError` zwischen:
1. **Voruebergehendem Datenbank-/Verbindungsfehler** (z. B. Postgres gestoppt, `CannotGetJdbcConnectionException`,
   `TransientDataAccessException`, SQLState `08xxx`/`57xxx`/`53xxx`):
   Der Listener wartet `BATCH_RETRY_DELAY_MS` (Standard: 2000 ms, verhindert CPU-Spins) und wirft
   die Exception weiter. Spring AMQP sendet **kein ACK** und stellt das Paket zurueck in `chat.persist`.
   Sobald PostgreSQL wieder laeuft, werden alle Nachrichten automatisch ohne manuellen Neustart geschrieben.
2. **Dauerhaftem Datenfehler (Poison Pill)** (z. B. fehlende Pflichtfelder oder korrupte Einzelzeile):
   Der Listener schreibt das Paket einmalig Zeile fuer Zeile (`saveSingle`). Gueltige Nachrichten
   werden gerettet; nur die tatsaechlich defekte Nachricht wird in die Dead-Letter-Queue `chat.dlq`
   verschoben.

## 4. Datenmodell und Konfiguration

Das Datenbankschema liegt in `db/01-schema.sql` und wird in `docker-compose.yaml` unter
`/docker-entrypoint-initdb.d/01-schema.sql:ro` in den `postgres`-Container eingebunden. Der
`batch-writer` fuehrt zur Laufzeit kein DDL aus, sondern ausschliesslich DML (`INSERT`).

Tabelle `message`:

| Spalte | Typ | Bemerkung |
|---|---|---|
| `id` | `UUID PRIMARY KEY` | vom `chat-service` vergeben; eindeutiger B-Tree-Index fuer `ON CONFLICT (id)` |
| `room_id` | `UUID NOT NULL` | Zielraum (FK auf `room(id)` wird erst mit der Raumverwaltung aktiviert, damit beliebige Test-Raum-UUIDs funktionieren) |
| `sender` | `VARCHAR(255) NOT NULL` | Absendername |
| `text` | `TEXT NOT NULL` | Nachrichtentext |
| `sent_at` | `TIMESTAMPTZ NOT NULL` | UTC-Sendezeitpunkt vom `chat-service` |

Zusaetzlicher Index: `idx_message_room_time ON message (room_id, sent_at DESC)`.

Umgebungsvariablen (in `.env.example`):

| Variable | Standardwert | Zweck |
|---|---|---|
| `POSTGRES_USER` | `chat` | PostgreSQL-Benutzername |
| `POSTGRES_PASSWORD` | `chat` | PostgreSQL-Passwort |
| `POSTGRES_DB` | `chat` | Name der PostgreSQL-Datenbank |
| `SPRING_RABBITMQ_HOST` | `rabbitmq` | Hostname von RabbitMQ im Netz `chat-net` |
| `SPRING_RABBITMQ_PORT` | `5672` | AMQP-Port von RabbitMQ |
| `RABBITMQ_USER` | `guest` | RabbitMQ-Benutzername |
| `RABBITMQ_PASSWORD` | `guest` | RabbitMQ-Passwort |
| `BATCH_SIZE` | `500` | Maximale Nachrichten pro Transaktion (und Prefetch-Groesse) |
| `BATCH_TIMEOUT_MS` | `200` | Maximales Zeitfenster bis zum Flush einer Teil-Batch |
| `BATCH_RETRY_DELAY_MS` | `2000` | Wartezeit in ms vor Retry bei Datenbankausfall (S7) |

**Netzwerk (S2):** Kein Dienst in `docker-compose.yaml` veroeffentlicht einen Port (`ports:` fehlt
bewusst ueberall). Alle Dienste kommunizieren ausschliesslich im Docker-Netz `chat-net`.

## 5. Abnahmekriterien

| # | Kriterium | Befehl |
|---|---|---|
| S1 | `mvn clean test` im Wurzelverzeichnis gruen in einem Lauf | `mvn clean test` |
| S2 | Frischer Klon + `.env` aus `.env.example`: alle Dienste laufen, keine offenen Ports | `cp .env.example .env && docker compose up -d --build && docker compose ps` |
| S3 | Nach <= 60 s alle 1000 Zeilen in `message`, `chat.persist` leer | `docker compose exec postgres psql -U $POSTGRES_USER -d $POSTGRES_DB -c "SELECT COUNT(*) FROM message;"` und `docker compose exec rabbitmq rabbitmqctl list_queues name messages` |
| S4 | Nach Neustart alle 1000 Zeilen da, <= 100 Transaktionen | `docker compose exec postgres psql -U $POSTGRES_USER -d $POSTGRES_DB -c "SELECT xact_commit FROM pg_stat_database WHERE datname = '$POSTGRES_DB';"` (vorher/nachher) |
| S5 | Dieselbe Nachricht zweimal direkt in `chat.persist` -> 1 Zeile, 0 in `chat.dlq` | `SELECT COUNT(*) FROM message WHERE id = '<uuid>';` (= 1) und `rabbitmqctl list_queues name messages` (`chat.dlq` = 0) |
| S6 | `--scale batch-writer=2`: beide Consumer aktiv, 1000 Zeilen, 0 Duplikate | `rabbitmqctl list_queues name consumers` (= 2) und `SELECT id, COUNT(*) FROM message GROUP BY id HAVING COUNT(*) > 1;` (0 Zeilen) |
| S7 | Postgres 15 s stoppen, 300 Nachrichten senden -> nach <= 90 s alle 300 da, kein Neustart | `docker compose stop postgres && ... && docker compose start postgres` + `SELECT COUNT(*) FROM message;` |
| S8 | Code folgt `CLAUDE.md`, `.env` nicht im Repo | `git ls-files \| grep -E '^\.env$'` (leer) und Pruefung auf `.stream(` (0 Treffer) |
