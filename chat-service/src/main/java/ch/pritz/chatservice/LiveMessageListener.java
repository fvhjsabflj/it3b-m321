package ch.pritz.chatservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * RabbitMQ-Listener fuer die instanzspezifische Live-Queue.
 * Nimmt jede ueber den Fanout-Exchange verteilte Nachricht entgegen und reicht sie
 * an die RoomStreamRegistry zur sofortigen SSE-Zustellung weiter.
 */
@Component
public class LiveMessageListener {

    private static final Logger log = LoggerFactory.getLogger(LiveMessageListener.class);

    private final RoomStreamRegistry roomStreamRegistry;

    /**
     * Erstellt den Listener mit der zentralen Raum- und SSE-Verwaltung.
     *
     * @param roomStreamRegistry Registry fuer aktive SSE-Clients und Raum-Puffer
     */
    public LiveMessageListener(RoomStreamRegistry roomStreamRegistry) {
        this.roomStreamRegistry = roomStreamRegistry;
    }

    /**
     * Konsumiert eine einzelne Chat-Nachricht aus der exklusiven Queue dieser Instanz
     * und stoesst den Broadcast an alle lokalen Clients im gleichen Raum an.
     *
     * @param message die aus RabbitMQ empfangene Chat-Nachricht
     */
    @RabbitListener(queues = "#{instanceDeliveryQueue.name}")
    public void onLiveMessage(MessageDto message) {
        if (message == null || message.getRoomId() == null) {
            log.warn("Ungueltige Live-Nachricht ohne roomId ignoriert.");
            return;
        }
        roomStreamRegistry.broadcastMessage(message);
    }
}
