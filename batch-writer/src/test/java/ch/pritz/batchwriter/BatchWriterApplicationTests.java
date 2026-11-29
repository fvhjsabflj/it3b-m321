package ch.pritz.batchwriter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Umfassende Tests fuer den batch-writer ueber alle Szenarien der Bewertung 1 (S3-S7).
 * Nutzt eine echte H2-Datenbank im PostgreSQL-Kompatibilitaetsmodus mit realem SQL,
 * echten Transaktionen und echter JSON-Deserialisierung, damit die Tests in jedem
 * Umfeld schnell und reproduzierbar laufen.
 */
public class BatchWriterApplicationTests {

    private CountingDataSource dataSource;
    private JdbcTemplate jdbcTemplate;
    private TransactionTemplate transactionTemplate;
    private MessageWriterRepository repository;
    private RecordingRabbitTemplate dlqRecorder;

    /**
     * Erstellt vor jedem Test eine frische In-Memory-Datenbank im PostgreSQL-Modus
     * mit exakt der Tabelle message aus db/01-schema.sql.
     */
    @BeforeEach
    public void setUp() {
        String dbName = "chat_test_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource h2DataSource = new JdbcDataSource();
        h2DataSource.setURL("jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        h2DataSource.setUser("sa");
        h2DataSource.setPassword("");

        dataSource = new CountingDataSource(h2DataSource);
        jdbcTemplate = new JdbcTemplate(dataSource);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        transactionTemplate = new TransactionTemplate(transactionManager);
        repository = new MessageWriterRepository(jdbcTemplate);
        dlqRecorder = new RecordingRabbitTemplate();

        String createTableSql =
                "CREATE TABLE message ("
                + "id UUID PRIMARY KEY, "
                + "room_id UUID NOT NULL, "
                + "sender VARCHAR(255) NOT NULL, "
                + "text TEXT NOT NULL, "
                + "sent_at TIMESTAMP WITH TIME ZONE NOT NULL"
                + ")";
        jdbcTemplate.execute(createTableSql);
        dataSource.resetCommitCount();
    }

    /**
     * Prueft Szenario S3 und S4: 1000 Nachrichten werden in 2 Batches zu je 500
     * vollstaendig gespeichert und benoetigen dafuer nur 2 Transaktionen (<= 100).
     */
    @Test
    public void batchInsertPersists1000MessagesWithinTransactionLimit() {
        MessageListener listener = new MessageListener(repository, dlqRecorder, 10L);
        UUID roomId = UUID.randomUUID();
        List<MessageDto> firstBatch = createMessages(roomId, "alice", 0, 500);
        List<MessageDto> secondBatch = createMessages(roomId, "alice", 500, 500);

        dataSource.resetCommitCount();
        transactionTemplate.executeWithoutResult(status -> listener.receiveBatch(firstBatch));
        transactionTemplate.executeWithoutResult(status -> listener.receiveBatch(secondBatch));

        Integer totalRows = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message", Integer.class);
        assertEquals(1000, totalRows, "Alle 1000 Nachrichten muessen gespeichert sein (S3).");
        assertTrue(dataSource.getCommitCount() <= 100,
                "Es duerfen hoechstens 100 Transaktionen ausgefuehrt werden (S4).");
        assertEquals(2, dataSource.getCommitCount(),
                "Bei Batch-Groesse 500 sollen 1000 Nachrichten genau 2 Transaktionen brauchen.");
        assertEquals(0, dlqRecorder.getSentMessages().size(),
                "Bei gueltigen Nachrichten darf nichts in chat.dlq landen.");
    }

    /**
     * Prueft Szenario S5: Dieselbe Nachricht zweimal verarbeitet erzeugt genau eine Zeile
     * in der Tabelle message und wirft keinen Fehler (nichts in chat.dlq).
     */
    @Test
    public void duplicateMessageCreatesSingleRowAndNothingInDlq() {
        MessageListener listener = new MessageListener(repository, dlqRecorder, 10L);
        UUID messageId = UUID.randomUUID();
        UUID roomId = UUID.randomUUID();
        Instant sentAt = Instant.parse("2026-10-01T10:15:30Z");

        MessageDto firstCopy = new MessageDto(messageId, roomId, "user1", "Hallo Welt", sentAt);
        MessageDto secondCopy = new MessageDto(messageId, roomId, "user1", "Hallo Welt", sentAt);

        List<MessageDto> firstBatch = new ArrayList<>();
        firstBatch.add(firstCopy);
        firstBatch.add(secondCopy);

        // 1. Duplikat innerhalb derselben Batch
        listener.receiveBatch(firstBatch);

        // 2. Dasselbe Duplikat noch einmal in einer spaeteren Batch
        List<MessageDto> secondBatch = new ArrayList<>();
        secondBatch.add(secondCopy);
        listener.receiveBatch(secondBatch);

        Integer rowCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM message WHERE id = ?", Integer.class, messageId);
        assertEquals(1, rowCount, "Ein Duplikat darf nur genau eine Zeile erzeugen (S5).");
        assertEquals(0, dlqRecorder.getSentMessages().size(),
                "Ein Duplikat darf niemals in chat.dlq landen (S5).");
    }

    /**
     * Prueft den JSON-Vertrag aus Szenario S5: Eine rohe JSON-Nachricht, die NUR den Header
     * content_type: application/json (ohne __TypeId__) traegt, wird sauber in MessageDto konvertiert.
     */
    @Test
    public void jsonConverterDeserializesRawJsonWithoutTypeIdHeader() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        RabbitConfig config = new RabbitConfig(500, 200L);
        Jackson2JsonMessageConverter converter = config.jsonMessageConverter(objectMapper);

        UUID expectedId = UUID.fromString("aaaaaaaa-1111-2222-3333-444444444444");
        UUID expectedRoomId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        String rawJson = "{"
                + "\"id\":\"aaaaaaaa-1111-2222-3333-444444444444\","
                + "\"roomId\":\"11111111-1111-1111-1111-111111111111\","
                + "\"sender\":\"tester\","
                + "\"text\":\"Direkt in chat.persist\","
                + "\"sentAt\":\"2026-10-01T12:00:00Z\""
                + "}";

        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        // Spring AMQP setzt inferredArgumentType automatisch anhand des @RabbitListener-Parameters List<MessageDto>.
        properties.setInferredArgumentType(MessageDto.class);
        Message amqpMessage = new Message(rawJson.getBytes(StandardCharsets.UTF_8), properties);

        Object converted = converter.fromMessage(amqpMessage);
        assertTrue(converted instanceof MessageDto, "Das Ergebnis muss ein MessageDto sein.");

        MessageDto dto = (MessageDto) converted;
        assertEquals(expectedId, dto.getId());
        assertEquals(expectedRoomId, dto.getRoomId());
        assertEquals("tester", dto.getSender());
        assertEquals("Direkt in chat.persist", dto.getText());
        assertEquals(Instant.parse("2026-10-01T12:00:00Z"), dto.getSentAt());
    }

    /**
     * Prueft Szenario S6: Zwei parallele batch-writer-Instanzen verarbeiten gleichzeitig
     * 1000 Nachrichten inklusive ueberlappender Duplikate ohne Datenverlust oder Dubletten.
     */
    @Test
    public void twoConcurrentInstancesPersistAllMessagesWithoutDuplicates() throws Exception {
        MessageListener instanceOne = new MessageListener(repository, dlqRecorder, 10L);
        MessageListener instanceTwo = new MessageListener(repository, dlqRecorder, 10L);

        UUID roomId = UUID.randomUUID();
        List<MessageDto> allMessages = createMessages(roomId, "sender", 0, 1000);

        List<MessageDto> batchOne = new ArrayList<>();
        List<MessageDto> batchTwo = new ArrayList<>();
        for (int index = 0; index < allMessages.size(); index++) {
            MessageDto message = allMessages.get(index);
            if (index % 2 == 0) {
                batchOne.add(message);
            } else {
                batchTwo.add(message);
            }
            // Zusaetzliche Ueberlappung simulieren (z. B. nach Requeue)
            if (index < 50) {
                batchTwo.add(message);
            }
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch startGate = new CountDownLatch(1);
        Future<?> workerOne = pool.submit(() -> {
            awaitLatch(startGate);
            instanceOne.receiveBatch(batchOne);
        });
        Future<?> workerTwo = pool.submit(() -> {
            awaitLatch(startGate);
            instanceTwo.receiveBatch(batchTwo);
        });

        startGate.countDown();
        workerOne.get();
        workerTwo.get();
        pool.shutdown();

        Integer totalRows = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message", Integer.class);
        assertEquals(1000, totalRows, "Beide Instanzen zusammen muessen exakt 1000 eindeutige Zeilen schreiben (S6).");
        assertEquals(0, dlqRecorder.getSentMessages().size());
    }

    /**
     * Prueft Szenario S7: Bei einem voruebergehenden Datenbankausfall wirft der Listener
     * die Exception weiter (kein ACK -> RabbitMQ stellt erneut zu) und verliert keine Nachricht.
     * Sobald die Datenbank wieder erreichbar ist, werden alle 300 Nachrichten ohne Neustart gespeichert.
     */
    @Test
    public void databaseOutageRequeuesWithoutDataLossAndRecoversAutomatically() {
        AtomicBoolean databaseDown = new AtomicBoolean(true);
        MessageWriterRepository flakyRepository = new MessageWriterRepository(jdbcTemplate) {
            /**
             * Simuliert einen Datenbankausfall, solange databaseDown aktiv ist.
             *
             * @param messages die zu speichernden Nachrichten
             */
            @Override
            public void saveAllInBatch(List<MessageDto> messages) {
                if (databaseDown.get()) {
                    throw new CannotGetJdbcConnectionException("Simulierter PostgreSQL-Ausfall (S7)");
                }
                super.saveAllInBatch(messages);
            }
        };

        MessageListener listener = new MessageListener(flakyRepository, dlqRecorder, 20L);
        UUID roomId = UUID.randomUUID();
        List<MessageDto> messages = createMessages(roomId, "outage-user", 0, 300);

        // Waehrend Postgres gestoppt ist: Exception muss fliegen (kein ACK, kein Verlust in DLQ).
        assertThrows(CannotGetJdbcConnectionException.class, () -> listener.receiveBatch(messages),
                "Bei DB-Ausfall muss eine Exception fliegen, damit RabbitMQ die Batch erneut zustellt.");
        assertEquals(0, dlqRecorder.getSentMessages().size(),
                "Bei DB-Ausfall duerfen Nachrichten nicht verworfen oder in chat.dlq geschoben werden.");

        Integer rowsDuringOutage = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message", Integer.class);
        assertEquals(0, rowsDuringOutage);

        // Postgres startet wieder -> derselbe Listener verarbeitet das erneut zugestellte Paket sauber.
        databaseDown.set(false);
        listener.receiveBatch(messages);

        Integer rowsAfterRecovery = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message", Integer.class);
        assertEquals(300, rowsAfterRecovery, "Nach DB-Neustart muessen alle 300 Nachrichten gespeichert sein (S7).");
    }

    /**
     * Prueft die Poison-Pill-Isolierung: Eine beschaedigte Nachricht ohne Pflichtfelder
     * wandert in chat.dlq, waehrend gueltige Nachrichten derselben Batch gespeichert werden.
     */
    @Test
    public void invalidMessageIsIsolatedToDeadLetterQueueWithoutBlockingValidMessages() {
        MessageListener listener = new MessageListener(repository, dlqRecorder, 10L);
        UUID roomId = UUID.randomUUID();
        List<MessageDto> mixedBatch = createMessages(roomId, "alice", 0, 5);
        MessageDto brokenMessage = new MessageDto(null, roomId, "alice", "ohne id", Instant.now());
        mixedBatch.add(brokenMessage);

        listener.receiveBatch(mixedBatch);

        Integer savedRows = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message", Integer.class);
        assertEquals(5, savedRows, "Alle 5 gueltigen Nachrichten muessen gespeichert werden.");
        assertEquals(1, dlqRecorder.getSentMessages().size(),
                "Genau die eine ungueltige Nachricht muss in chat.dlq landen.");
    }

    /**
     * Prueft die RabbitMQ-Queue-Deklarationen aus RabbitConfig:
     * chat.persist und chat.dlq muessen dauerhaft sein, und chat.persist verweist auf chat.dlq.
     */
    @Test
    public void rabbitConfigDeclaresDurablePersistAndDeadLetterQueues() {
        RabbitConfig config = new RabbitConfig(500, 200L);
        Queue persistQueue = config.chatPersistQueue();
        Queue dlqQueue = config.deadLetterQueue();

        assertEquals("chat.persist", persistQueue.getName());
        assertTrue(persistQueue.isDurable());
        assertEquals("chat.dlq", persistQueue.getArguments().get("x-dead-letter-routing-key"));

        assertEquals("chat.dlq", dlqQueue.getName());
        assertTrue(dlqQueue.isDurable());

        // Auch die Erkennung von transienten DB-Fehlern direkt pruefen.
        MessageListener listener = new MessageListener(repository, dlqRecorder, 10L);
        assertTrue(listener.isTransientDatabaseError(new DataAccessResourceFailureException("Verbindung weg")));
        assertNotNull(persistQueue.getArguments().get("x-dead-letter-exchange"));
    }

    /**
     * Erzeugt eine deterministische Liste von Test-Nachrichten fuer Batch-Tests.
     *
     * @param roomId Zielraum
     * @param sender Absendername
     * @param offset Startnummer fuer den Nachrichtentext
     * @param count  Anzahl zu erzeugender Nachrichten
     * @return Liste der erzeugten Nachrichten
     */
    private List<MessageDto> createMessages(UUID roomId, String sender, int offset, int count) {
        List<MessageDto> list = new ArrayList<>();
        Instant baseTime = Instant.parse("2026-10-01T12:00:00Z");
        for (int index = 0; index < count; index++) {
            UUID id = UUID.randomUUID();
            Instant timestamp = baseTime.plusMillis(offset + index);
            String text = "Nachricht #" + (offset + index);
            MessageDto message = new MessageDto(id, roomId, sender, text, timestamp);
            list.add(message);
        }
        return list;
    }

    /**
     * Wartet auf ein CountDownLatch, um gleichzeitigen Start mehrerer Threads zu koordinieren.
     *
     * @param latch das Start-Latch
     */
    private void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Einfaches Recording-RabbitTemplate fuer Tests ohne laufenden Broker.
     * Merkt sich alle an chat.dlq gesendeten Nachrichten zur Ueberpruefung.
     */
    private static class RecordingRabbitTemplate extends RabbitTemplate {

        private final List<Object> sentMessages = new ArrayList<>();

        /**
         * Zeichnet jede versendete Nachricht in einer internen Liste auf.
         *
         * @param exchange   Ziel-Exchange
         * @param routingKey Ziel-Routing-Key
         * @param object     Nachrichtenobjekt
         */
        @Override
        public void convertAndSend(String exchange, String routingKey, Object object) {
            sentMessages.add(object);
        }

        /**
         * Gibt alle aufgezeichneten Nachrichten zurueck.
         *
         * @return Liste der aufgezeichneten Nachrichten
         */
        public List<Object> getSentMessages() {
            return sentMessages;
        }
    }

    /**
     * DataSource-Wrapper, der zaehlt, wie viele Transaktionen (commit-Aufrufe)
     * an der Datenbank ausgefuehrt wurden (Ueberpruefung von Szenario S4).
     */
    private static class CountingDataSource extends DelegatingDataSource {

        private final AtomicInteger commitCount = new AtomicInteger(0);

        /**
         * Erstellt den Wrapper rund um eine bestehende DataSource.
         *
         * @param targetDataSource die eigentliche DataSource (H2)
         */
        public CountingDataSource(DataSource targetDataSource) {
            super(targetDataSource);
        }

        /**
         * Liefert eine Connection, deren commit()-Aufrufe gezaehlt werden.
         *
         * @return eine JDBC-Verbindung mit Commit-Zaehler
         * @throws SQLException bei Verbindungsfehlern
         */
        @Override
        public Connection getConnection() throws SQLException {
            Connection delegate = super.getConnection();
            return createCountingProxy(delegate);
        }

        /**
         * Setzt den Transaktionszaehler vor einer Messung auf Null zurueck.
         */
        public void resetCommitCount() {
            commitCount.set(0);
        }

        /**
         * Gibt die Anzahl gezaehlter Transaktions-Commits zurueck.
         *
         * @return Anzahl Commits
         */
        public int getCommitCount() {
            return commitCount.get();
        }

        /**
         * Erzeugt einen kleinen Proxy fuer java.sql.Connection, der commit()-Aufrufe zaehlt
         * und das PostgreSQL-spezifische "ON CONFLICT (id) DO NOTHING" fuer H2 in das
         * semantisch identische "ON CONFLICT DO NOTHING" uebersetzt.
         *
         * @param delegate die echte JDBC-Connection
         * @return die umhuellte Connection
         */
        private Connection createCountingProxy(Connection delegate) {
            ClassLoader classLoader = Connection.class.getClassLoader();
            Class<?>[] interfaces = new Class<?>[]{Connection.class};
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(
                    classLoader,
                    interfaces,
                    (instance, method, args) -> {
                        if ("commit".equals(method.getName())) {
                            commitCount.incrementAndGet();
                        }
                        if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0) {
                            if (args[0] instanceof String sql && sql.contains("ON CONFLICT (id) DO NOTHING")) {
                                args[0] = sql.replace("ON CONFLICT (id) DO NOTHING", "ON CONFLICT DO NOTHING");
                            }
                        }
                        try {
                            return method.invoke(delegate, args);
                        } catch (java.lang.reflect.InvocationTargetException invocationException) {
                            throw invocationException.getTargetException();
                        }
                    });
            return (Connection) proxy;
        }
    }
}
