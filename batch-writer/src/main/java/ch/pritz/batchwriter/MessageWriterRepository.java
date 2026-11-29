package ch.pritz.batchwriter;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Datenbank-Repository fuer das gebuendelte und idempotente Schreiben von Chat-Nachrichten.
 * Nutzt bewusst direktes SQL ueber JdbcTemplate statt ORM, damit jede Anweisung nachvollziehbar bleibt.
 */
@Repository
public class MessageWriterRepository {

    /**
     * SQL-Anweisung fuer idempotentes Einfuegen: existiert die UUID bereits,
     * wird das Duplikat ohne Fehler ignoriert (Szenarien S5 und S6).
     */
    private static final String INSERT_SQL =
            "INSERT INTO message (id, room_id, sender, text, sent_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT (id) DO NOTHING";

    private final JdbcTemplate jdbcTemplate;

    /**
     * Erstellt das Repository mit dem von Spring bereitgestellten JdbcTemplate.
     *
     * @param jdbcTemplate das JdbcTemplate fuer den PostgreSQL-Zugriff
     */
    public MessageWriterRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Schreibt eine ganze Liste von Nachrichten innerhalb einer einzigen Datenbank-Transaktion.
     * Dadurch werden fuer 1000 Nachrichten bei Batch-Groesse 500 nur 2 Transaktionen benoetigt (S4).
     *
     * @param messages die zu speichernden Nachrichten
     */
    @Transactional
    public void saveAllInBatch(List<MessageDto> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }

        List<Object[]> batchArguments = new ArrayList<>();
        for (MessageDto message : messages) {
            Object[] rowParameters = toRowParameters(message);
            batchArguments.add(rowParameters);
        }

        jdbcTemplate.batchUpdate(INSERT_SQL, batchArguments);
    }

    /**
     * Speichert eine einzelne Nachricht in einer eigenen Transaktion.
     * Wird nur im Fehlerfall genutzt, um eine einzelne defekte Nachricht (Poison Pill)
     * von gueltigen Nachrichten desselben Pakets zu isolieren.
     *
     * @param message die einzeln zu speichernde Nachricht
     */
    @Transactional
    public void saveSingle(MessageDto message) {
        if (message == null || message.getId() == null) {
            return;
        }

        Timestamp sentAtTimestamp = toSqlTimestamp(message.getSentAt());
        jdbcTemplate.update(
                INSERT_SQL,
                message.getId(),
                message.getRoomId(),
                message.getSender(),
                message.getText(),
                sentAtTimestamp);
    }

    /**
     * Wandelt ein MessageDto in das Parameter-Array fuer das Prepared Statement um.
     *
     * @param message die umzuwandelnde Nachricht
     * @return Parameter-Array in Spaltenreihenfolge (id, room_id, sender, text, sent_at)
     */
    private Object[] toRowParameters(MessageDto message) {
        Timestamp sentAtTimestamp = toSqlTimestamp(message.getSentAt());
        Object[] parameters = new Object[5];
        parameters[0] = message.getId();
        parameters[1] = message.getRoomId();
        parameters[2] = message.getSender();
        parameters[3] = message.getText();
        parameters[4] = sentAtTimestamp;
        return parameters;
    }

    /**
     * Wandelt einen Instant-Zeitstempel sicher in einen JDBC-Timestamp um.
     *
     * @param instant der Zeitstempel oder null
     * @return der entsprechende SQL-Timestamp oder null
     */
    private Timestamp toSqlTimestamp(Instant instant) {
        if (instant == null) {
            return null;
        }
        Timestamp timestamp = Timestamp.from(instant);
        return timestamp;
    }
}
