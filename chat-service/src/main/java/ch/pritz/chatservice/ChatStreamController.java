package ch.pritz.chatservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

/**
 * HTTP-Controller fuer den Server-Sent-Events-Endpunkt GET /stream.
 * Haelt die Web-Schicht schlank und delegiert Raumverwaltung, Pufferung und Zustellung
 * vollstaendig an die RoomStreamRegistry.
 */
@RestController
public class ChatStreamController {

    private static final Logger log = LoggerFactory.getLogger(ChatStreamController.class);

    private final RoomStreamRegistry roomStreamRegistry;

    /**
     * Erstellt den SSE-Controller mit der injizierten RoomStreamRegistry.
     *
     * @param roomStreamRegistry zentrale Verwaltung fuer aktive SSE-Clients
     */
    public ChatStreamController(RoomStreamRegistry roomStreamRegistry) {
        this.roomStreamRegistry = roomStreamRegistry;
    }

    /**
     * Oeffnet einen dauerhaften Server-Sent-Events-Stream fuer den angegebenen Chat-Raum.
     * Uebergibt optional den Header Last-Event-ID, um verpasste Nachrichten nach einem
     * Verbindungsabbruch lueckenlos und in Reihenfolge nachzuliefern (Szenario S7).
     *
     * @param roomId      die ID des gewuenschten Chat-Raums
     * @param lastEventId optionale Nachrichten-ID aus dem Last-Event-ID-Header
     * @return ein SseEmitter mit Content-Type text/event-stream
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @RequestParam("roomId") UUID roomId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        log.info("Neuer SSE-Client fuer Raum {} (Last-Event-ID={}).", roomId, lastEventId);
        SseEmitter emitter = roomStreamRegistry.registerClient(roomId, lastEventId);
        return emitter;
    }
}
