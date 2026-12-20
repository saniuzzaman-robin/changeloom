-- +goose Up
-- Distinguishes regular catalog fetches from periodic breaking-news pulses, so breaking runs do
-- not reset a topic's regular cooldown or increment its empty-fetch backoff.
ALTER TABLE fetch_runs ADD COLUMN kind text NOT NULL DEFAULT 'regular'
    CHECK (kind IN ('regular', 'breaking'));

-- +goose Down
ALTER TABLE fetch_runs DROP COLUMN kind;
