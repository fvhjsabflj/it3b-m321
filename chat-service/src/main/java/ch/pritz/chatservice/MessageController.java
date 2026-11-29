package ch.pritz.chatservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * REST-Controller zum Entgegennehmen neuer Chat-Nachrichten.
 * Unterstuetzt sowohl POST /messages (Bewertung 1 & 2) als auch POST /api/messages (PLANUNG.md).
 */
@RestController
public class MessageController {

    private static final Logger log = LoggerFactory.getLogger(MessageController.class);

    private final MessagePublishService publishService;

    /**
     * Erstellt den Controller mit dem Service fuer das Publizieren an RabbitMQ.
     *
     * @param publishService der Service zum Publizieren neuer Nachrichten
     */
    public MessageController(MessagePublishService publishService) {
        this.publishService = publishService;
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
