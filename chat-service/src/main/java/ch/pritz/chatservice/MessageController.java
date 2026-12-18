package ch.pritz.chatservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * REST-Controller zum Senden neuer Chat-Nachrichten und Lesen des Raumverlaufs.
 * Unterstuetzt sowohl /messages (Bewertung 1 & 2) als auch /api/messages (PLANUNG.md & Web-UI).
 */
@RestController
public class MessageController {

    private static final Logger log = LoggerFactory.getLogger(MessageController.class);
    private static final int MAX_HISTORY_LIMIT = 200;

    private final MessagePublishService publishService;
    private final MessageHistoryRepository historyRepository;
    private final RoomStreamRegistry roomStreamRegistry;

    /**
     * Erstellt den Controller mit Publish-Service, Lese-Repository und Live-Puffer.
     *
     * @param publishService     der Service zum Publizieren neuer Nachrichten an RabbitMQ
     * @param historyRepository  das Lese-Repository fuer gespeicherte Nachrichten aus PostgreSQL
     * @param roomStreamRegistry die Live-Registry fuer juengste, noch nicht gebatchte Nachrichten
     */
    @Autowired
    public MessageController(
            MessagePublishService publishService,
            MessageHistoryRepository historyRepository,
            RoomStreamRegistry roomStreamRegistry) {
        this.publishService = publishService;
        this.historyRepository = historyRepository;
        this.roomStreamRegistry = roomStreamRegistry;
    }

    /**
     * Komfort-Konstruktor fuer reine Sende-Unit-Tests ohne History-Repository.
     *
     * @param publishService der Service zum Publizieren neuer Nachrichten
     */
    public MessageController(MessagePublishService publishService) {
        this(publishService, null, null);
    }

    /**
     * Liefert die juengsten Nachrichten eines Raums in chronologischer Reihenfolge (aelteste zuerst).
     * Kombiniert gespeicherte Zeilen aus PostgreSQL mit dem In-Memory-Puffer ohne Duplikate,
     * damit auch Nachrichten aus dem letzten 200-ms-Batch-Fenster sofort sichtbar sind.
     *
     * @param roomId die ID des gewuenschten Chat-Raums
     * @param limit  maximale Anzahl Nachrichten (1 bis 200, Standard 100)
     * @return chronologische Liste der Nachrichten dieses Raums
     */
    @GetMapping({"/messages", "/api/messages"})
    public List<MessageDto> getHistory(
            @RequestParam("roomId") UUID roomId,
            @RequestParam(name = "limit", defaultValue = "100") int limit) {
        if (limit < 1 || limit > MAX_HISTORY_LIMIT) {
            log.warn("Ungueltiges limit {} fuer Verlauf von Raum {} abgelehnt.", limit, roomId);
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "limit muss zwischen 1 und " + MAX_HISTORY_LIMIT + " liegen");
        }

        List<MessageDto> merged = new ArrayList<>();
        Set<UUID> seenIds = new HashSet<>();

        if (historyRepository != null) {
            List<MessageDto> persisted = historyRepository.findLatestChronological(roomId, limit);
            appendUniqueMessages(merged, seenIds, persisted);
        }

        if (roomStreamRegistry != null) {
            List<MessageDto> recentInMemory = roomStreamRegistry.getRecentMessages(roomId, limit);
            appendUniqueMessages(merged, seenIds, recentInMemory);
        }

        if (merged.size() > limit) {
            List<MessageDto> trimmed = new ArrayList<>(limit);
            int startIndex = merged.size() - limit;
            for (int index = startIndex; index < merged.size(); index++) {
                trimmed.add(merged.get(index));
            }
            return trimmed;
        }

        return merged;
    }

    /**
     * Nimmt eine neue Chat-Nachricht entgegen, prueft alle Pflichtfelder und publiziert sie
     * ueber RabbitMQ. Antwortet mit 202 Accepted, weil die Speicherung asynchron im batch-writer erfolgt.
     *
     * @param request der JSON-Request-Body mit roomId, sender und text
     * @return HTTP 202 Accepted mit der vollstaendigen Nachricht (inkl. id und sentAt)
     */
    @PostMapping({"/messages", "/api/messages"})
    public ResponseEntity<MessageDto> sendMessage(@RequestBody NewMessageRequest request) {
        validateRequest(request);

        MessageDto published = publishService.publishMessage(request);
        log.info("Nachricht {} von {} fuer Raum {} angenommen.",
                published.getId(), published.getSender(), published.getRoomId());

        ResponseEntity<MessageDto> response = ResponseEntity.accepted().body(published);
        return response;
    }

    /**
     * Fuegt Nachrichten aus einer Quelle nur dann an die Zielliste an, wenn ihre ID noch nicht vorkam.
     *
     * @param target  Zielliste
     * @param seenIds bereits bekannte Nachrichten-IDs
     * @param source  hinzuzufuegende Nachrichten
     */
    private void appendUniqueMessages(List<MessageDto> target, Set<UUID> seenIds, List<MessageDto> source) {
        for (MessageDto message : source) {
            UUID messageId = message.getId();
            if (messageId == null || seenIds.add(messageId)) {
                target.add(message);
            }
        }
    }

    /**
     * Validiert die Pflichtfelder einer eingehenden Sendeanfrage vor dem Publizieren.
     *
     * @param request die zu pruefende Anfrage
     */
    private void validateRequest(NewMessageRequest request) {
        if (request == null) {
            log.warn("Leere Sendeanfrage abgelehnt.");
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Anfrage darf nicht leer sein");
        }
        if (request.getRoomId() == null) {
            log.warn("Sendeanfrage ohne roomId abgelehnt.");
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "roomId fehlt");
        }
        if (request.getSender() == null || request.getSender().isBlank()) {
            log.warn("Sendeanfrage ohne sender fuer Raum {} abgelehnt.", request.getRoomId());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "sender darf nicht leer sein");
        }
        if (request.getText() == null || request.getText().isBlank()) {
            log.warn("Sendeanfrage mit leerem Text fuer Raum {} abgelehnt.", request.getRoomId());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text darf nicht leer sein");
        }
    }
}
