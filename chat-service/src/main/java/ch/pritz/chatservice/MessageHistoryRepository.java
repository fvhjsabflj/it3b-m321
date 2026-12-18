package ch.pritz.chatservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Reines Lese-Repository fuer den Chat-Verlauf in PostgreSQL.
 * Schreibt absichtlich niemals in die Tabelle message (einziger Schreiber ist der batch-writer).
 * Ist PostgreSQL voruebergehend nicht erreichbar (Bewertung 2 S5), liefert jede Methode
 * fehlertolerant eine leere Liste statt den Live-Betrieb zu stoeren.
 */
@Repository
public class MessageHistoryRepository {

    private static final Logger log = LoggerFactory.getLogger(MessageHistoryRepository.class);

    private static final String SELECT_LATEST_SQL =
            "SELECT id, room_id, sender, text, sent_at "
            + "FROM message "
            + "WHERE room_id = ? "
            + "ORDER BY sent_at DESC "
            + "LIMIT ?";

    private static final String SELECT_AFTER_ID_SQL =
            "SELECT id, room_id, sender, text, sent_at "
            + "FROM message "
            + "WHERE room_id = ? "
            + "AND sent_at >= (SELECT sent_at FROM message WHERE id = ?) "
            + "ORDER BY sent_at ASC, id ASC "
            + "LIMIT ?";

    private final JdbcTemplate jdbcTemplate;

    /**
     * Erstellt das Lese-Repository mit einem optionalen JdbcTemplate.
     *
     * @param jdbcTemplateProvider Provider fuer das JdbcTemplate (kann in reinen Unit-Tests leer sein)
     */
    @Autowired
    public MessageHistoryRepository(ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        this.jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
    }

    /**
     * Erstellt das Lese-Repository direkt mit einem JdbcTemplate (z. B. fuer Tests).
     *
     * @param jdbcTemplate das JdbcTemplate oder null
     */
    MessageHistoryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Laedt die juengsten Nachrichten eines Raums aus PostgreSQL und gibt sie
     * chronologisch (aelteste zuerst) fuer die Anzeige im Chat zurueck.
     *
     * @param roomId die ID des Raums
     * @param limit  maximale Anzahl Nachrichten
     * @return Liste der gefundenen Nachrichten (leer bei fehlender DB-Verbindung)
     */
    public List<MessageDto> findLatestChronological(UUID roomId, int limit) {
        if (jdbcTemplate == null || roomId == null || limit <= 0) {
            return new ArrayList<>();
        }

        try {
            List<MessageDto> newestFirst = jdbcTemplate.query(
                    SELECT_LATEST_SQL,
                    this::mapRow,
                    roomId,
                    limit);
            List<MessageDto> oldestFirst = reverseList(newestFirst);
            return oldestFirst;
        } catch (DataAccessException exception) {
            log.warn("Verlauf fuer Raum {} konnte nicht aus PostgreSQL gelesen werden (DB evtl. gestoppt).",
                    roomId);
            return new ArrayList<>();
        }
    }

    /**
     * Sucht alle Nachrichten eines Raums, die nach einer bekannten Nachrichten-ID gesendet wurden.
     * Dient als Fallback fuer Last-Event-ID nach einem Neustart des chat-service (Abgabe 3 S5),
     * wenn der In-Memory-Ringpuffer leer ist.
     *
     * @param roomId      die ID des Raums
     * @param lastEventId die ID der zuletzt empfangenen Nachricht
     * @param limit       maximale Anzahl nachzuliefernder Nachrichten
     * @return Liste aller neueren Nachrichten in chronologischer Reihenfolge
     */
    public List<MessageDto> findMessagesAfter(UUID roomId, UUID lastEventId, int limit) {
        if (jdbcTemplate == null || roomId == null || lastEventId == null || limit <= 0) {
            return new ArrayList<>();
        }

        try {
            List<MessageDto> candidates = jdbcTemplate.query(
                    SELECT_AFTER_ID_SQL,
                    this::mapRow,
                    roomId,
                    lastEventId,
                    limit + 1);

            List<MessageDto> result = new ArrayList<>();
            boolean markerPassed = false;
            for (MessageDto candidate : candidates) {
                if (lastEventId.equals(candidate.getId())) {
                    markerPassed = true;
                } else if (markerPassed) {
                    result.add(candidate);
                }
            }
            return result;
        } catch (DataAccessException exception) {
            log.debug("DB-Fallback fuer Last-Event-ID {} in Raum {} nicht verfuegbar.", lastEventId, roomId);
            return new ArrayList<>();
        }
    }

    /**
     * Wandelt eine Datenbankzeile aus der Tabelle message in ein MessageDto um.
     *
     * @param row       die aktuelle Ergebniszeile
     * @param rowNumber die Zeilennummer
     * @return das erzeugte MessageDto
     * @throws SQLException bei einem Lesefehler aus dem ResultSet
     */
    private MessageDto mapRow(ResultSet row, int rowNumber) throws SQLException {
        UUID id = row.getObject("id", UUID.class);
        UUID roomId = row.getObject("room_id", UUID.class);
        String sender = row.getString("sender");
        String text = row.getString("text");
        Timestamp timestamp = row.getTimestamp("sent_at");
        Instant sentAt = null;
        if (timestamp != null) {
            sentAt = timestamp.toInstant();
        }
        MessageDto dto = new MessageDto(id, roomId, sender, text, sentAt);
        return dto;
    }

    /**
     * Kehrt die Reihenfolge einer Liste um (ohne Java Streams), damit die aelteste Nachricht zuerst steht.
     *
     * @param source die umzukehrende Liste
     * @return neue Liste in umgekehrter Reihenfolge
     */
    private List<MessageDto> reverseList(List<MessageDto> source) {
        List<MessageDto> reversed = new ArrayList<>(source.size());
        for (int index = source.size() - 1; index >= 0; index--) {
            MessageDto item = source.get(index);
            reversed.add(item);
        }
        return reversed;
    }
}
