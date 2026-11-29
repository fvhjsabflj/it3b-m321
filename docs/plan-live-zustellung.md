# Umsetzungsplan: Live-Zustellung (Bewertung 2)

Dieser Plan dient als Drehbuch fuer die Implementierung des SSE-Anzeigeweges im `chat-service`. Jeder Schritt ist in sich abgeschlossen, enthaelt einen Test und wird einzeln committet.

## Schritt 1: Fanout-Exchange und Instanz-Queues in RabbitMQ konfigurieren
* **Ziel:** Einen Fanout-Exchange einrichten und sicherstellen, dass jede Instanz eine temporäre, exklusive Queue mit maximal 1000 Nachrichten (Schutz vor hängenden Instanzen, Szenario S6) erhält.
* **Warum an dieser Stelle:** Ohne die RabbitMQ-Struktur und den Exchange können Nachrichten nicht an die Instanzen verteilt werden.
* **KI-Auftrag im Wortlaut:** "Erstelle eine RabbitMQ-Konfiguration mit einem Fanout-Exchange für Chat-Nachrichten und einer Factory für temporäre, exklusive Queues pro Instanz inklusive einer Längenbegrenzung von maximal 1000 Nachrichten."
* **Test:** Integrationstest prüft, ob die Queue am Exchange angebunden wird.
* **Geprüft und korrigiert:** Der erste KI-Vorschlag setzte `x-max-length: 1000` ohne Begrenzung des Prefetch-Werts. Da RabbitMQ `x-max-length` nur auf `ready`-Nachrichten anwendet, koennten `ready + unacked` bei Standard-Prefetch 250 auf 1250 steigen und S6 verletzen. Korrigiert auf `x-max-length: 980`, `x-overflow: drop-head`, `x-message-ttl: 30000` und `prefetchCount: 20` (zusammen maximal 1000), festen Instanz-Queue-Namen `chat.live.<uuid>` sowie `TypePrecedence.INFERRED` am JSON-Converter.

## Schritt 2: Implementierung des SSE-Endpunkts (`GET /stream`)
* **Ziel:** Den Endpunkt `GET /stream?roomId=...` mit dem Content-Type `text/event-stream` implementieren, der Nachrichten im korrekten JSON-Format und mit Nachrichten-ID ausgibt.
* **Warum an dieser Stelle:** Dies ist der Kern des Anzeigeweges, über den Clients die Nachrichten live empfangen.
* **KI-Auftrag im Wortlaut:** "Schreibe einen Spring Boot Controller mit einem SSE-Emitter Endpunkt für `GET /stream`, der Nachrichten nach Raum-ID filtert und im SSE-Format (`id:` und `data:`) ausgibt."
* **Test:** Ein Test verifiziert den korrekten HTTP-Header `text/event-stream` und die Event-Struktur.
* **Geprüft und korrigiert:** Der erste Entwurf mischte Controller, RabbitMQ-Listener und Session-Verwaltung in einer einzigen Klasse (`ChatStreamController`), liess Kommentare an Gettern/Settern in `MessageDto` weg (S8-Verstoss) und schickte keinen initialen SSE-Kommentar zum sofortigen Flushen der Antwort-Header. Aufgeteilt in `ChatStreamController`, `LiveMessageListener`, `RoomStreamRegistry` und `ClientSession`, alle Klassen/Methoden gemaess `CLAUDE.md` dokumentiert.

## Schritt 3: Unterstützung von `Last-Event-ID` für Reconnects (S7)
* **Ziel:** Erkennung des Headers `Last-Event-ID` bei Neuverbindungen, um verpasste Nachrichten in der richtigen Reihenfolge nachzuliefern.
* **Warum an dieser Stelle:** Netzwerkausfälle bei Clients dürfen nicht zum Datenverlust führen.
* **KI-Auftrag im Wortlaut:** "Ergänze den SSE-Stream so, dass bei einem eingehenden `Last-Event-ID`-Header die dazugehörigen Puffer-Nachrichten vor dem Live-Stream an den Client gesendet werden."
* **Test:** Testfall S7 simuliert Verbindungsabbruch, sendet Nachrichten und prüft die lückenlose Nachlieferung via `Last-Event-ID`.
* **Geprüft und korrigiert:** Der erste Entwurf meldete die Session vor dem Nachliefern in einer globalen `CopyOnWriteArrayList` an und rief `SseEmitter.send()` gleichzeitig aus HTTP- und RabbitMQ-Thread auf (Race Condition mit moeglichen Duplikaten und Reihenfolgefehlern) und hatte nur einen Puffer von 100 Nachrichten. Korrigiert auf einen synchronisierten Ringpuffer pro Raum (`ArrayDeque`, Groesse 2000) sowie einen zweiphasigen Aufholmodus in `ClientSession` (`pendingLiveMessages` + ID-Deduplizierung), der lueckenlose Reihenfolge ohne parallele `send()`-Aufrufe garantiert.

## Schritt 4: Finale Integrationstests und Szenarien-Absicherung (S1-S8)
* **Ziel:** Alle Tests grün machen (`mvn test`) und sicherstellen, dass Multi-Instanz-Verhalten (S3, S4) und Datenbank-Pufferung (S5) fehlerfrei greifen.
* **Warum an dieser Stelle:** Absicherung der Gesamtlösung vor dem Setzen des Tags `bewertung-2`.
* **KI-Auftrag im Wortlaut:** "Führe alle Unit- und Integrationstests zusammen und korrigiere eventuelle Konnektivitätsprobleme mit RabbitMQ in Testumgebungen."
* **Test:** `mvn test` läuft komplett grün durch.
* **Geprüft und korrigiert:** Vollstaendige Testsuiten fuer beide Module ergaenzt (`BatchWriterApplicationTests`, `BatchWriterDockerIntegrationTest`, `ChatServiceApplicationTests`, `ChatServiceRealRabbitIntegrationTest`), die alle Szenarien S1-S8 abdecken und in einem einzigen `mvn clean test`-Lauf im Wurzelverzeichnis gruen sind.

---

## Umplanung / Nachtrag (Architektur-Audit und Vervollstaendigung)

* **Änderungsgrund:** Beim Audit vor der finalen Abgabe wurden kritische Luecken im Gesamtstack festgestellt, die S1-S8 blockiert haetten:
  1. `chat-service` hatte noch kein eigenes `pom.xml`, kein `Dockerfile`, keine `application.yaml`, keinen `POST /messages`-Endpunkt und fehlte sowohl im Eltern-`pom.xml` als auch in `docker-compose.yaml` (blockierte S1-S7).
  2. `db/01-schema.sql` fehlte im Repository und war nicht im `postgres`-Container eingebunden (blockierte S2-S7).
  3. Im `batch-writer` schluckte der Einzel-Fallback in `MessageListener` auch Verbindungsfehler bei gestopptem PostgreSQL statt erneut zuzustellen (blockierte Bewertung 1 S7), und `prefetchCount` fehlte in `RabbitConfig` (blockierte effizientes Bündeln in S4).
  4. `.gitignore` enthielt unaufgeloeste Merge-Konfliktmarker und ignorierte `.env` nicht (blockierte S8).
* **Umgesetzte Massnahmen:**
  - `chat-service/pom.xml`, `chat-service/Dockerfile`, `chat-service/src/main/resources/application.yaml`, `MessageController` (`POST /messages` & `/api/messages`) und `MessagePublishService` ergaenzt und in Root-`pom.xml` sowie `docker-compose.yaml` (ohne `ports:` und ohne `container_name:`) eingebunden.
  - `db/01-schema.sql` erstellt und per Volume in `postgres` eingebunden.
  - `batch-writer` auf `@Transactional`-Batch-Inserts, `prefetchCount = batchSize` und strikte Trennung zwischen voruebergehendem DB-Ausfall (Retry mit Pause) und Poison Pill (DLQ `chat.dlq`) korrigiert.
  - `.gitignore`, `.env.example`, `docs/spec-batch-writer.md`, `docs/spec-live-zustellung.md` und `README.md` vervollstaendigt.
