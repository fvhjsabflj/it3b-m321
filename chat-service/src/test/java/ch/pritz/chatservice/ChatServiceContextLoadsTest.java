package ch.pritz.chatservice;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Prueft, dass der komplette Spring-Boot-Kontext des chat-service ohne fehlende Beans
 * oder Konstruktor-Konflikte startet — auch ohne laufendes PostgreSQL oder RabbitMQ.
 */
@SpringBootTest(properties = {
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "spring.rabbitmq.dynamic=false"
})
public class ChatServiceContextLoadsTest {

    @Autowired
    private MessageController messageController;

    @Autowired
    private ChatStreamController chatStreamController;

    @Autowired
    private MessageHistoryRepository messageHistoryRepository;

    /**
     * Verifiziert, dass alle Controller und Repositories sauber von Spring erzeugt wurden.
     */
    @Test
    public void springContextStartsWithAllBeans() {
        assertNotNull(messageController);
        assertNotNull(chatStreamController);
        assertNotNull(messageHistoryRepository);
    }
}
