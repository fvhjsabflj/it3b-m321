package ch.pritz.chatservice;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Verwaltet alle aktiven SSE-Verbindungen und den begrenzten Nachrichten-Ringpuffer pro Raum.
 * Sorgt fuer strikte Raum-Isolation (S3), speicherleckfreies Aufraeumen bei Disconnect
 * und lueckenlose Nachlieferung bei Neuverbindung mit Last-Event-ID (S7 / Abgabe 3 S5).
 */
@Component
public class RoomStreamRegistry {

    private static final Logger log = LoggerFactory.getLogger(RoomStreamRegistry.class);

    private final Map<UUID, RoomChannel> rooms = new ConcurrentHashMap<>();
    private final int maxHistorySize;
    private final MessageHistoryRepository historyRepository;

    /**
     * Erstellt die Raum-Verwaltung mit Ringpuffer und optionalem Datenbank-Lese-Fallback
     * fuer Neuverbindungen nach einem Neustart des chat-service (Abgabe 3 S5).
     *
     * @param maxHistorySize    maximale Anzahl gespeicherter Nachrichten pro Raum im Arbeitsspeicher
     * @param historyRepository Lese-Repository fuer PostgreSQL-Fallback (kann in Unit-Tests null sein)
     */
    @Autowired
    public RoomStreamRegistry(
            @Value("${live.history.max-size:2000}") int maxHistorySize,
            MessageHistoryRepository historyRepository) {
        this.maxHistorySize = maxHistorySize;
        this.historyRepository = historyRepository;
    }

    /**
     * Komfort-Konstruktor ohne Datenbank-Fallback fuer reine In-Memory-Tests.
     *
     * @param maxHistorySize maximale Anzahl gespeicherter Nachrichten pro Raum fuer Last-Event-ID
     */
    public RoomStreamRegistry(int maxHistorySize) {
        this(maxHistorySize, null);
    }

    /**
     * Registriert einen neuen SSE-Client fuer einen Raum und liefert bei vorhandenem
     * Last-Event-ID-Header alle verpassten Nachrichten in exakter Reihenfolge nach.
     *
     * @param roomId      die ID des abonnierten Chat-Raums
     * @param lastEventId optionale ID der letzten bereits empfangenen Nachricht
     * @return der fertige SseEmitter fuer die HTTP-Antwort
     */
    public SseEmitter registerClient(UUID roomId, String lastEventId) {
        // Timeout 0 bedeutet kein automatisches Server-Timeout fuer dauerhafte SSE-Verbindungen.
        SseEmitter emitter = new SseEmitter(0L);
        ClientSession session = registerSessionWithEmitter(roomId, emitter, lastEventId);
        return session.getEmitter();
    }

    /**
     * Registriert einen vorgegebenen SseEmitter fuer einen Raum (hilfreich auch fuer gezielte Tests).
     *
     * @param roomId      die ID des abonnierten Chat-Raums
     * @param emitter     der zu verwaltende SseEmitter
     * @param lastEventId optionale ID der letzten bereits empfangenen Nachricht
     * @return die erstellte und initialisierte ClientSession
     */
    public ClientSession registerSessionWithEmitter(UUID roomId, SseEmitter emitter, String lastEventId) {
        ClientSession session = new ClientSession(roomId, emitter);
        attachCleanupCallbacks(session);

        RoomChannel channel = getOrCreateRoomChannel(roomId);
        List<MessageDto> missedMessages;
        boolean foundInMemory;

        // Atomar unter dem Raum-Lock: Session anmelden UND fehlende Nachrichten aus dem Puffer kopieren.
        // Netzwerk-I/O erfolgt bewusst erst NACH dem Verlassen des Locks.
        synchronized (channel) {
            channel.addSession(session);
            foundInMemory = channel.containsMessageId(lastEventId);
            missedMessages = channel.findMessagesAfter(lastEventId);
        }

        // Nach einem Neustart des chat-service ist der RAM-Puffer leer:
        // In diesem Fall pruefen wir fehlertolerant die Datenbank fuer Last-Event-ID (Abgabe 3 S5).
        if (!foundInMemory && lastEventId != null && !lastEventId.isBlank() && historyRepository != null) {
            UUID parsedLastId = parseUuidOrNull(lastEventId);
            if (parsedLastId != null) {
                missedMessages = historyRepository.findMessagesAfter(roomId, parsedLastId, maxHistorySize);
            }
        }

        boolean active = session.initializeAndCatchUp(missedMessages, lastEventId);
        if (!active) {
            removeSession(session);
        }

        log.debug("Client fuer Raum {} registriert (Last-Event-ID={}, nachgeliefert={}).",
                roomId, lastEventId, missedMessages.size());
        return session;
    }

    /**
     * Nimmt eine ueber RabbitMQ empfangene Nachricht entgegen, legt sie im Ringpuffer ihres Raums ab
     * und sendet sie an alle derzeit verbundenen Clients genau dieses Raums.
     *
     * @param message die zu verteilende Chat-Nachricht
     */
    public void broadcastMessage(MessageDto message) {
        if (message == null || message.getRoomId() == null) {
            return;
        }

        UUID roomId = message.getRoomId();
        RoomChannel channel = getOrCreateRoomChannel(roomId);
        List<ClientSession> targetSessions;

        // Atomar: Nachricht im Puffer sichern und Kopie der aktuellen Empfaengerliste erstellen.
        synchronized (channel) {
            channel.recordMessage(message, maxHistorySize);
            targetSessions = channel.copyActiveSessions();
        }

        // Versand ausserhalb des Raum-Locks, damit ein langsamer Client den Raum nicht blockiert.
        List<ClientSession> brokenSessions = new ArrayList<>();
        for (ClientSession session : targetSessions) {
            boolean delivered = session.deliverLiveMessage(message);
            if (!delivered) {
                brokenSessions.add(session);
            }
        }

        for (ClientSession broken : brokenSessions) {
            removeSession(broken);
        }
    }

    /**
     * Entfernt eine beendete oder fehlerhafte Client-Session aus ihrem Raum,
     * um Speicherlecks bei Disconnects zu verhindern.
     *
     * @param session die zu entfernende Session
     */
    public void removeSession(ClientSession session) {
        if (session == null) {
            return;
        }
        session.markClosed();
        RoomChannel channel = rooms.get(session.getRoomId());
        if (channel == null) {
            return;
        }
        synchronized (channel) {
            channel.removeSession(session);
        }
    }

    /**
     * Gibt die juengsten im Arbeitsspeicher gepufferten Nachrichten eines Raums zurueck.
     * Wird von GET /api/messages genutzt, damit frisch gesendete Nachrichten auch innerhalb
     * des 200-ms-Batch-Fensters sofort im Verlauf sichtbar sind.
     *
     * @param roomId die ID des Raums
     * @param limit  maximale Anzahl Nachrichten
     * @return Liste der juengsten Nachrichten (aelteste zuerst)
     */
    public List<MessageDto> getRecentMessages(UUID roomId, int limit) {
        RoomChannel channel = rooms.get(roomId);
        if (channel == null || limit <= 0) {
            return new ArrayList<>();
        }
        synchronized (channel) {
            return channel.copyRecentMessages(limit);
        }
    }

    /**
     * Parst einen String fehlertolerant als UUID.
     *
     * @param rawUuid moeglicher UUID-String
     * @return die geparste UUID oder null bei ungueltigem Format
     */
    private UUID parseUuidOrNull(String rawUuid) {
        if (rawUuid == null || rawUuid.isBlank()) {
            return null;
        }
        try {
            UUID parsed = UUID.fromString(rawUuid.trim());
            return parsed;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    /**
     * Gibt die Anzahl derzeit aktiver SSE-Verbindungen in einem bestimmten Raum zurueck.
     *
     * @param roomId die ID des Raums
     * @return Anzahl aktiver Sessions
     */
    public int getActiveSessionCount(UUID roomId) {
        RoomChannel channel = rooms.get(roomId);
        if (channel == null) {
            return 0;
        }
        synchronized (channel) {
            return channel.getSessionCount();
        }
    }

    /**
     * Schliesst beim Herunterfahren des chat-service alle offenen SSE-Verbindungen sauber,
     * damit der Container schnell und ohne haengende Threads stoppen kann (Szenario S4).
     */
    @PreDestroy
    public void shutdownAllSessions() {
        log.info("Beende alle offenen SSE-Verbindungen beim Herunterfahren.");
        for (RoomChannel channel : rooms.values()) {
            List<ClientSession> activeSessions;
            synchronized (channel) {
                activeSessions = channel.copyActiveSessions();
                channel.clearSessions();
            }
            for (ClientSession session : activeSessions) {
                session.completeGracefully();
            }
        }
    }

    /**
     * Verbindet alle Lebenszyklus-Callbacks des SseEmitters mit dem Aufraeumen der Session.
     *
     * @param session die abzusichernde ClientSession
     */
    private void attachCleanupCallbacks(ClientSession session) {
        SseEmitter emitter = session.getEmitter();
        emitter.onCompletion(() -> removeSession(session));
        emitter.onTimeout(() -> removeSession(session));
        emitter.onError(error -> removeSession(session));
    }

    /**
     * Holt den bestehenden Raum-Kanal oder legt threadsicher einen neuen an.
     *
     * @param roomId die ID des Raums
     * @return der zugehoerige RoomChannel
     */
    private RoomChannel getOrCreateRoomChannel(UUID roomId) {
        RoomChannel existing = rooms.get(roomId);
        if (existing != null) {
            return existing;
        }
        RoomChannel created = new RoomChannel();
        RoomChannel previous = rooms.putIfAbsent(roomId, created);
        if (previous != null) {
            return previous;
        }
        return created;
    }

    /**
     * Interne Datenstruktur fuer genau einen Chat-Raum: haelt die aktiven Sessions
     * und den begrenzten Ringpuffer der juengsten Nachrichten.
     * Alle Methoden werden unter synchronized(channel) aufgerufen.
     */
    private static class RoomChannel {

        private final List<ClientSession> sessions = new ArrayList<>();
        private final Deque<MessageDto> recentMessages = new ArrayDeque<>();

        /**
         * Fuegt eine neue Client-Session zur Empfaengerliste dieses Raums hinzu.
         *
         * @param session die neue Session
         */
        private void addSession(ClientSession session) {
            sessions.add(session);
        }

        /**
         * Entfernt eine Client-Session aus der Empfaengerliste dieses Raums.
         *
         * @param session die zu entfernende Session
         */
        private void removeSession(ClientSession session) {
            sessions.remove(session);
        }

        /**
         * Leert alle Sessions dieses Raums beim Herunterfahren.
         */
        private void clearSessions() {
            sessions.clear();
        }

        /**
         * Erstellt eine sichere Kopie der aktuellen Sessions fuer den Versand ausserhalb des Locks.
         *
         * @return Kopie der Session-Liste
         */
        private List<ClientSession> copyActiveSessions() {
            List<ClientSession> copy = new ArrayList<>(sessions);
            return copy;
        }

        /**
         * Liefert die aktuelle Anzahl aktiver Sessions in diesem Raum.
         *
         * @return Anzahl Sessions
         */
        private int getSessionCount() {
            return sessions.size();
        }

        /**
         * Haengt eine Nachricht an den Ringpuffer an und entfernt die aelteste,
         * sobald das konfigurierte Limit ueberschritten wird.
         *
         * @param message die neu eingetroffene Nachricht
         * @param maxSize maximale Kapazitaet des Ringpuffers
         */
        private void recordMessage(MessageDto message, int maxSize) {
            recentMessages.addLast(message);
            while (recentMessages.size() > maxSize) {
                recentMessages.removeFirst();
            }
        }

        /**
         * Prueft, ob eine bestimmte Nachrichten-ID im In-Memory-Ringpuffer vorhanden ist.
         *
         * @param messageIdText gesuchte ID als Text
         * @return true, wenn die Nachricht im Puffer liegt
         */
        private boolean containsMessageId(String messageIdText) {
            if (messageIdText == null || messageIdText.isBlank()) {
                return false;
            }
            String expected = messageIdText.trim();
            for (MessageDto bufferedMessage : recentMessages) {
                if (bufferedMessage.getId() != null) {
                    String current = bufferedMessage.getId().toString();
                    if (current.equals(expected)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * Kopiert die juengsten Nachrichten aus dem Ringpuffer in chronologischer Reihenfolge.
         *
         * @param limit maximale Anzahl zurueckgegebener Nachrichten
         * @return Liste der juengsten Nachrichten (aelteste zuerst)
         */
        private List<MessageDto> copyRecentMessages(int limit) {
            List<MessageDto> all = new ArrayList<>(recentMessages);
            int total = all.size();
            if (total <= limit) {
                return all;
            }
            List<MessageDto> slice = new ArrayList<>(limit);
            int startIndex = total - limit;
            for (int index = startIndex; index < total; index++) {
                slice.add(all.get(index));
            }
            return slice;
        }

        /**
         * Sucht die Nachricht mit der angegebenen Last-Event-ID im Ringpuffer und gibt
         * alle danach eingetroffenen Nachrichten in exakter Reihenfolge zurueck.
         *
         * @param lastEventId die ID der zuletzt empfangenen Nachricht oder null
         * @return Liste aller fehlenden Nachrichten (leer, falls kein Header gesetzt oder ID unbekannt)
         */
        private List<MessageDto> findMessagesAfter(String lastEventId) {
            List<MessageDto> missed = new ArrayList<>();
            if (lastEventId == null || lastEventId.isBlank()) {
                return missed;
            }

            String expectedId = lastEventId.trim();
            boolean markerFound = false;
            for (MessageDto bufferedMessage : recentMessages) {
                if (markerFound) {
                    missed.add(bufferedMessage);
                } else if (bufferedMessage.getId() != null) {
                    String currentId = bufferedMessage.getId().toString();
                    if (currentId.equals(expectedId)) {
                        markerFound = true;
                    }
                }
            }
            return missed;
        }
    }
}
