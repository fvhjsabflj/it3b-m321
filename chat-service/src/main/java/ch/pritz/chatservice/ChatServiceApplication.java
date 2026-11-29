package ch.pritz.chatservice;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Einstiegspunkt des chat-service fuer den Sende- und Live-Anzeigeweg.
 * Stellt POST /messages zum Publizieren sowie GET /stream fuer Server-Sent Events bereit.
 */
@SpringBootApplication
public class ChatServiceApplication {

    /**
     * Startet die Spring-Boot-Anwendung des chat-service.
     *
     * @param args Kommandozeilenargumente beim Programmstart
     */
    public static void main(String[] args) {
        SpringApplication.run(ChatServiceApplication.class, args);
    }
}
