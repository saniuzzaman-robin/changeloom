-- +goose Up
-- Concise single-sentence callout explaining what readers must upgrade, patch, or migrate when
-- action_required is true; replaces repetitive boilerplate markdown sections in body_md.
ALTER TABLE stories
    ADD COLUMN action_note text;

-- +goose Down
ALTER TABLE stories
    DROP COLUMN action_note;
