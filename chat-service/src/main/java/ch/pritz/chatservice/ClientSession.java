package ch.pritz.chatservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Repraesentiert eine einzelne offene SSE-Verbindung eines Clients zu einem Chat-Raum.
 * Kapselt die Synchronisation fuer SseEmitter.send() und puffert waehrend einer
 * Last-Event-ID-Nachlieferung eintreffende Live-Nachrichten, damit niemals Duplikate,
 * Luecken oder Reihenfolgefehler entstehen (Szenario S7).
 */
public class ClientSession {

    private static final Logger log = LoggerFactory.getLogger(ClientSession.class);

    private final UUID roomId;
    private final SseEmitter emitter;

    // Schuetzt den Zustand (closed, catchUpComplete, pendingLiveMessages) ohne Netzwerk-I/O.
    private final Object stateLock = new Object();

    // Serialisiert Schreibzugriffe auf den SseEmitter genau dieses Clients.
    private final Object sendLock = new Object();

    private boolean catchUpComplete;
    private boolean closed;
    private final List<MessageDto> pendingLiveMessages = new ArrayList<>();

    /**
     * Erstellt eine neue Client-Session fuer einen Raum und den zugehoerigen SseEmitter.
     *
     * @param roomId  die ID des abonnierten Chat-Raums
     * @param emitter der Spring SseEmitter fuer die HTTP-Verbindung
     */
    public ClientSession(UUID roomId, SseEmitter emitter) {
        this.roomId = roomId;
        this.emitter = emitter;
        this.catchUpComplete = false;
        this.closed = false;
    }

    /**
     * Gibt die Raum-ID zurueck, fuer die diese Session registriert ist.
     *
     * @return die Raum-ID
     */
    public UUID getRoomId() {
        return roomId;
    }

    /**
     * Gibt den zugrunde liegenden SseEmitter dieser Session zurueck.
     *
     * @return der SseEmitter
     */
    public SseEmitter getEmitter() {
        return emitter;
    }

    /**
     * Prueft threadsicher, ob die Session bereits geschlossen wurde.
     *
     * @return true, wenn die Verbindung beendet oder fehlgeschlagen ist
     */
    public boolean isClosed() {
        synchronized (stateLock) {
            return closed;
        }
    }

    /**
     * Markiert diese Session als geschlossen, damit keine weiteren Nachrichten gesendet
     * und keine Ressourcen mehr im Speicher gehalten werden.
     */
    public void markClosed() {
        synchronized (stateLock) {
            closed = true;
            pendingLiveMessages.clear();
        }
    }

    /**
     * Beendet den SseEmitter sauber (z. B. beim Herunterfahren der Anwendung).
     */
    public void completeGracefully() {
        markClosed();
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // Wenn der Client bereits getrennt war, ist das beim Shutdown unkritisch.
        }
    }

    /**
     * Sendet einen initialen SSE-Kommentar, damit der Server die HTTP-Header
     * (200 OK und Content-Type: text/event-stream) sofort an den Client flusht,
     * liefert verpasste Nachrichten nach und schaltet danach nahtlos in den Live-Betrieb um.
     *
     * @param missedMessages verpasste Nachrichten aus dem Raum-Puffer in korrekter Reihenfolge
     * @param lastEventId    optionaler Last-Event-ID-Header zur Duplikatsvermeidung
     * @return true, wenn die Session aktiv geblieben ist; false bei einem Verbindungsfehler
     */
    public boolean initializeAndCatchUp(List<MessageDto> missedMessages, String lastEventId) {
        if (!sendInitialComment()) {
            return false;
        }

        Set<UUID> deliveredIds = new HashSet<>();
        UUID lastSeenUuid = parseUuidOrNull(lastEventId);
        if (lastSeenUuid != null) {
            deliveredIds.add(lastSeenUuid);
        }

        // 1. Zuerst alle beim Verbindungsaufbau bereits verpassten Nachrichten senden.
        for (MessageDto missed : missedMessages) {
            if (!sendIfNotDelivered(missed, deliveredIds)) {
                return false;
            }
        }

        // 2. Danach alle Live-Nachrichten abarbeiten, die waehrend Schritt 1 eingetroffen sind.
        // Erst wenn der Zwischenpuffer leer ist, schalten wir atomar auf Direktzustellung um.
        while (true) {
            List<MessageDto> drainedMessages;
            synchronized (stateLock) {
                if (closed) {
                    return false;
                }
                if (pendingLiveMessages.isEmpty()) {
                    catchUpComplete = true;
                    return true;
                }
                drainedMessages = new ArrayList<>(pendingLiveMessages);
                pendingLiveMessages.clear();
            }

            for (MessageDto pending : drainedMessages) {
                if (!sendIfNotDelivered(pending, deliveredIds)) {
                    return false;
                }
            }
        }
    }

    /**
     * Nimmt eine neue Live-Nachricht vom RabbitMQ-Listener entgegen.
     * Solange der Client noch verpasste Nachrichten nachholt, wird die Nachricht zwischengespeichert;
     * danach wird sie direkt ueber den SseEmitter gesendet.
     *
     * @param message die neu eingetroffene Chat-Nachricht
     * @return true, wenn die Session aktiv bleibt; false, wenn der Client getrennt ist und entfernt werden muss
     */
    public boolean deliverLiveMessage(MessageDto message) {
        synchronized (stateLock) {
            if (closed) {
                return false;
            }
            if (!catchUpComplete) {
                pendingLiveMessages.add(message);
                return true;
            }
        }

        boolean sent = writeSseEvent(message);
        return sent;
    }

    /**
     * Sendet eine Nachricht nur dann, wenn ihre ID in dieser Nachlieferung noch nicht gesendet wurde.
     *
     * @param message      die zu sendende Nachricht
     * @param deliveredIds Menge bereits gesendeter Nachrichten-IDs
     * @return true bei Erfolg oder uebersprungenem Duplikat, false bei Verbindungsabbruch
     */
    private boolean sendIfNotDelivered(MessageDto message, Set<UUID> deliveredIds) {
        if (message == null) {
            return true;
        }
        UUID messageId = message.getId();
        if (messageId != null && deliveredIds.contains(messageId)) {
            return true;
        }

        boolean sent = writeSseEvent(message);
        if (!sent) {
            return false;
        }

        if (messageId != null) {
            deliveredIds.add(messageId);
        }
        return true;
    }

    /**
     * Sendet einen harmlosen SSE-Kommentar (: connected), den jeder SSE-Client gemaess Standard ignoriert,
     * damit die HTTP-Antwortheader sofort gesendet werden.
     *
     * @return true bei Erfolg, false bei einem Fehler
     */
    private boolean sendInitialComment() {
        try {
            synchronized (sendLock) {
                SseEmitter.SseEventBuilder commentEvent = SseEmitter.event().comment("connected");
                emitter.send(commentEvent);
            }
            return true;
        } catch (IOException | IllegalStateException exception) {
            log.debug("SSE-Verbindung fuer Raum {} beim Initialisieren bereits geschlossen.", roomId);
            markClosed();
            return false;
        }
    }

    /**
     * Schreibt genau ein SSE-Ereignis mit id: und JSON-data: threadsicher in den SseEmitter.
     *
     * @param message die zu sendende Chat-Nachricht
     * @return true bei erfolgreichem Versand, false bei Verbindungsabbruch
     */
    private boolean writeSseEvent(MessageDto message) {
        try {
            SseEmitter.SseEventBuilder eventBuilder = SseEmitter.event();
            if (message.getId() != null) {
                String idText = message.getId().toString();
                eventBuilder.id(idText);
            }
            eventBuilder.data(message, MediaType.APPLICATION_JSON);

            synchronized (sendLock) {
                emitter.send(eventBuilder);
            }
            return true;
        } catch (IOException | IllegalStateException exception) {
            log.debug("SSE-Client in Raum {} nicht mehr erreichbar und wird entfernt.", roomId);
            markClosed();
            return false;
        }
    }

    /**
     * Parst einen String fehlertolerant als UUID.
     *
     * @param rawUuid moeglicher UUID-String oder null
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
}
