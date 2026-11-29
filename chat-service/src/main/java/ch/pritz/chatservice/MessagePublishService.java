package ch.pritz.chatservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

/**
 * Service zum Annehmen und Publizieren neuer Chat-Nachrichten in RabbitMQ.
 * Schreibt bewusst NICHT in PostgreSQL, damit der Sende- und Anzeigeweg vollstaendig
 * von der Datenbank entkoppelt bleibt (PLANUNG.md 2.2, Szenario S5).
 */
@Service
public class MessagePublishService {

    private static final Logger log = LoggerFactory.getLogger(MessagePublishService.class);

    private final RabbitTemplate rabbitTemplate;

    /**
     * Erstellt den Service mit dem RabbitTemplate fuer das Publizieren an den Broker.
     *
     * @param rabbitTemplate Spring AMQP Template fuer RabbitMQ
     */
    public MessagePublishService(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    /**
     * Erzeugt eine vollstaendige Chat-Nachricht (mit UUID und UTC-Zeitstempel) und sendet sie
     * sowohl dauerhaft an chat.persist (Schreibweg) als auch an den Fanout-Exchange chat.delivery (Anzeigeweg).
     *
     * @param request die validierte Eingabeanfrage aus dem REST-Controller
     * @return die publizierte Nachricht inklusive vergebener ID und Zeitstempel
     */
    public MessageDto publishMessage(NewMessageRequest request) {
        UUID messageId = resolveMessageId(request);
        Instant sentAt = resolveSentAt(request);

        MessageDto message = new MessageDto(
                messageId,
                request.getRoomId(),
                request.getSender(),
                request.getText(),
                sentAt);

        // 1. Schreibweg: dauerhaft in chat.persist ablegen, damit der batch-writer sie spaeter speichert.
        MessagePostProcessor persistentProcessor = createPersistentPostProcessor();
        rabbitTemplate.convertAndSend("", FanoutRabbitConfig.PERSIST_QUEUE_NAME, message, persistentProcessor);

        // 2. Anzeigeweg: ueber den Fanout-Exchange sofort an alle laufenden chat-service-Instanzen verteilen.
        rabbitTemplate.convertAndSend(FanoutRabbitConfig.EXCHANGE_NAME, "", message);

        log.debug("Nachricht {} fuer Raum {} an chat.persist und {} publiziert.",
                messageId, request.getRoomId(), FanoutRabbitConfig.EXCHANGE_NAME);
        return message;
    }

    /**
     * Verwendet eine vorhandene Nachrichten-ID aus der Anfrage oder erzeugt eine neue UUID.
     *
     * @param request die eingehende Anfrage
     * @return eine gueltige, eindeutige UUID
     */
    private UUID resolveMessageId(NewMessageRequest request) {
        if (request.getId() != null) {
            return request.getId();
        }
        UUID generatedId = UUID.randomUUID();
        return generatedId;
    }

    /**
     * Verwendet einen vorhandenen Zeitstempel aus der Anfrage oder setzt den aktuellen UTC-Zeitpunkt.
     *
     * @param request die eingehende Anfrage
     * @return der Sendezeitpunkt als Instant
     */
    private Instant resolveSentAt(NewMessageRequest request) {
        if (request.getSentAt() != null) {
            return request.getSentAt();
        }
        Instant now = Instant.now();
        return now;
    }

    /**
     * Erstellt einen Post-Processor, der den Delivery-Mode fuer chat.persist auf PERSISTENT setzt,
     * damit Nachrichten auch bei einem Neustart von RabbitMQ erhalten bleiben.
     *
     * @return der konfigurierte MessagePostProcessor
     */
    private MessagePostProcessor createPersistentPostProcessor() {
        MessagePostProcessor processor = amqpMessage -> {
            amqpMessage.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            return amqpMessage;
        };
        return processor;
    }
}
