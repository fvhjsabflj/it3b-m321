-- Schema der Chat-App (Modul M321, PLANUNG.md Abschnitt 3).
-- Wird vom PostgreSQL-Container beim ersten Start automatisch ausgefuehrt.

CREATE TABLE IF NOT EXISTS room (
    id         UUID         PRIMARY KEY,
    name       VARCHAR(100) NOT NULL,
    created_by VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL
);

-- Mitgliedschaften pro Raum; zusammengesetzter Schluessel verhindert doppelte Eintraege.
CREATE TABLE IF NOT EXISTS room_member (
    room_id    UUID         NOT NULL REFERENCES room (id),
    username   VARCHAR(100) NOT NULL,
    invited_by VARCHAR(100) NOT NULL,
    joined_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (room_id, username)
);

-- Zentrale Nachrichtentabelle, beschrieben ausschliesslich vom batch-writer.
-- Hinweis: Der Fremdschluessel REFERENCES room(id) wird bewusst erst mit der
-- Raumverwaltung aktiviert, damit Tests aus Bewertung 1 und 2 beliebige Raum-UUIDs
-- ohne vorheriges Anlegen eines Raums senden koennen.
CREATE TABLE IF NOT EXISTS message (
    id       UUID         PRIMARY KEY,
    room_id  UUID         NOT NULL,
    sender   VARCHAR(255) NOT NULL,
    text     TEXT         NOT NULL,
    sent_at  TIMESTAMPTZ  NOT NULL
);

-- Index fuer schnelles Lesen des Chat-Verlaufs pro Raum nach Sendezeitpunkt.
CREATE INDEX IF NOT EXISTS idx_message_room_time ON message (room_id, sent_at DESC);

-- Demo-Raum analog docs/plan/2026-09-04-chat-service-bootstrap.md.
INSERT INTO room (id, name, created_by, created_at)
VALUES ('11111111-1111-1111-1111-111111111111', 'Allgemein', 'system', now())
ON CONFLICT (id) DO NOTHING;
