-- +goose Up
-- kind: a profession is what the user does for work, an interest is what they like to read about. Both
-- share the professions tables (topics suggested at onboarding, user picks); the API lists them apart.
ALTER TABLE professions ADD COLUMN kind text NOT NULL DEFAULT 'profession'
    CHECK (kind IN ('profession', 'interest'));

-- +goose Down
DELETE FROM professions WHERE kind = 'interest';
ALTER TABLE professions DROP COLUMN kind;
