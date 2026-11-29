package ch.pritz.chatservice;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.DefaultJackson2JavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.UUID;

/**
 * Konfiguriert RabbitMQ fuer den chat-service:
 * - Fanout-Exchange chat.delivery fuer die Live-Verteilung an alle chat-service-Instanzen
 * - Eine exklusive, fluechtige und begrenzte Instanz-Queue pro laufender Instanz (S3, S4, S6)
 * - Dauerhafte Queues chat.persist und chat.dlq, damit Nachrichten auch bei gestopptem
 *   batch-writer sicher zwischengespeichert werden (Bewertung 1 S4, Bewertung 2 S5).
 */
@Configuration
public class FanoutRabbitConfig {

    /** Name des Fanout-Exchange fuer die Live-Zustellung an alle Instanzen. */
    public static final String EXCHANGE_NAME = "chat.delivery";

    /** Name der dauerhaften Persistenz-Queue fuer den batch-writer. */
    public static final String PERSIST_QUEUE_NAME = "chat.persist";

    /** Name der dauerhaften Dead-Letter-Queue. */
    public static final String DLQ_QUEUE_NAME = "chat.dlq";

    /** Praefix fuer instanzspezifische Live-Queues. */
    public static final String LIVE_QUEUE_PREFIX = "chat.live.";

    private final int liveQueueMaxLength;
    private final int liveQueuePrefetch;
    private final int liveQueueTtlMs;

    /**
     * Liest Queue-Grenzen und Prefetch-Einstellungen aus der Konfiguration.
     *
     * @param liveQueueMaxLength maximale Anzahl wartender (ready) Nachrichten in der Instanz-Queue
     * @param liveQueuePrefetch  maximale Anzahl unbestaetigter Nachrichten pro Consumer
     * @param liveQueueTtlMs     Lebensdauer einer Live-Nachricht in Millisekunden
     */
    public FanoutRabbitConfig(
            @Value("${live.queue.max-length:980}") int liveQueueMaxLength,
            @Value("${live.queue.prefetch:20}") int liveQueuePrefetch,
            @Value("${live.queue.ttl-ms:30000}") int liveQueueTtlMs) {
        this.liveQueueMaxLength = liveQueueMaxLength;
        this.liveQueuePrefetch = liveQueuePrefetch;
        this.liveQueueTtlMs = liveQueueTtlMs;
    }

    /**
     * Deklariert den dauerhaften Fanout-Exchange chat.delivery.
     * Ein Fanout-Exchange kopiert jede Nachricht an alle gebundenen Instanz-Queues.
     *
     * @return der konfigurierte Fanout-Exchange
     */
    @Bean
    public FanoutExchange chatDeliveryExchange() {
        FanoutExchange exchange = new FanoutExchange(EXCHANGE_NAME, true, false);
        return exchange;
    }

    /**
     * Deklariert die dauerhafte Dead-Letter-Queue chat.dlq mit identischen Attributen wie im batch-writer.
     *
     * @return die konfigurierte Dead-Letter-Queue
     */
    @Bean
    public Queue deadLetterQueue() {
        Queue queue = QueueBuilder.durable(DLQ_QUEUE_NAME).build();
        return queue;
    }

    /**
     * Deklariert die dauerhafte Persistenz-Queue chat.persist mit identischen Argumenten wie im batch-writer.
     * Sie ist bewusst NICHT an den Fanout-Exchange gebunden, sondern wird direkt beschrieben:
     * So haengen am Fanout-Exchange immer exakt so viele Queues wie laufende chat-service-Instanzen (S4).
     *
     * @return die konfigurierte Persistenz-Queue
     */
    @Bean
    public Queue chatPersistQueue() {
        Queue queue = QueueBuilder.durable(PERSIST_QUEUE_NAME)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", DLQ_QUEUE_NAME)
                .build();
        return queue;
    }

    /**
     * Erstellt die exklusive, nicht-dauerhafte, automatisch loeschbare Live-Queue fuer genau diese Instanz.
     * Beim Beenden der Instanz loescht RabbitMQ sie automatisch (S4).
     * Durch x-max-length (980) + drop-head und Prefetch (20) haelt eine pausierte Instanz
     * insgesamt niemals mehr als 1000 Nachrichten (S6).
     *
     * @return die instanzspezifische Live-Queue
     */
    @Bean
    public Queue instanceDeliveryQueue() {
        String uniqueQueueName = LIVE_QUEUE_PREFIX + UUID.randomUUID();
        Queue queue = QueueBuilder.nonDurable(uniqueQueueName)
                .exclusive()
                .autoDelete()
                .withArgument("x-max-length", liveQueueMaxLength)
                .withArgument("x-overflow", "drop-head")
                .withArgument("x-message-ttl", liveQueueTtlMs)
                .build();
        return queue;
    }

    /**
     * Bindet die instanzspezifische Live-Queue an den Fanout-Exchange chat.delivery.
     *
     * @param instanceDeliveryQueue die Queue dieser Instanz
     * @param chatDeliveryExchange  der zentrale Fanout-Exchange
     * @return das erstellte Binding
     */
    @Bean
    public Binding bindingInstanceQueue(Queue instanceDeliveryQueue, FanoutExchange chatDeliveryExchange) {
        Binding binding = BindingBuilder.bind(instanceDeliveryQueue).to(chatDeliveryExchange);
        return binding;
    }

    /**
     * Konfiguriert den JSON-Converter mit dem Spring-Boot-ObjectMapper.
     * TypePrecedence.INFERRED garantiert saubere Deserialisierung unabhaengig von Paketnamen.
     *
     * @param objectMapper der von Spring Boot konfigurierte ObjectMapper
     * @return der konfigurierte JSON-Converter
     */
    @Bean
    public Jackson2JsonMessageConverter jsonMessageConverter(ObjectMapper objectMapper) {
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter(objectMapper);
        DefaultJackson2JavaTypeMapper typeMapper = new DefaultJackson2JavaTypeMapper();
        typeMapper.setTypePrecedence(Jackson2JavaTypeMapper.TypePrecedence.INFERRED);
        converter.setJavaTypeMapper(typeMapper);
        converter.setAlwaysConvertToInferredType(true);
        return converter;
    }

    /**
     * Konfiguriert die Listener-Container-Factory fuer den Live-Consumer dieser Instanz.
     * Ein einzelner Consumer-Thread (Concurrency 1) bewahrt die exakte Reihenfolge eines Absenders (S3),
     * waehrend der begrenzte Prefetch zusammen mit x-max-length die Obergrenze von 1000 Nachrichten
     * bei pausierter Instanz garantiert (S6).
     *
     * @param connectionFactory    RabbitMQ-Verbindungsfabrik
     * @param jsonMessageConverter JSON-Converter fuer Nachrichten
     * @return die konfigurierte Listener-Container-Factory
     */
    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory,
            Jackson2JsonMessageConverter jsonMessageConverter) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(jsonMessageConverter);
        factory.setConcurrentConsumers(1);
        factory.setMaxConcurrentConsumers(1);
        factory.setPrefetchCount(liveQueuePrefetch);
        return factory;
    }
}
