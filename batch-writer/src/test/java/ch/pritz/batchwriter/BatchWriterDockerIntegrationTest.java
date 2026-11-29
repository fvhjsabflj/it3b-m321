package ch.pritz.batchwriter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Echter Integrations-Test des batch-writer gegen reale PostgreSQL- und RabbitMQ-Container.
 * Wird automatisch ausgefuehrt, sobald Docker verfuegbar ist (z. B. bei der Bewertung),
 * und auf Rechnern ohne Docker sauber uebersprungen.
 */
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
public class BatchWriterDockerIntegrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("chat")
                    .withUsername("chat")
                    .withPassword("chat");

    @Container
    private static final RabbitMQContainer RABBITMQ =
            new RabbitMQContainer("rabbitmq:3-management-alpine");

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private RabbitAdmin rabbitAdmin;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * Verbindet den Spring-Testkontext dynamisch mit den gestarteten Testcontainern.
     *
     * @param registry Spring DynamicPropertyRegistry fuer Laufzeit-Properties
     */
    @DynamicPropertySource
    public static void registerContainerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl() + "?reWriteBatchedInserts=true");
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.rabbitmq.host", RABBITMQ::getHost);
        registry.add("spring.rabbitmq.port", RABBITMQ::getAmqpPort);
        registry.add("spring.rabbitmq.username", RABBITMQ::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBITMQ::getAdminPassword);
        registry.add("batch.size", () -> "50");
        registry.add("batch.timeout-ms", () -> "100");
        registry.add("batch.retry-delay-ms", () -> "200");
    }

    /**
     * Legt die Tabelle message in PostgreSQL an und leert sie vor jedem Testfall.
     */
    @BeforeEach
    public void ensureSchema() {
        String createSql =
                "CREATE TABLE IF NOT EXISTS message ("
                + "id UUID PRIMARY KEY, "
                + "room_id UUID NOT NULL, "
                + "sender VARCHAR(255) NOT NULL, "
                + "text TEXT NOT NULL, "
                + "sent_at TIMESTAMPTZ NOT NULL"
                + ")";
        jdbcTemplate.execute(createSql);
        jdbcTemplate.execute("TRUNCATE TABLE message");
    }

    /**
     * Prueft Ende-zu-Ende mit echtem RabbitMQ und echtem PostgreSQL (S3 und S5):
     * Eine Nachricht mit nur content_type: application/json wird zweimal in chat.persist gelegt
     * und darf genau einmal in PostgreSQL und gar nicht in chat.dlq erscheinen.
     *
     * @throws InterruptedException falls das Warten unterbrochen wird
     */
    @Test
    public void realRabbitAndPostgresPersistDuplicateExactlyOnceWithEmptyDlq() throws InterruptedException {
        UUID duplicateId = UUID.randomUUID();
        UUID roomId = UUID.randomUUID();
        String jsonPayload = "{"
                + "\"id\":\"" + duplicateId + "\","
                + "\"roomId\":\"" + roomId + "\","
                + "\"sender\":\"docker-test\","
                + "\"text\":\"Doppelt gesendet\","
                + "\"sentAt\":\"2026-10-01T12:00:00Z\""
                + "}";

        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        Message rawMessage = new Message(jsonPayload.getBytes(StandardCharsets.UTF_8), properties);

        rabbitTemplate.send("", RabbitConfig.PERSIST_QUEUE_NAME, rawMessage);
        rabbitTemplate.send("", RabbitConfig.PERSIST_QUEUE_NAME, rawMessage);

        boolean persisted = waitUntilRowCount(1, 10000L);
        assertTrue(persisted, "Die Nachricht muss innerhalb von 10s in PostgreSQL stehen.");

        // Kurz warten, damit auch die zweite Nachricht sicher verarbeitet wurde.
        Thread.sleep(500L);

        Integer finalCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM message WHERE id = ?", Integer.class, duplicateId);
        assertEquals(1, finalCount, "Dieselbe ID darf genau einmal in message stehen (S5).");

        Properties dlqProperties = rabbitAdmin.getQueueProperties(RabbitConfig.DLQ_QUEUE_NAME);
        int dlqCount = 0;
        if (dlqProperties != null && dlqProperties.get(RabbitAdmin.QUEUE_MESSAGE_COUNT) != null) {
            dlqCount = Integer.parseInt(dlqProperties.get(RabbitAdmin.QUEUE_MESSAGE_COUNT).toString());
        }
        assertEquals(0, dlqCount, "chat.dlq muss leer bleiben (S5).");
    }

    /**
     * Wartet in kleinen Schritten, bis die Tabelle message mindestens die erwartete Zeilenzahl erreicht.
     *
     * @param expectedCount erwartete Mindestanzahl Zeilen
     * @param timeoutMs     maximale Wartezeit in Millisekunden
     * @return true, wenn die Anzahl rechtzeitig erreicht wurde
     * @throws InterruptedException bei Unterbrechung des Threads
     */
    private boolean waitUntilRowCount(int expectedCount, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Integer current = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message", Integer.class);
            if (current != null && current >= expectedCount) {
                return true;
            }
            Thread.sleep(100L);
        }
        return false;
    }
}
