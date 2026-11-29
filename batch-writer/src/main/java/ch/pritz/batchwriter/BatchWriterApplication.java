package ch.pritz.batchwriter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Einstiegspunkt des batch-writer-Dienstes.
 * Startet Spring Boot, verbindet sich mit RabbitMQ und PostgreSQL
 * und aktiviert den Batch-Listener fuer die Queue chat.persist.
 */
@SpringBootApplication
public class BatchWriterApplication {

    /**
     * Startet die Spring-Boot-Anwendung des batch-writer.
     *
     * @param args Kommandozeilenargumente beim Programmstart
     */
    public static void main(String[] args) {
        SpringApplication.run(BatchWriterApplication.class, args);
    }
}
