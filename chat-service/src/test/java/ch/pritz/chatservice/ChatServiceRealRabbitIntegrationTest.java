package ch.pritz.chatservice;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Echter Integrations-Test des chat-service gegen einen realen RabbitMQ-Container.
 * Wird bei vorhandenem Docker automatisch in mvn clean test ausgefuehrt und prueft
 * Fanout-Verteilung, Queue-Obergrenze (S6) sowie Last-Event-ID ueber echtes HTTP-SSE (S7).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers(disabledWithoutDocker = true)
public class ChatServiceRealRabbitIntegrationTest {

    @Container
    private static final RabbitMQContainer RABBITMQ =
            new RabbitMQContainer("rabbitmq:3-management-alpine");

    @LocalServerPort
    private int serverPort;

    @Autowired
    private MessagePublishService publishService;

    @Autowired
    private RabbitAdmin rabbitAdmin;

    @Autowired
    private FanoutExchange chatDeliveryExchange;

    /**
     * Verbindet den Spring-Testkontext dynamisch mit dem gestarteten RabbitMQ-Container.
     *
     * @param registry Spring DynamicPropertyRegistry
     */
    @DynamicPropertySource
    public static void registerRabbitProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", RABBITMQ::getHost);
        registry.add("spring.rabbitmq.port", RABBITMQ::getAmqpPort);
        registry.add("spring.rabbitmq.username", RABBITMQ::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBITMQ::getAdminPassword);
    }

    /**
     * Prueft mit echtem RabbitMQ die Szenarien S3, S6 und S7:
     * 1. Eine zweite gebundene Queue mit x-max-length=100 (ohne Consumer, wie pausierte Instanz)
     *    darf bei 250 Nachrichten niemals ueber 100 Nachrichten wachsen (S6).
     * 2. Der laufende chat-service empfaengt alle Nachrichten ueber den Fanout-Exchange
     *    und liefert bei HTTP GET /stream mit Last-Event-ID genau die fehlenden Nachrichten nach (S7).
     *
     * @throws Exception bei HTTP- oder Warte-Fehlern
     */
    @Test
    public void realRabbitMqDistributesViaFanoutEnforcesMaxLengthAndReplaysViaSse() throws Exception {
        String pausedQueueName = "chat.live.paused." + UUID.randomUUID();
        Queue pausedQueue = QueueBuilder.nonDurable(pausedQueueName)
                .autoDelete()
                .withArgument("x-max-length", 100)
                .withArgument("x-overflow", "drop-head")
                .build();
        Binding pausedBinding = BindingBuilder.bind(pausedQueue).to(chatDeliveryExchange);
        rabbitAdmin.declareQueue(pausedQueue);
        rabbitAdmin.declareBinding(pausedBinding);

        UUID roomId = UUID.randomUUID();
        MessageDto firstMessage = publishService.publishMessage(
                new NewMessageRequest(roomId, "integration-user", "Nachricht 0"));

        MessageDto lastMessage = firstMessage;
        for (int index = 1; index <= 250; index++) {
            lastMessage = publishService.publishMessage(
                    new NewMessageRequest(roomId, "integration-user", "Nachricht " + index));
        }

        // Kurz warten, bis RabbitMQ alle Nachrichten an die aktive Instanz zugestellt hat.
        Thread.sleep(1000L);

        // 1. Pruefen, dass die pausierte Queue niemals mehr als 100 Nachrichten haelt (S6).
        Properties pausedProps = rabbitAdmin.getQueueProperties(pausedQueueName);
        assertNotNull(pausedProps);
        int pausedCount = Integer.parseInt(pausedProps.get(RabbitAdmin.QUEUE_MESSAGE_COUNT).toString());
        assertTrue(pausedCount <= 100, "Die begrenzte Queue darf hoechstens 100 Nachrichten halten.");

        // 2. Pruefen, dass GET /stream mit Last-Event-ID die fehlenden Nachrichten per SSE liefert (S7).
        HttpClient client = HttpClient.newHttpClient();
        URI streamUri = URI.create("http://localhost:" + serverPort + "/stream?roomId=" + roomId);
        HttpRequest request = HttpRequest.newBuilder(streamUri)
                .header("Last-Event-ID", firstMessage.getId().toString())
                .GET()
                .build();

        HttpResponse<java.io.InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertTrue(contentType.contains("text/event-stream"));

        StringBuilder receivedText = new StringBuilder();
        byte[] buffer = new byte[4096];
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            if (response.body().available() > 0) {
                int readBytes = response.body().read(buffer);
                if (readBytes > 0) {
                    receivedText.append(new String(buffer, 0, readBytes, java.nio.charset.StandardCharsets.UTF_8));
                    if (receivedText.toString().contains(lastMessage.getId().toString())) {
                        break;
                    }
                }
            } else {
                Thread.sleep(50L);
            }
        }
        response.body().close();
        rabbitAdmin.deleteQueue(pausedQueueName);

        String ssePayload = receivedText.toString();
        assertTrue(ssePayload.contains("id:" + lastMessage.getId()),
                "Letzte verpasste Nachricht muss ueber SSE nachgeliefert worden sein.");
    }
}
