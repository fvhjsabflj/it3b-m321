package ch.pritz.chatservice;

import java.time.Instant;
import java.util.UUID;

/**
 * Datenuebertragungsobjekt fuer eine Chat-Nachricht im chat-service.
 * Wird im exakt gleichen JSON-Format ueber chat.persist, den Fanout-Exchange chat.delivery
 * und als SSE-Event (data:) ausgeliefert.
 */
public class MessageDto {

    private UUID id;
    private UUID roomId;
    private String sender;
    private String text;
    private Instant sentAt;

    /**
     * Leerer Standardkonstruktor fuer die JSON-Deserialisierung durch Jackson.
     */
    public MessageDto() {
    }

    /**
     * Erstellt eine vollstaendige Chat-Nachricht mit allen Vertragsfeldern.
     *
     * @param id     eindeutige Nachrichten-ID
     * @param roomId ID des Ziel-Chat-Raums
     * @param sender Benutzername des Absenders
     * @param text   Inhalt der Nachricht
     * @param sentAt Sendezeitpunkt in UTC (ISO-8601)
     */
    public MessageDto(UUID id, UUID roomId, String sender, String text, Instant sentAt) {
        this.id = id;
        this.roomId = roomId;
        this.sender = sender;
        this.text = text;
        this.sentAt = sentAt;
    }

    /**
     * Gibt die eindeutige Nachrichten-ID zurueck (dient auch als SSE-Feld id:).
     *
     * @return die Nachrichten-ID
     */
    public UUID getId() {
        return id;
    }

    /**
     * Setzt die eindeutige Nachrichten-ID der Chat-Nachricht.
     *
     * @param id die zu setzende Nachrichten-ID
     */
    public void setId(UUID id) {
        this.id = id;
    }

    /**
     * Gibt die Raum-ID zurueck, fuer die diese Nachricht bestimmt ist.
     *
     * @return die Raum-ID
     */
    public UUID getRoomId() {
        return roomId;
    }

    /**
     * Setzt die Raum-ID der Chat-Nachricht.
     *
     * @param roomId die zu setzende Raum-ID
     */
    public void setRoomId(UUID roomId) {
        this.roomId = roomId;
    }

    /**
     * Gibt den Benutzernamen des Absenders zurueck.
     *
     * @return der Absendername
     */
    public String getSender() {
        return sender;
    }

    /**
     * Setzt den Benutzernamen des Absenders.
     *
     * @param sender der zu setzende Absendername
     */
    public void setSender(String sender) {
        this.sender = sender;
    }

    /**
     * Gibt den Textinhalt der Nachricht zurueck.
     *
     * @return der Nachrichtentext
     */
    public String getText() {
        return text;
    }

    /**
     * Setzt den Textinhalt der Nachricht.
     *
     * @param text der zu setzende Nachrichtentext
     */
    public void setText(String text) {
        this.text = text;
    }

    /**
     * Gibt den Sendezeitpunkt in UTC zurueck.
     *
     * @return der Sendezeitpunkt als Instant
     */
    public Instant getSentAt() {
        return sentAt;
    }

    /**
     * Setzt den Sendezeitpunkt in UTC.
     *
     * @param sentAt der zu setzende Sendezeitpunkt
     */
    public void setSentAt(Instant sentAt) {
        this.sentAt = sentAt;
    }
}
