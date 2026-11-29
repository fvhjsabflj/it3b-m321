# Spezifikation: Live-Zustellung (Bewertung 2)

## 1. Zweck und Abgrenzung

### Zweck
Der `chat-service` erweitert die Chat-App um den vollstaendigen Live-Anzeigeweg. Neue Nachrichten,
die ueber `POST /messages` (sowie alias `POST /api/messages`) eingehen, werden:
1. fuer den Schreibweg dauerhaft in `chat.persist` abgelegt (abgeholt vom `batch-writer`), und
2. fuer den Anzeigeweg sofort ueber den RabbitMQ-Fanout-Exchange `chat.delivery` an alle laufenden
   `chat-service`-Instanzen verteilt.

Jede `chat-service`-Instanz besitzt eine eigene, exklusive und begrenzte Live-Queue am
Fanout-Exchange und schiebt eintreffende Nachrichten sofort per **Server-Sent Events (SSE)** an
alle offenen Verbindungen am Endpunkt `GET /stream?roomId=...`, die genau diesen Raum abonniert haben.

### Bewusst nicht Teil dieser Aufgabe
- Keycloak / Login / JWT-Pruefung
- Web-Gateway (nginx)
- React-Oberflaeche und JavaFX-Client
- Raeume anlegen und Mitglieder einladen

## 2. Vertrag

### Eingang ueber HTTP (`POST /messages` und `POST /api/messages`)
- Request-Body (`application/json`):
  ```json
  {
    "roomId": "11111111-1111-1111-1111-111111111111",
    "sender": "alice",
    "text": "Hallo zusammen"
  }
  ```
- Antwort: HTTP `202 Accepted` mit der vom Server um `id` (UUID) und `sentAt` (ISO-8601 UTC)
  ergaenzten Nachricht. Ungueltige Eingaben (fehlende `roomId`, leerer `sender` oder leerer `text`)
  werden mit HTTP `400 Bad Request` abgelehnt.

### Format auf dem Fanout-Exchange (`chat.delivery`) und in `chat.persist`
Woher der Vertrag stammt: `PLANUNG.md` Abschnitte 2.2 und 3 sowie `docs/spec-batch-writer.md`.
Beide Wege verwenden exakt dasselbe JSON-Format (`MessageDto`):

```json
{
  "id": "aaaaaaaa-0000-0000-0000-000000000001",
  "roomId": "11111111-1111-1111-1111-111111111111",
  "sender": "alice",
  "text": "Hallo zusammen",
  "sentAt": "2026-10-30T10:15:30Z"
}
```

### Ausgang ueber SSE (`GET /stream?roomId=<uuid>`)
- HTTP-Header der Antwort: `Content-Type: text/event-stream`
- Optionaler Request-Header: `Last-Event-ID: <nachrichten-uuid>`
- Beim Verbindungsaufbau sendet der Server sofort den SSE-Kommentar `: connected`, damit die
  HTTP-Header ohne Verzoegerung geflusht werden.
- Jede Chat-Nachricht wird als SSE-Ereignis im folgenden Format ausgegeben:
  ```text
  id:aaaaaaaa-0000-0000-0000-000000000001
  data:{"id":"aaaaaaaa-0000-0000-0000-000000000001","roomId":"11111111-1111-1111-1111-111111111111","sender":"alice","text":"Hallo zusammen","sentAt":"2026-10-30T10:15:30Z"}

  ```

## 3. Verhalten (Normalfall und alle Szenarien S3 bis S7)

### Normalfall und zwei Instanzen mit Raum-Filterung (S3)
- Bei `--scale chat-service=2` meldet jede Instanz beim Start eine eigene Live-Queue am
  Fanout-Exchange `chat.delivery` an.
- Wird eine Nachricht per `POST /messages` an Instanz A geschickt, verteilt der Fanout-Exchange
  eine Kopie an Instanz A **und** eine Kopie an Instanz B.
- Jede Instanz konsumiert ihre Live-Queue mit genau einem Consumer-Thread (`concurrency = 1`),
  wodurch die Reihenfolge der Nachrichten eines Absenders streng erhalten bleibt.
- `RoomStreamRegistry` verwaltet aktive `ClientSession`-Objekte nach `roomId` getrennt. Eine
  Nachricht fuer Raum A wird nur an Clients in Raum A gesendet; ein Client in Raum B erhaelt nichts.

### Skalierung zurueck auf eine Instanz (S4)
- Jede Instanz-Queue ist `nonDurable`, `exclusive` und `autoDelete`.
- `chat.persist` ist bewusst **nicht** an `chat.delivery` gebunden, sondern wird beim Publizieren
  direkt angesprochen. Dadurch haengen am Fanout-Exchange immer genau so viele Queues wie laufende
  `chat-service`-Instanzen (2 bei `--scale chat-service=2`, 1 bei `--scale chat-service=1`).
- Durch `server.shutdown: graceful` und `requested-heartbeat: 10` schliesst eine gestoppte Instanz
  ihre AMQP-Verbindung sofort, sodass RabbitMQ die ueberfluessige Instanz-Queue innerhalb weniger
  Sekunden (weit unter 30 s) automatisch loescht. `chat.persist` und `chat.dlq` bleiben unberuehrt.

### Unabhaengigkeit von PostgreSQL und batch-writer (S5)
- Der `chat-service` besitzt keine Abhaengigkeit auf PostgreSQL und fuehrt im Sende- oder
  Anzeigeweg keinerlei Datenbankzugriffe aus.
- Sind `batch-writer` und `postgres` gestoppt, erscheinen alle 100 gesendeten Nachrichten sofort
  (< 5 s) per SSE beim Client. Gleichzeitig bleiben alle 100 Nachrichten sicher in der dauerhaften
  Queue `chat.persist` liegen und werden nach dem Neustart von `batch-writer` und `postgres`
  vollstaendig in die Tabelle `message` geschrieben.

### Haengende oder pausierte Instanz / Rueckstau (S6)
- Wird eine von zwei `chat-service`-Instanzen mit `docker compose pause` angehalten, liest ihr
  Consumer keine Nachrichten mehr ab und bestaetigt keine unacked-Nachrichten.
- In RabbitMQ begrenzt `x-max-length` nur wartende (`ready`) Nachrichten, nicht aber `unacked`
  Nachrichten. Deshalb konfiguriert der `chat-service` `x-max-length = 980` (`x-overflow = drop-head`)
  in Kombination mit `prefetchCount = 20`: So halten `ready + unacked` zusammen **niemals mehr als
  1000 Nachrichten** (`980 + 20 = 1000`), egal wie viele tausend Nachrichten gesendet werden.
- Die andere, aktive Instanz hat ihre eigene Queue und liefert alle 5000 Nachrichten vollstaendig aus.
- Nach `docker compose unpause` verarbeitet die fortgesetzte Instanz wieder sofort neue Nachrichten
  (bei abgelaufenem Heartbeat stellt `RabbitAdmin` Queue und Binding automatisch wieder her).

### Verbindungsabbruch und Neuverbindung mit `Last-Event-ID` (S7)
- Jede `chat-service`-Instanz empfaengt alle Nachrichten vom Fanout-Exchange und speichert die
  juengsten `2000` Nachrichten pro Raum in einem begrenzten Ringpuffer (`RoomChannel.recentMessages`).
- Trennt sich ein Client, entfernen `onCompletion`/`onTimeout`/`onError` seine `ClientSession`
  sofort aus der `RoomStreamRegistry` (kein Speicherleck).
- Verbindet sich der Client spaeter mit `Last-Event-ID: <id>` neu:
  1. Unter dem Raum-Lock wird die neue `ClientSession` (zunaechst im Aufholmodus `catchUpComplete = false`)
     registriert und exakt die Liste der fehlenden Nachrichten nach `<id>` aus dem Ringpuffer kopiert.
  2. Neue Live-Nachrichten, die waehrend der Nachlieferung eintreffen, werden in der Session
     zwischengespeichert (`pendingLiveMessages`), damit `SseEmitter.send()` niemals parallel von zwei
     Threads aufgerufen wird und keine Ueberholung stattfindet.
  3. Die Session sendet zuerst alle verpassten Nachrichten in exakter Reihenfolge, leert danach den
     Zwischenpuffer (mit ID-Deduplizierung) und schaltet atomar in den Live-Betrieb um.
  Ergebnis: exakt die 50 fehlenden Nachrichten in ihrer Reihenfolge, keine doppelt, danach nahtlos live.

## 4. Queues und Exchange

| Objekt | Typ / Name | Lebensdauer | Grenzen & Ueberlaufverhalten | Zweck |
|---|---|---|---|---|
| Fanout-Exchange | `chat.delivery` (`fanout`) | `durable=true`, `autoDelete=false` | — | Kopiert jede neue Nachricht an alle aktiven `chat-service`-Instanzen |
| Instanz-Queue | `chat.live.<uuid>` | `durable=false`, `exclusive=true`, `autoDelete=true` | `x-max-length: 980`, `x-overflow: drop-head`, `x-message-ttl: 30000`, `prefetch: 20` -> gesamt <= 1000; aelteste Live-Nachricht wird verworfen | Live-Zustellung genau einer Instanz; verschwindet automatisch beim Stoppen |
| Persistenz-Queue | `chat.persist` | `durable=true`, `autoDelete=false` | Kein `x-max-length` (nichts wegwerfen); DLX auf `chat.dlq` | Dauerhafter Schreibweg fuer `batch-writer` |
| Dead-Letter-Queue | `chat.dlq` | `durable=true`, `autoDelete=false` | Unbegrenzt | Auffangbecken fuer endgueltig defekte Nachrichten |

Konfigurierbare Umgebungsvariablen (in `.env.example`):

| Variable | Standardwert | Zweck |
|---|---|---|
| `SPRING_RABBITMQ_HOST` | `rabbitmq` | Hostname des Brokers im Netz `chat-net` |
| `SPRING_RABBITMQ_PORT` | `5672` | AMQP-Port |
| `RABBITMQ_USER` / `RABBITMQ_PASSWORD` | `guest` / `guest` | Zugangsdaten fuer RabbitMQ |
| `LIVE_QUEUE_MAX_LENGTH` | `980` | Max. wartende Nachrichten pro Instanz-Queue |
| `LIVE_QUEUE_PREFETCH` | `20` | Max. unbestaetigte Nachrichten pro Consumer (`980 + 20 = 1000`) |
| `LIVE_QUEUE_TTL_MS` | `30000` | Verfallszeit alter Live-Nachrichten (30 s) |
| `LIVE_HISTORY_SIZE` | `2000` | Groesse des In-Memory-Ringpuffers pro Raum fuer `Last-Event-ID` |

## 5. Abnahmekriterien

| # | Kriterium | Befehl / Messung |
|---|---|---|
| S1 | `mvn clean test` im Wurzelverzeichnis komplett gruen | `mvn clean test` |
| S2 | Frischer Klon + `.env` aus `.env.example`: alle Dienste laufen, kein offener Port | `cp .env.example .env && docker compose up -d --build && docker compose ps` |
| S3 | `--scale chat-service=2`: beide Clients in Raum A erhalten alle 400 in Reihenfolge, Raum B erhaelt 0 | `docker compose up -d --scale chat-service=2`, SSE-Clients per `curl -N "http://<instanz>:8080/stream?roomId=<A>"` im Netz `chat-net` + je 200 `POST /messages` |
| S4 | Skalieren 2 -> 1: vorher 2 Queues an `chat.delivery`, nach <= 30 s nur noch 1; `chat.persist` & `chat.dlq` bleiben | `docker compose exec rabbitmq rabbitmqctl list_bindings` und `rabbitmqctl list_queues name consumers` |
| S5 | `batch-writer` und `postgres` gestoppt: 100 Nachrichten live in <= 5 s; nach Neustart alle 100 in `message` | `docker compose stop batch-writer postgres`, 100 `POST /messages`, danach `docker compose start batch-writer postgres` und `SELECT COUNT(*) FROM message;` |
| S6 | 1 Instanz pausiert (`docker compose pause`), 5000 Nachrichten: Queue <= 1000, andere Instanz erhaelt alle 5000, nach `unpause` wieder live | `docker compose exec rabbitmq rabbitmqctl list_queues name messages messages_ready messages_unacknowledged` |
| S7 | Client trennt nach 1 Nachricht, 50 gesendet, Reconnect nach 10 s mit `Last-Event-ID`: exakt 50 fehlende in Reihenfolge, keine doppelt, danach live | `curl -N -H "Last-Event-ID: <id>" "http://<instanz>:8080/stream?roomId=<A>"` |
| S8 | Regeln aus `CLAUDE.md` in `chat-service/`, `.env` nicht im Repo | `git ls-files \| grep -E '^\.env$'` (leer), Pruefung auf `.stream(` (0 Treffer) und Kommentare ueber jeder Klasse/Methode |
