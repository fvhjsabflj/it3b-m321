package ch.pritz.chatservice;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Umfassende Tests fuer den chat-service ueber alle Szenarien der Bewertung 2 (S3-S7)
 * sowie die Sende-Schnittstelle POST /messages aus Bewertung 1.
 * Prueft Multi-Instanz-Verteilung, Raum-Isolation, Backpressure-Grenzen,
 * Last-Event-ID-Neuverbindung ohne Duplikate und sauberes Aufraeumen bei Disconnect.
 */
public class ChatServiceApplicationTests {

    private RecordingRabbitTemplate recordingRabbit;
    private MessagePublishService publishService;
    private RoomStreamRegistry roomStreamRegistry;
    private MockMvc mockMvc;

    /**
     * Initialisiert Controller, Publish-Service und Registry ohne externe Abhaengigkeiten.
     */
    @BeforeEach
    public void setUp() {
        recordingRabbit = new RecordingRabbitTemplate();
        publishService = new MessagePublishService(recordingRabbit);
        roomStreamRegistry = new RoomStreamRegistry(2000);

        MessageController messageController = new MessageController(publishService, null, roomStreamRegistry);
        ChatStreamController streamController = new ChatStreamController(roomStreamRegistry);
        mockMvc = MockMvcBuilders.standaloneSetup(messageController, streamController).build();
    }

    /**
     * Prueft POST /messages und POST /api/messages:
     * Gibt 202 Accepted mit vergebener UUID und Zeitstempel zurueck und publiziert
     * sowohl an chat.persist (Schreibweg) als auch an chat.delivery (Live-Anzeigeweg).
     *
     * @throws Exception bei MockMvc-Fehlern
     */
    @Test
    public void postMessagesPublishesToPersistQueueAndFanoutExchange() throws Exception {
        UUID roomId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        String requestBody = "{"
                + "\"roomId\":\"" + roomId + "\","
                + "\"sender\":\"alice\","
                + "\"text\":\"Hallo Live-Chat\""
                + "}";

        mockMvc.perform(post("/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.roomId").value(roomId.toString()))
                .andExpect(jsonPath("$.sender").value("alice"))
                .andExpect(jsonPath("$.text").value("Hallo Live-Chat"))
                .andExpect(jsonPath("$.sentAt").isNotEmpty());

        assertEquals(2, recordingRabbit.getPublishedCalls().size(),
                "Jede Nachricht muss an chat.persist und an den Fanout-Exchange gehen.");

        PublishedRecord firstCall = recordingRabbit.getPublishedCalls().get(0);
        PublishedRecord secondCall = recordingRabbit.getPublishedCalls().get(1);

        assertEquals("", firstCall.exchange);
        assertEquals(FanoutRabbitConfig.PERSIST_QUEUE_NAME, firstCall.routingKey);

        assertEquals(FanoutRabbitConfig.EXCHANGE_NAME, secondCall.exchange);
        assertEquals("", secondCall.routingKey);
    }

    /**
     * Prueft, dass ungueltige Sendeanfragen (z. B. leerer Text) mit 400 Bad Request
     * abgelehnt werden und nichts an RabbitMQ senden.
     *
     * @throws Exception bei MockMvc-Fehlern
     */
    @Test
    public void postMessagesRejectsBlankTextWithBadRequest() throws Exception {
        String invalidBody = "{"
                + "\"roomId\":\"11111111-1111-1111-1111-111111111111\","
                + "\"sender\":\"alice\","
                + "\"text\":\"   \""
                + "}";

        mockMvc.perform(post("/api/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidBody))
                .andExpect(status().isBadRequest());

        assertEquals(0, recordingRabbit.getPublishedCalls().size());
    }

    /**
     * Prueft Szenario S3 (Zwei Instanzen, Raum-Isolation, Reihenfolge pro Absender, keine Duplikate):
     * Zwei unabhaengige chat-service-Instanzen haengen am selben Fanout-Exchange.
     * Client 1 (Instanz A) und Client 2 (Instanz B) sind in Raum A, Client 3 in Raum B.
     * Je 200 Nachrichten fuer Raum A ueber jede Instanz -> beide Clients in Raum A erhalten
     * alle 400 Nachrichten genau einmal in korrekter Absender-Reihenfolge; Raum B erhaelt 0.
     */
    @Test
    public void twoInstancesDeliverAll400MessagesToRoomAAndZeroToRoomB() {
        RoomStreamRegistry instanceARegistry = new RoomStreamRegistry(2000);
        RoomStreamRegistry instanceBRegistry = new RoomStreamRegistry(2000);
        LiveMessageListener listenerA = new LiveMessageListener(instanceARegistry);
        LiveMessageListener listenerB = new LiveMessageListener(instanceBRegistry);

        UUID roomA = UUID.randomUUID();
        UUID roomB = UUID.randomUUID();

        CapturingSseEmitter clientA1 = new CapturingSseEmitter();
        CapturingSseEmitter clientA2 = new CapturingSseEmitter();
        CapturingSseEmitter clientB = new CapturingSseEmitter();

        instanceARegistry.registerSessionWithEmitter(roomA, clientA1, null);
        instanceBRegistry.registerSessionWithEmitter(roomA, clientA2, null);
        instanceARegistry.registerSessionWithEmitter(roomB, clientB, null);

        // Simuliert den Fanout-Exchange: jede publizierte Nachricht geht an beide Instanz-Listener.
        for (int index = 0; index < 200; index++) {
            MessageDto fromInstanceA = new MessageDto(
                    UUID.randomUUID(), roomA, "senderA", "A-" + index, Instant.now());
            MessageDto fromInstanceB = new MessageDto(
                    UUID.randomUUID(), roomA, "senderB", "B-" + index, Instant.now());

            listenerA.onLiveMessage(fromInstanceA);
            listenerB.onLiveMessage(fromInstanceA);

            listenerA.onLiveMessage(fromInstanceB);
            listenerB.onLiveMessage(fromInstanceB);
        }

        List<MessageDto> receivedByA1 = clientA1.getReceivedMessages();
        List<MessageDto> receivedByA2 = clientA2.getReceivedMessages();
        List<MessageDto> receivedByB = clientB.getReceivedMessages();

        assertEquals(400, receivedByA1.size(), "Client an Instanz A muss alle 400 Nachrichten erhalten (S3).");
        assertEquals(400, receivedByA2.size(), "Client an Instanz B muss alle 400 Nachrichten erhalten (S3).");
        assertEquals(0, receivedByB.size(), "Client in Raum B darf keine Nachricht aus Raum A erhalten (S3).");

        assertNoDuplicatesAndSenderOrder(receivedByA1, "senderA", 200);
        assertNoDuplicatesAndSenderOrder(receivedByA1, "senderB", 200);
        assertNoDuplicatesAndSenderOrder(receivedByA2, "senderA", 200);
        assertNoDuplicatesAndSenderOrder(receivedByA2, "senderB", 200);
    }

    /**
     * Prueft Szenario S4 und S6 auf Konfigurationsebene:
     * Jede Instanz deklariert eine eigene nicht-dauerhafte, exklusive, auto-delete Queue
     * am Fanout-Exchange chat.delivery mit x-max-length + prefetch <= 1000 und drop-head.
     * chat.persist und chat.dlq bleiben dauerhaft erhalten.
     */
    @Test
    public void fanoutConfigEnforcesExclusiveAutoDeleteAndMax1000Limit() {
        int maxLength = 980;
        int prefetch = 20;
        int ttlMs = 30000;
        FanoutRabbitConfig config = new FanoutRabbitConfig(maxLength, prefetch, ttlMs);

        FanoutExchange exchange = config.chatDeliveryExchange();
        Queue instanceQueueOne = config.instanceDeliveryQueue();
        Queue instanceQueueTwo = config.instanceDeliveryQueue();
        Binding binding = config.bindingInstanceQueue(instanceQueueOne, exchange);
        Queue persistQueue = config.chatPersistQueue();
        Queue dlqQueue = config.deadLetterQueue();

        assertEquals(FanoutRabbitConfig.EXCHANGE_NAME, exchange.getName());
        assertTrue(exchange.isDurable());

        // Zwei Instanzen muessen unterschiedliche, eindeutige Queue-Namen erhalten (S3/S4).
        assertFalse(instanceQueueOne.getName().equals(instanceQueueTwo.getName()),
                "Jede Instanz braucht einen eigenen Queue-Namen.");
        assertFalse(instanceQueueOne.isDurable(), "Instanz-Queue darf nicht durable sein (S4).");
        assertTrue(instanceQueueOne.isExclusive(), "Instanz-Queue muss exclusive sein (S4).");
        assertTrue(instanceQueueOne.isAutoDelete(), "Instanz-Queue muss auto-delete sein (S4).");
        assertEquals(exchange.getName(), binding.getExchange());

        // Grenze fuer pausierte Instanz (S6): ready (x-max-length) + unacked (prefetch) <= 1000.
        Object configuredMaxLength = instanceQueueOne.getArguments().get("x-max-length");
        assertEquals(980, configuredMaxLength);
        assertEquals("drop-head", instanceQueueOne.getArguments().get("x-overflow"));
        assertEquals(30000, instanceQueueOne.getArguments().get("x-message-ttl"));
        assertTrue(maxLength + prefetch <= 1000,
                "x-max-length plus Prefetch darf 1000 Nachrichten nicht ueberschreiten (S6).");

        // Persistenz-Queues bleiben dauerhaft bestehen (S4/S5).
        assertTrue(persistQueue.isDurable());
        assertTrue(dlqQueue.isDurable());
    }

    /**
     * Prueft Szenario S5: Live-Zustellung funktioniert vollstaendig ohne PostgreSQL und batch-writer.
     * Alle 100 Nachrichten landen sofort beim Client und parallel in chat.persist.
     */
    @Test
    public void liveDeliveryWorksWithoutDatabaseOrBatchWriter() {
        UUID roomId = UUID.randomUUID();
        CapturingSseEmitter client = new CapturingSseEmitter();
        roomStreamRegistry.registerSessionWithEmitter(roomId, client, null);

        for (int index = 0; index < 100; index++) {
            NewMessageRequest request = new NewMessageRequest(roomId, "offline-db-user", "Msg " + index);
            MessageDto published = publishService.publishMessage(request);
            roomStreamRegistry.broadcastMessage(published);
        }

        assertEquals(100, client.getReceivedMessages().size(),
                "Alle 100 Nachrichten muessen live beim Client ankommen (S5).");

        int persistPublishCount = 0;
        for (PublishedRecord record : recordingRabbit.getPublishedCalls()) {
            if (FanoutRabbitConfig.PERSIST_QUEUE_NAME.equals(record.routingKey)) {
                persistPublishCount++;
            }
        }
        assertEquals(100, persistPublishCount,
                "Alle 100 Nachrichten muessen zusaetzlich in chat.persist fuer den spaeteren Neustart liegen (S5).");
    }

    /**
     * Prueft Szenario S7 (Neuverbindung mit Last-Event-ID):
     * Client erhaelt 1 Nachricht, trennt die Verbindung, 50 Nachrichten treffen waehrenddessen ein.
     * Bei Neuverbindung mit Last-Event-ID erhaelt der Client exakt die 50 fehlenden Nachrichten
     * in exakter Reihenfolge ohne Duplikate und anschliessend neue Live-Nachrichten.
     */
    @Test
    public void reconnectWithLastEventIdDeliversExact50MissedMessagesThenContinuesLive() {
        UUID roomId = UUID.randomUUID();
        CapturingSseEmitter initialClient = new CapturingSseEmitter();
        ClientSession initialSession = roomStreamRegistry.registerSessionWithEmitter(roomId, initialClient, null);

        // 1. Erste Nachricht empfangen
        MessageDto firstMessage = new MessageDto(
                UUID.randomUUID(), roomId, "bob", "Nachricht 0", Instant.now());
        roomStreamRegistry.broadcastMessage(firstMessage);
        assertEquals(1, initialClient.getReceivedMessages().size());

        // 2. Client trennt die Verbindung -> Session wird sauber entfernt (kein Memory Leak)
        roomStreamRegistry.removeSession(initialSession);
        assertEquals(0, roomStreamRegistry.getActiveSessionCount(roomId));

        // 3. 50 Nachrichten werden gesendet, waehrend der Client getrennt ist
        List<MessageDto> expectedMissed = new ArrayList<>();
        for (int index = 1; index <= 50; index++) {
            MessageDto missed = new MessageDto(
                    UUID.randomUUID(), roomId, "bob", "Nachricht " + index, Instant.now());
            expectedMissed.add(missed);
            roomStreamRegistry.broadcastMessage(missed);
        }

        // 4. Neuverbindung mit Last-Event-ID der ersten Nachricht
        CapturingSseEmitter reconnectedClient = new CapturingSseEmitter();
        String lastEventId = firstMessage.getId().toString();
        roomStreamRegistry.registerSessionWithEmitter(roomId, reconnectedClient, lastEventId);

        List<MessageDto> caughtUp = reconnectedClient.getReceivedMessages();
        assertEquals(50, caughtUp.size(), "Es muessen exakt die 50 fehlenden Nachrichten nachgeliefert werden (S7).");
        for (int index = 0; index < 50; index++) {
            assertEquals(expectedMissed.get(index).getId(), caughtUp.get(index).getId(),
                    "Die Reihenfolge der nachgelieferten Nachrichten muss exakt stimmen (S7).");
        }

        // 5. Danach wieder normale Live-Zustellung
        MessageDto liveAfterReconnect = new MessageDto(
                UUID.randomUUID(), roomId, "bob", "Nachricht 51 (live)", Instant.now());
        roomStreamRegistry.broadcastMessage(liveAfterReconnect);

        List<MessageDto> allAfterReconnect = reconnectedClient.getReceivedMessages();
        assertEquals(51, allAfterReconnect.size());
        assertEquals(liveAfterReconnect.getId(), allAfterReconnect.get(50).getId());
    }

    /**
     * Prueft die Thread-Sicherheit bei Neuverbindung mit Last-Event-ID unter paralleler Last:
     * Waehrend ein Client verpasste Nachrichten nachholt, treffen gleichzeitig neue Live-Nachrichten ein.
     * Keine Nachricht darf verloren gehen oder doppelt ankommen.
     *
     * @throws Exception bei Thread-Fehlern
     */
    @Test
    public void concurrentReconnectAndLiveBroadcastHasNoDuplicatesOrLoss() throws Exception {
        UUID roomId = UUID.randomUUID();
        MessageDto anchorMessage = new MessageDto(UUID.randomUUID(), roomId, "carol", "Anchor", Instant.now());
        roomStreamRegistry.broadcastMessage(anchorMessage);

        for (int index = 0; index < 40; index++) {
            MessageDto missed = new MessageDto(UUID.randomUUID(), roomId, "carol", "Missed-" + index, Instant.now());
            roomStreamRegistry.broadcastMessage(missed);
        }

        CapturingSseEmitter reconnectingClient = new CapturingSseEmitter();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch startGate = new CountDownLatch(1);

        Future<?> reconnectTask = pool.submit(() -> {
            awaitLatch(startGate);
            roomStreamRegistry.registerSessionWithEmitter(
                    roomId, reconnectingClient, anchorMessage.getId().toString());
        });

        Future<?> liveSenderTask = pool.submit(() -> {
            awaitLatch(startGate);
            for (int index = 0; index < 60; index++) {
                MessageDto live = new MessageDto(UUID.randomUUID(), roomId, "carol", "Live-" + index, Instant.now());
                roomStreamRegistry.broadcastMessage(live);
            }
        });

        startGate.countDown();
        reconnectTask.get();
        liveSenderTask.get();
        pool.shutdown();

        List<MessageDto> received = reconnectingClient.getReceivedMessages();
        Set<UUID> uniqueIds = new HashSet<>();
        for (MessageDto message : received) {
            boolean added = uniqueIds.add(message.getId());
            assertTrue(added, "Keine Nachricht darf beim parallelen Reconnect doppelt ankommen.");
        }
        assertEquals(100, received.size(), "Alle 40 verpassten + 60 parallelen Live-Nachrichten muessen ankommen.");
    }

    /**
     * Prueft, dass ein defekter/getrennter SSE-Client beim Senden sauber entfernt wird
     * und gesunde Clients im selben Raum ungestoert weiter Nachrichten empfangen.
     */
    @Test
    public void brokenClientIsRemovedAutomaticallyWithoutAffectingHealthyClients() {
        UUID roomId = UUID.randomUUID();
        FailingSseEmitter brokenClient = new FailingSseEmitter();
        CapturingSseEmitter healthyClient = new CapturingSseEmitter();

        roomStreamRegistry.registerSessionWithEmitter(roomId, brokenClient, null);
        roomStreamRegistry.registerSessionWithEmitter(roomId, healthyClient, null);
        assertEquals(2, roomStreamRegistry.getActiveSessionCount(roomId));

        brokenClient.failOnNextSend();
        MessageDto message = new MessageDto(UUID.randomUUID(), roomId, "dave", "Test", Instant.now());
        roomStreamRegistry.broadcastMessage(message);

        assertEquals(1, roomStreamRegistry.getActiveSessionCount(roomId),
                "Der abgebrochene Client muss aus dem Speicher entfernt worden sein.");
        assertEquals(1, healthyClient.getReceivedMessages().size(),
                "Der gesunde Client muss die Nachricht trotz Fehler beim anderen Client erhalten.");
    }

    /**
     * Prueft den HTTP-Endpunkt GET /stream?roomId=... inkl. Content-Type text/event-stream
     * und SSE-Format (id: und data: im JSON-Format) ueber MockMvc.
     *
     * @throws Exception bei MockMvc-Fehlern
     */
    @Test
    public void getStreamReturnsTextEventStreamWithIdAndJsonData() throws Exception {
        UUID roomId = UUID.randomUUID();
        MessageDto first = new MessageDto(
                UUID.randomUUID(), roomId, "eva", "Erste", Instant.parse("2026-10-30T10:00:00Z"));
        MessageDto second = new MessageDto(
                UUID.randomUUID(), roomId, "eva", "Zweite", Instant.parse("2026-10-30T10:00:01Z"));

        roomStreamRegistry.broadcastMessage(first);
        roomStreamRegistry.broadcastMessage(second);

        MvcResult result = mockMvc.perform(get("/stream")
                        .param("roomId", roomId.toString())
                        .header("Last-Event-ID", first.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.containsString("text/event-stream")))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertTrue(body.contains("id:" + second.getId()), "SSE-Event muss id: mit der Nachrichten-ID tragen.");
        assertTrue(body.contains("\"text\":\"Zweite\""), "SSE-Event muss die Nachricht als JSON in data: enthalten.");
        assertFalse(body.contains(first.getId().toString()),
                "Die Nachricht der Last-Event-ID selbst darf nicht erneut gesendet werden.");
    }

    /**
     * Prueft GET /api/messages (Abgabe 3): liefert den Verlauf eines Raums chronologisch
     * ohne Duplikate und lehnt ein ungueltiges limit mit 400 Bad Request ab.
     *
     * @throws Exception bei MockMvc-Fehlern
     */
    @Test
    public void getMessagesReturnsChronologicalRoomHistoryAndValidatesLimit() throws Exception {
        UUID roomId = UUID.randomUUID();
        MessageDto first = new MessageDto(
                UUID.randomUUID(), roomId, "alice", "Erste Nachricht", Instant.parse("2026-12-17T10:00:00Z"));
        MessageDto second = new MessageDto(
                UUID.randomUUID(), roomId, "bob", "Zweite Nachricht", Instant.parse("2026-12-17T10:00:05Z"));

        roomStreamRegistry.broadcastMessage(first);
        roomStreamRegistry.broadcastMessage(second);

        mockMvc.perform(get("/api/messages")
                        .param("roomId", roomId.toString())
                        .param("limit", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(first.getId().toString()))
                .andExpect(jsonPath("$[1].id").value(second.getId().toString()));

        mockMvc.perform(get("/api/messages")
                        .param("roomId", roomId.toString())
                        .param("limit", "0"))
                .andExpect(status().isBadRequest());
    }

    /**
     * Prueft, dass keine Nachrichten-ID doppelt vorkommt und alle Nachrichten eines bestimmten
     * Absenders in exakt aufsteigender Reihenfolge (0..expectedCount-1) empfangen wurden.
     *
     * @param messages      empfangene Nachrichten
     * @param sender        zu pruefender Absender
     * @param expectedCount erwartete Anzahl Nachrichten dieses Absenders
     */
    private void assertNoDuplicatesAndSenderOrder(List<MessageDto> messages, String sender, int expectedCount) {
        Set<UUID> seenIds = new HashSet<>();
        int expectedSequence = 0;
        String prefix = "B-";
        if (sender.endsWith("A")) {
            prefix = "A-";
        }

        for (MessageDto message : messages) {
            boolean isNew = seenIds.add(message.getId());
            assertTrue(isNew, "Jede Nachricht darf nur genau einmal empfangen werden.");
            if (sender.equals(message.getSender())) {
                String expectedText = prefix + expectedSequence;
                assertEquals(expectedText, message.getText(),
                        "Reihenfolge fuer Absender " + sender + " muss exakt stimmen.");
                expectedSequence++;
            }
        }
        assertEquals(expectedCount, expectedSequence);
    }

    /**
     * Wartet auf ein CountDownLatch fuer gleichzeitige Thread-Ausfuehrung im Test.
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
     * Hilfsklasse fuer aufgezeichnete RabbitMQ-Aufrufe im Unit-Test.
     */
    private static class PublishedRecord {
        private final String exchange;
        private final String routingKey;
        private final Object payload;

        /**
         * Speichert Ziel-Exchange, Routing-Key und Payload eines Publish-Aufrufs.
         *
         * @param exchange   Ziel-Exchange
         * @param routingKey Ziel-Routing-Key
         * @param payload    gesendetes Objekt
         */
        private PublishedRecord(String exchange, String routingKey, Object payload) {
            this.exchange = exchange;
            this.routingKey = routingKey;
            this.payload = payload;
        }
    }

    /**
     * Einfaches Recording-RabbitTemplate ohne Broker-Verbindung fuer schnelle Unit-Tests.
     */
    private static class RecordingRabbitTemplate extends RabbitTemplate {

        private final List<PublishedRecord> publishedCalls = new ArrayList<>();

        /**
         * Zeichnet convertAndSend ohne PostProcessor auf.
         *
         * @param exchange   Ziel-Exchange
         * @param routingKey Ziel-Routing-Key
         * @param object     Nachricht
         */
        @Override
        public void convertAndSend(String exchange, String routingKey, Object object) {
            publishedCalls.add(new PublishedRecord(exchange, routingKey, object));
        }

        /**
         * Zeichnet convertAndSend mit PostProcessor auf.
         *
         * @param exchange             Ziel-Exchange
         * @param routingKey           Ziel-Routing-Key
         * @param object               Nachricht
         * @param messagePostProcessor PostProcessor fuer DeliveryMode
         */
        @Override
        public void convertAndSend(
                String exchange, String routingKey, Object object, MessagePostProcessor messagePostProcessor) {
            assertNotNull(messagePostProcessor);
            publishedCalls.add(new PublishedRecord(exchange, routingKey, object));
        }

        /**
         * Gibt alle aufgezeichneten Publish-Aufrufe in zeitlicher Reihenfolge zurueck.
         *
         * @return Liste der Publish-Aufrufe
         */
        public List<PublishedRecord> getPublishedCalls() {
            return publishedCalls;
        }
    }

    /**
     * Test-SseEmitter, der alle ueber SseEventBuilder gesendeten MessageDto-Objekte direkt aufzeichnet.
     */
    private static class CapturingSseEmitter extends SseEmitter {

        private final List<MessageDto> receivedMessages = new CopyOnWriteArrayList<>();

        /**
         * Erstellt einen SseEmitter ohne Timeout.
         */
        public CapturingSseEmitter() {
            super(0L);
        }

        /**
         * Extrahiert gesendete MessageDto-Payloads aus den SSE-Events, ohne einen echten HTTP-Socket zu brauchen.
         *
         * @param builder das gesendete SSE-Event
         */
        @Override
        public void send(SseEventBuilder builder) {
            Set<DataWithMediaType> parts = builder.build();
            for (DataWithMediaType part : parts) {
                Object data = part.getData();
                if (data instanceof MessageDto dto) {
                    receivedMessages.add(dto);
                }
            }
        }

        /**
         * Gibt alle empfangenen Chat-Nachrichten in Empfangsreihenfolge zurueck.
         *
         * @return Liste der empfangenen Nachrichten
         */
        public List<MessageDto> getReceivedMessages() {
            return receivedMessages;
        }
    }

    /**
     * Test-SseEmitter, der auf Wunsch beim naechsten send() eine IOException wirft
     * (simuliert einen ploetzlich getrennten Browser/Client).
     */
    private static class FailingSseEmitter extends SseEmitter {

        private boolean shouldFail = false;

        /**
         * Erstellt einen SseEmitter ohne Timeout.
         */
        public FailingSseEmitter() {
            super(0L);
        }

        /**
         * Aktiviert den simulierten Verbindungsabbruch fuer kuenftige send()-Aufrufe.
         */
        public void failOnNextSend() {
            this.shouldFail = true;
        }

        /**
         * Wirft eine IOException, sobald der simulierte Abbruch aktiviert wurde.
         *
         * @param builder das zu sendende Event
         * @throws IOException bei simuliertem Verbindungsabbruch
         */
        @Override
        public void send(SseEventBuilder builder) throws IOException {
            if (shouldFail) {
                throw new IOException("Simulierter Verbindungsabbruch");
            }
        }
    }
}
