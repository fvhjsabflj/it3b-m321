package ch.pritz.batchwriter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.NonTransientDataAccessResourceException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.ArrayList;
import java.util.List;

/**
 * RabbitMQ-Listener zum gebuendelten Empfangen und Persistieren von Chat-Nachrichten.
 * Unterscheidet strikt zwischen voruebergehenden Datenbankausfaellen (Retry mit Pause, kein Verlust)
 * und dauerhaft defekten Nachrichten (Isolierung in die Dead-Letter-Queue chat.dlq).
 */
@Component
public class MessageListener {

    private static final Logger log = LoggerFactory.getLogger(MessageListener.class);

    private final MessageWriterRepository repository;
    private final RabbitTemplate rabbitTemplate;
    private final long retryDelayMs;

    /**
     * Erstellt den Listener mit Repository, RabbitTemplate fuer DLQ-Weiterleitung und Retry-Pause.
     *
     * @param repository     Repository zum Schreiben der Batches in PostgreSQL
     * @param rabbitTemplate RabbitTemplate zum Weiterleiten endgueltig defekter Nachrichten an chat.dlq
     * @param retryDelayMs   Wartezeit in Millisekunden vor einem Requeue bei Datenbankausfall (S7)
     */
    public MessageListener(
            MessageWriterRepository repository,
            RabbitTemplate rabbitTemplate,
            @Value("${batch.retry-delay-ms:2000}") long retryDelayMs) {
        this.repository = repository;
        this.rabbitTemplate = rabbitTemplate;
        this.retryDelayMs = retryDelayMs;
    }

    /**
     * Empfaengt ein Nachrichtenpaket aus der Queue chat.persist und schreibt es transaktional in PostgreSQL.
     * Erst wenn diese Methode ohne Exception endet, sendet Spring AMQP das ACK an RabbitMQ.
     * Bei einem Datenbankausfall (S7) wird gewartet und die Exception weitergeworfen, damit
     * RabbitMQ alle Nachrichten unveraendert behaelt und spaeter erneut zustellt.
     *
     * @param messages Liste der gebuendelten Nachrichten aus RabbitMQ
     */
    @RabbitListener(queues = RabbitConfig.PERSIST_QUEUE_NAME)
    public void receiveBatch(List<MessageDto> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }

        List<MessageDto> validMessages = filterValidMessages(messages);
        if (validMessages.isEmpty()) {
            return;
        }

        try {
            repository.saveAllInBatch(validMessages);
            log.info("{} Nachrichten erfolgreich als Batch in PostgreSQL gespeichert.", validMessages.size());
        } catch (DataAccessException databaseException) {
            handleDatabaseFailure(validMessages, databaseException);
        }
    }

    /**
     * Prueft alle Nachrichten einer Batch auf vollstaendige Pflichtfelder.
     * Ungueltige Nachrichten werden protokolliert und in chat.dlq abgelegt,
     * damit sie die uebrigen Nachrichten nicht blockieren.
     *
     * @param incomingMessages alle empfangenen Nachrichten der Batch
     * @return Liste der gueltigen Nachrichten
     */
    private List<MessageDto> filterValidMessages(List<MessageDto> incomingMessages) {
        List<MessageDto> validMessages = new ArrayList<>();
        for (MessageDto message : incomingMessages) {
            if (isValidMessage(message)) {
                validMessages.add(message);
            } else {
                log.warn("Ungueltige Nachricht ohne Pflichtfelder erkannt und an {} gesendet: {}",
                        RabbitConfig.DLQ_QUEUE_NAME, message);
                sendToDeadLetterQueue(message);
            }
        }
        return validMessages;
    }

    /**
     * Prueft, ob eine Nachricht alle fuer die Tabelle message erforderlichen Felder enthaelt.
     *
     * @param message die zu pruefende Nachricht
     * @return true, wenn alle Pflichtfelder vorhanden sind
     */
    private boolean isValidMessage(MessageDto message) {
        if (message == null) {
            return false;
        }
        if (message.getId() == null) {
            return false;
        }
        if (message.getRoomId() == null) {
            return false;
        }
        if (message.getSender() == null) {
            return false;
        }
        if (message.getText() == null) {
            return false;
        }
        if (message.getSentAt() == null) {
            return false;
        }
        return true;
    }

    /**
     * Entscheidet bei einem Datenbankfehler zwischen Retry (DB nicht erreichbar) und
     * Einzel-Fallback (eine einzelne fehlerhafte Nachricht im Paket).
     *
     * @param validMessages     die Nachrichten des fehlgeschlagenen Pakets
     * @param databaseException die ausgeloeste Datenbank-Exception
     */
    private void handleDatabaseFailure(List<MessageDto> validMessages, DataAccessException databaseException) {
        if (isTransientDatabaseError(databaseException)) {
            log.error("Datenbank momentan nicht erreichbar. Warte {} ms vor erneutem Versuch (Requeue).",
                    retryDelayMs, databaseException);
            pauseBeforeRetry();
            // Exception weiterwerfen -> kein ACK -> RabbitMQ stellt das gesamte Paket erneut zu (S7).
            throw databaseException;
        }

        log.warn("Batch-Insert wegen Datenfehler fehlgeschlagen. Versuche Einzelspeicherung zur Isolierung.",
                databaseException);
        saveIndividuallyWithPoisonPillIsolation(validMessages);
    }

    /**
     * Speichert Nachrichten eines fehlgeschlagenen Pakets einzeln, damit eine einzelne
     * fehlerhafte Nachricht (Poison Pill) nicht die gueltigen Nachrichten mitreisst.
     * Tritt waehrenddessen ein Verbindungsfehler auf, wird sofort abgebrochen und requeued.
     *
     * @param messages die einzeln zu verarbeitenden Nachrichten
     */
    private void saveIndividuallyWithPoisonPillIsolation(List<MessageDto> messages) {
        for (MessageDto message : messages) {
            try {
                repository.saveSingle(message);
            } catch (DataAccessException singleException) {
                if (isTransientDatabaseError(singleException)) {
                    log.error("Datenbank waehrend Einzelspeicherung weggebrochen. Warte {} ms vor Retry.",
                            retryDelayMs, singleException);
                    pauseBeforeRetry();
                    throw singleException;
                }
                log.error("Nachricht {} konnte dauerhaft nicht gespeichert werden und geht an {}.",
                        message.getId(), RabbitConfig.DLQ_QUEUE_NAME, singleException);
                sendToDeadLetterQueue(message);
            }
        }
    }

    /**
     * Erkennt voruebergehende Datenbank- und Verbindungsfehler (z. B. gestoppter Postgres-Container).
     * Prueft sowohl Spring-Ausnahmetypen als auch die zugrunde liegenden SQLState-Codes
     * (08xxx = Verbindung, 57xxx = Herunterfahren/Abbruch, 53xxx = Ressourcenengpass).
     *
     * @param exception die aufgetretene Datenbank-Exception
     * @return true bei voruebergehendem Datenbankausfall, false bei dauerhaftem Datenfehler
     */
    boolean isTransientDatabaseError(Throwable exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof TransientDataAccessException
                    || current instanceof CannotGetJdbcConnectionException
                    || current instanceof DataAccessResourceFailureException
                    || current instanceof NonTransientDataAccessResourceException
                    || current instanceof QueryTimeoutException
                    || current instanceof SQLTransientException) {
                return true;
            }
            if (current instanceof SQLException sqlException) {
                String sqlState = sqlException.getSQLState();
                if (isTransientSqlState(sqlState)) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * Prueft, ob ein SQLState-Code auf einen voruebergehenden Verbindungs- oder Serverfehler hinweist.
     *
     * @param sqlState der 5-stellige SQLState-Code oder null
     * @return true bei Verbindungs-, Shutdown- oder Ressourcenfehler
     */
    private boolean isTransientSqlState(String sqlState) {
        if (sqlState == null) {
            return false;
        }
        if (sqlState.startsWith("08")) {
            return true;
        }
        if (sqlState.startsWith("57")) {
            return true;
        }
        if (sqlState.startsWith("53")) {
            return true;
        }
        return false;
    }

    /**
     * Sendet eine dauerhaft unverarbeitbare Nachricht an die Dead-Letter-Queue chat.dlq.
     *
     * @param message die fehlerhafte Nachricht
     */
    private void sendToDeadLetterQueue(MessageDto message) {
        if (message == null || rabbitTemplate == null) {
            return;
        }
        rabbitTemplate.convertAndSend("", RabbitConfig.DLQ_QUEUE_NAME, message);
    }

    /**
     * Legt vor einem erneuten Zustellversuch eine feste Pause ein,
     * damit ein laengerer Datenbankausfall keine CPU-Endlosschleife ausloest.
     */
    private void pauseBeforeRetry() {
        if (retryDelayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(retryDelayMs);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }
}
