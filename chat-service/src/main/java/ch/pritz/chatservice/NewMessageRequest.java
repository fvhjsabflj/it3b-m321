package ch.pritz.chatservice;

import java.time.Instant;
import java.util.UUID;

/**
 * Eingabeobjekt fuer eingehende HTTP-Anfragen an POST /messages.
 * Der Client schickt mindestens roomId, sender und text; id und sentAt
 * werden serverseitig vergeben, falls sie nicht mitgegeben wurden.
 */
public class NewMessageRequest {

    private UUID id;
    private UUID roomId;
    private String sender;
    private String text;
    private Instant sentAt;

    /**
     * Leerer Standardkonstruktor fuer die JSON-Deserialisierung durch Jackson.
     */
    public NewMessageRequest() {
    }

    /**
     * Erstellt eine neue Sendeanfrage mit Raum, Absender und Text.
     *
     * @param roomId Zielraum der Nachricht
     * @param sender Benutzername des Absenders
     * @param text   Nachrichtentext
     */
    public NewMessageRequest(UUID roomId, String sender, String text) {
        this.roomId = roomId;
        this.sender = sender;
        this.text = text;
    }

    /**
     * Gibt eine optional mitgesendete Nachrichten-ID zurueck.
     *
     * @return die Nachrichten-ID oder null
     */
    public UUID getId() {
        return id;
    }

    /**
     * Setzt eine optionale Nachrichten-ID.
     *
     * @param id die Nachrichten-ID
     */
    public void setId(UUID id) {
        this.id = id;
    }

    /**
     * Gibt die Ziel-Raum-ID der Anfrage zurueck.
     *
     * @return die Raum-ID
     */
    public UUID getRoomId() {
        return roomId;
    }

    /**
     * Setzt die Ziel-Raum-ID der Anfrage.
     *
     * @param roomId die Raum-ID
     */
    public void setRoomId(UUID roomId) {
        this.roomId = roomId;
    }

    /**
     * Gibt den Absendernamen aus der Anfrage zurueck.
     *
     * @return der Absendername
     */
    public String getSender() {
        return sender;
    }

    /**
     * Setzt den Absendernamen der Anfrage.
     *
     * @param sender der Absendername
     */
    public void setSender(String sender) {
        this.sender = sender;
    }

    /**
     * Gibt den Nachrichtentext aus der Anfrage zurueck.
     *
     * @return der Nachrichtentext
     */
    public String getText() {
        return text;
    }

    /**
     * Setzt den Nachrichtentext der Anfrage.
     *
     * @param text der Nachrichtentext
     */
    public void setText(String text) {
        this.text = text;
    }

    /**
     * Gibt einen optional mitgesendeten Sendezeitpunkt zurueck.
     *
     * @return der Sendezeitpunkt oder null
     */
    public Instant getSentAt() {
        return sentAt;
    }

    /**
     * Setzt einen optionalen Sendezeitpunkt.
     *
     * @param sentAt der Sendezeitpunkt
     */
    public void setSentAt(Instant sentAt) {
        this.sentAt = sentAt;
    }
}
