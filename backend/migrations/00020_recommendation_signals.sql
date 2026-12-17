-- +goose Up
-- Richer user engagement signals (distinct from passive swipe-to-mark-read) and cached per-user
-- topic/kind affinity profiles used by the timeline recommendation engine.
ALTER TABLE users
    ADD COLUMN affinity_computed_at timestamptz;

CREATE TABLE user_story_signals (
    user_id           bigint NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    story_id          bigint NOT NULL REFERENCES stories (id) ON DELETE CASCADE,
    opened_at         timestamptz,
    dwell_ms          integer NOT NULL DEFAULT 0 CHECK (dwell_ms >= 0 AND dwell_ms <= 300000),
    source_clicked_at timestamptz,
    shared_at         timestamptz,
    updated_at        timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, story_id)
);
CREATE INDEX user_story_signals_story_id_idx ON user_story_signals (story_id);
CREATE INDEX user_story_signals_user_updated_idx ON user_story_signals (user_id, updated_at DESC);

CREATE TABLE user_topic_affinity (
    user_id    bigint NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    topic_id   bigint NOT NULL REFERENCES topics (id) ON DELETE CASCADE,
    score      real NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, topic_id)
);
CREATE INDEX user_topic_affinity_topic_id_idx ON user_topic_affinity (topic_id);

CREATE TABLE user_kind_affinity (
    user_id    bigint NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    kind       text NOT NULL,
    score      real NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, kind)
);

-- +goose Down
DROP TABLE user_kind_affinity;
DROP TABLE user_topic_affinity;
DROP TABLE user_story_signals;
ALTER TABLE users DROP COLUMN affinity_computed_at;
