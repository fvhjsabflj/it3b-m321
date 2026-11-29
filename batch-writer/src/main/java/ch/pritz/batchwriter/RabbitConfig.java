package ch.pritz.batchwriter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.DefaultJackson2JavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.Jackson2JavaTypeMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Konfiguriert RabbitMQ-Queues, JSON-Deserialisierung und Batch-Konsum fuer den batch-writer.
 * Stellt sicher, dass Prefetch >= Batch-Groesse gilt und Nachrichten ohne __TypeId__-Header
 * (Szenario S5) direkt als MessageDto eingelesen werden koennen.
 */
@Configuration
public class RabbitConfig {

    /** Name der dauerhaften Queue, aus der der batch-writer konsumiert. */
    public static final String PERSIST_QUEUE_NAME = "chat.persist";

    /** Name der Dead-Letter-Queue fuer endgueltig unverarbeitbare Nachrichten. */
    public static final String DLQ_QUEUE_NAME = "chat.dlq";

    private final int batchSize;
    private final long batchTimeoutMs;

    /**
     * Liest Batch-Groesse und Zeitfenster aus der Konfiguration (application.yaml / Umgebungsvariablen).
     *
     * @param batchSize      maximale Anzahl Nachrichten pro Datenbank-Batch
     * @param batchTimeoutMs maximales Warten in Millisekunden, bis eine Teil-Batch geschrieben wird
     */
    public RabbitConfig(
            @Value("${batch.size:500}") int batchSize,
            @Value("${batch.timeout-ms:200}") long batchTimeoutMs) {
        this.batchSize = batchSize;
        this.batchTimeoutMs = batchTimeoutMs;
    }

    /**
     * Deklariert die dauerhafte Dead-Letter-Queue chat.dlq.
     * Hier landen ausschliesslich defekte Nachrichten (Poison Pills), niemals Duplikate.
     *
     * @return die konfigurierte Dead-Letter-Queue
     */
    @Bean
    public Queue deadLetterQueue() {
        Queue queue = QueueBuilder.durable(DLQ_QUEUE_NAME).build();
        return queue;
    }

    /**
     * Deklariert die dauerhafte Persistenz-Queue chat.persist mit Weiterleitung auf chat.dlq.
     * Dauerhaft (durable) bedeutet, dass Nachrichten auch einen Broker-Neustart ueberleben.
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
     * Erstellt den zentralen Jackson-ObjectMapper mit JavaTimeModule fuer ISO-8601-Zeitstempel.
     * Da der batch-writer bewusst ohne spring-boot-starter-web laeuft, stellt er die Bean selbst bereit.
     *
     * @return der konfigurierte ObjectMapper
     */
    @Bean
    public ObjectMapper objectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return mapper;
    }

    /**
     * Konfiguriert den JSON-Converter auf Basis des ObjectMappers.
     * TypePrecedence.INFERRED sorgt dafuer, dass JSON auch ohne __TypeId__-Header (Szenario S5)
     * und trotz anderer Paketnamen im chat-service immer sauber in MessageDto gewandelt wird.
     *
     * @param objectMapper der konfigurierte ObjectMapper mit JavaTimeModule
     * @return der konfigurierte JSON-MessageConverter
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
     * Konfiguriert die Listener-Container-Factory fuer gebuendeltes Konsumieren.
     * Wichtig: prefetchCount muss mindestens so gross wie batchSize sein, sonst kann der
     * Consumer nie eine volle Batch sammeln und laeuft dauernd ins Timeout (PLANUNG.md 2.3).
     *
     * @param connectionFactory    RabbitMQ-Verbindungsfabrik von Spring Boot
     * @param jsonMessageConverter JSON-Wandler fuer eintreffende Nachrichten
     * @return die konfigurierte Listener-Container-Factory
     */
    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory,
            Jackson2JsonMessageConverter jsonMessageConverter) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(jsonMessageConverter);

        // Consumer-seitiges Buendeln aktivieren: 500 Nachrichten oder 200 ms, was zuerst eintritt.
        factory.setConsumerBatchEnabled(true);
        factory.setBatchSize(batchSize);
        factory.setPrefetchCount(batchSize);
        factory.setReceiveTimeout(batchTimeoutMs);
        factory.setDeBatchingEnabled(true);

        // Standardmaessig bei Fehlern erneut in die Queue stellen (wichtig fuer DB-Ausfall S7).
        factory.setDefaultRequeueRejected(true);

        return factory;
    }
}
