-- name: ListTimeline :many
-- Personalized multi-tier timeline: blends the user's followed topics (tier 0) with high-signal
-- unread discovery stories from positive-affinity topics (tier 1), related topics (tier 3), and
-- the user's profession areas (tier 2), excluding dismissed stories and muted topics.
-- Scoring combines importance, cached decayed topic & kind affinity (from user_topic_affinity /
-- user_kind_affinity), severity, action_required, freshness decay, seen penalty, and tier penalty.
-- Keyset pagination on (is_read, score, published_at, id).
WITH RECURSIVE followed AS (
    SELECT ut.topic_id AS id FROM user_topics ut WHERE ut.user_id = @user_id
    UNION
    SELECT t.id FROM topics t JOIN followed f ON t.parent_id = f.id
    WHERE NOT EXISTS (SELECT 1 FROM user_topic_mutes um WHERE um.user_id = @user_id AND um.topic_id = t.id)
), muted AS (
    SELECT um.topic_id AS id FROM user_topic_mutes um WHERE um.user_id = @user_id
    UNION
    SELECT t.id FROM topics t JOIN muted m ON t.parent_id = m.id
    WHERE NOT EXISTS (SELECT 1 FROM user_topics ut WHERE ut.user_id = @user_id AND ut.topic_id = t.id)
), prof_roots AS (
    SELECT pt.topic_id AS id
    FROM user_professions up
    JOIN profession_topics pt ON pt.profession_id = up.profession_id
    WHERE up.user_id = @user_id
), prof_topics AS (
    SELECT pr.id FROM prof_roots pr
    UNION
    SELECT t.id FROM topics t JOIN prof_topics p ON t.parent_id = p.id
), followed_ids AS (
    SELECT ARRAY(SELECT f.id FROM followed f EXCEPT SELECT m.id FROM muted m) AS ids
), muted_ids AS (
    SELECT ARRAY(SELECT m.id FROM muted m) AS ids
), candidate_topics AS (
    SELECT t_id AS topic_id, 0::integer AS tier, ''::text AS reason
    FROM unnest((SELECT fi.ids FROM followed_ids fi)::bigint[]) AS t_id
    UNION ALL
    SELECT uta.topic_id, 1::integer AS tier, tp.name AS reason
    FROM user_topic_affinity uta
    JOIN topics tp ON tp.id = uta.topic_id
    WHERE uta.user_id = @user_id
        AND uta.score > 0.25
        AND NOT (uta.topic_id = ANY((SELECT fi.ids FROM followed_ids fi)::bigint[]))
        AND NOT (uta.topic_id = ANY((SELECT mi.ids FROM muted_ids mi)::bigint[]))
    UNION ALL
    SELECT rel.other_id AS topic_id, 3::integer AS tier, src.name AS reason
    FROM (
        SELECT tr.related_id AS other_id, tr.topic_id AS from_id
        FROM topic_relations tr
        WHERE tr.topic_id = ANY((SELECT fi.ids FROM followed_ids fi)::bigint[])
        UNION ALL
        SELECT tr.topic_id AS other_id, tr.related_id AS from_id
        FROM topic_relations tr
        WHERE tr.related_id = ANY((SELECT fi.ids FROM followed_ids fi)::bigint[])
    ) rel
    JOIN topics src ON src.id = rel.from_id
    WHERE NOT (rel.other_id = ANY((SELECT fi.ids FROM followed_ids fi)::bigint[]))
        AND NOT (rel.other_id = ANY((SELECT mi.ids FROM muted_ids mi)::bigint[]))
    UNION ALL
    SELECT pt.id AS topic_id, 2::integer AS tier, tp.name AS reason
    FROM prof_topics pt
    JOIN topics tp ON tp.id = pt.id
    WHERE NOT (pt.id = ANY((SELECT fi.ids FROM followed_ids fi)::bigint[]))
        AND NOT (pt.id = ANY((SELECT mi.ids FROM muted_ids mi)::bigint[]))
), best_topic AS (
    SELECT DISTINCT ON (ct.topic_id) ct.topic_id, ct.tier, ct.reason
    FROM candidate_topics ct
    ORDER BY ct.topic_id, ct.tier ASC
), candidate_id_arr AS (
    SELECT ARRAY(SELECT bt.topic_id FROM best_topic bt) AS ids
), story_tier AS (
    SELECT st.story_id,
        min(bt.tier)::integer AS tier,
        avg(coalesce(uta.score, 0))::float8 AS topic_affinity,
        (array_agg(bt.reason ORDER BY bt.tier ASC, coalesce(uta.score, 0) DESC, bt.topic_id ASC))[1]::text AS match_reason
    FROM story_topics st
    JOIN best_topic bt ON bt.topic_id = st.topic_id
    LEFT JOIN user_topic_affinity uta ON uta.user_id = @user_id AND uta.topic_id = st.topic_id
    WHERE st.topic_id = ANY((SELECT ca.ids FROM candidate_id_arr ca)::bigint[])
    GROUP BY st.story_id
), ranked AS (
    SELECT s.id, s.title, s.summary, s.kind, s.severity, s.importance, s.published_at, s.created_at, uss.read_at,
        s.key_points, s.action_required, s.action_note, s.image_url, s.image_width, s.image_height,
        (uss.read_at IS NOT NULL) AS is_read,
        (ub.story_id IS NOT NULL) AS is_bookmarked,
        s.id IN (
            SELECT sv.story_id FROM story_views sv
            WHERE sv.user_id = @user_id AND sv.seen_at < sqlc.arg(as_of)::timestamptz
        ) AS is_seen,
        stt.tier, stt.topic_affinity,
        coalesce(uka.score, 0)::float8 AS kind_affinity,
        CASE WHEN stt.tier = 0 THEN ''::text ELSE coalesce(stt.match_reason, '') END AS match_reason
    FROM stories s
    JOIN story_tier stt ON stt.story_id = s.id
    LEFT JOIN user_story_state uss ON uss.story_id = s.id AND uss.user_id = @user_id
    LEFT JOIN user_bookmarks ub ON ub.story_id = s.id AND ub.user_id = @user_id
    LEFT JOIN user_story_dismissals usd ON usd.story_id = s.id AND usd.user_id = @user_id
    LEFT JOIN user_kind_affinity uka ON uka.user_id = @user_id AND uka.kind = s.kind
    WHERE s.published_at >= @since
    AND usd.story_id IS NULL
    -- Discovery tiers only surface unread, higher-importance stories.
    AND (
        stt.tier = 0
        OR (uss.read_at IS NULL AND ((stt.tier IN (1, 3) AND s.importance >= 3) OR (stt.tier = 2 AND s.importance >= 4)))
    )
    AND (
        s.kind <> 'deal' OR cardinality(s.countries) = 0
        OR (SELECT u.country FROM users u WHERE u.id = @user_id) = ANY(s.countries)
    )
    AND (cardinality(@kinds::text[]) = 0 OR s.kind = ANY(@kinds::text[]))
    AND (sqlc.narg(read_filter)::boolean IS NULL OR (uss.read_at IS NOT NULL) = sqlc.narg(read_filter)::boolean)
    AND (sqlc.narg(action_filter)::boolean IS NULL OR s.action_required = sqlc.narg(action_filter)::boolean)
), scored AS (
    -- sqlc.arg, not @name: sqlc fails to resolve the ranked alias in arithmetic with @name params.
    SELECT r.*,
        CASE WHEN r.is_read THEN 0 ELSE
            sqlc.arg(importance_weight)::float8 * r.importance
            - CASE r.tier
                WHEN 0 THEN 0::float8
                WHEN 1 THEN sqlc.arg(tier_weight)::float8 * 0.6
                WHEN 3 THEN sqlc.arg(tier_weight)::float8 * 0.75
                ELSE sqlc.arg(tier_weight)::float8
              END
            + r.topic_affinity
            + r.kind_affinity
            + sqlc.arg(severity_weight)::float8
                * CASE r.severity WHEN 'critical' THEN 3 WHEN 'high' THEN 2 WHEN 'medium' THEN 1 ELSE 0 END
            + CASE WHEN r.action_required THEN sqlc.arg(action_weight)::float8 ELSE 0 END
            - extract(epoch FROM greatest(
                sqlc.arg(as_of)::timestamptz - r.created_at
                    + sqlc.arg(fetch_lag_weight)::float8 * greatest(r.created_at - r.published_at, interval '0'),
                interval '0'
            )) / 3600 / sqlc.arg(decay_hours)::float8
            - CASE WHEN r.is_bookmarked THEN 0
                WHEN r.id IN (
                    SELECT sv.story_id FROM story_views sv
                    WHERE sv.user_id = sqlc.arg(user_id) AND sv.seen_at < sqlc.arg(seen_before)::timestamptz
                ) THEN sqlc.arg(seen_penalty)::float8
                ELSE 0 END
        END::float8 AS score,
        count(*) FILTER (WHERE NOT r.is_read AND NOT r.is_seen AND r.tier = 0) OVER () AS unseen_count
    FROM ranked r
), page AS (
    SELECT sc.* FROM scored sc
    WHERE sqlc.narg(cursor_id)::bigint IS NULL
        OR sc.is_read > sqlc.narg(cursor_read)::boolean
        OR (
            sc.is_read = sqlc.narg(cursor_read)::boolean
            AND (sc.score, sc.published_at, sc.id) < (
                sqlc.narg(cursor_score)::float8, sqlc.narg(cursor_published_at)::timestamptz, sqlc.narg(cursor_id)::bigint
            )
        )
    ORDER BY sc.is_read ASC, sc.score DESC, sc.published_at DESC, sc.id DESC
    LIMIT @page_size
)
SELECT p.id, p.title, p.summary, p.kind, p.severity, p.importance, p.published_at, p.created_at AS added_at, p.read_at,
    p.key_points, p.action_required, p.action_note, p.image_url, p.image_width, p.image_height,
    p.is_bookmarked::boolean AS is_bookmarked,
    p.tier::integer AS tier,
    p.match_reason::text AS match_reason,
    p.score::float8 AS score,
    p.is_seen::boolean AS seen,
    p.unseen_count::bigint AS unseen_count,
    ARRAY(
        SELECT tp.slug FROM story_topics stp JOIN topics tp ON tp.id = stp.topic_id
        WHERE stp.story_id = p.id ORDER BY tp.slug
    )::text[] AS topics
FROM page p
ORDER BY p.is_read ASC, p.score DESC, p.published_at DESC, p.id DESC;

-- name: GetStory :one
SELECT s.id, s.title, s.summary, s.body_md, s.kind, s.severity, s.importance, s.published_at, s.created_at AS added_at, uss.read_at,
    s.key_points, s.action_required, s.action_note, s.image_url, s.image_width, s.image_height,
    coalesce(s.dedupe_keys ->> 'version', '')::text AS version,
    (ub.story_id IS NOT NULL)::boolean AS is_bookmarked,
    ARRAY(
        SELECT tp.slug FROM story_topics stp JOIN topics tp ON tp.id = stp.topic_id
        WHERE stp.story_id = s.id ORDER BY tp.slug
    )::text[] AS topics,
    -- Sources as parallel arrays in the same (source_name, url) order; url is unique per story.
    ARRAY(SELECT ss.url FROM story_sources ss WHERE ss.story_id = s.id ORDER BY ss.source_name, ss.url)::text[]
        AS source_urls,
    ARRAY(SELECT ss.source_name FROM story_sources ss WHERE ss.story_id = s.id ORDER BY ss.source_name, ss.url)::text[]
        AS source_names
FROM stories s
LEFT JOIN user_story_state uss ON uss.story_id = s.id AND uss.user_id = @user_id
LEFT JOIN user_bookmarks ub ON ub.story_id = s.id AND ub.user_id = @user_id
WHERE s.id = @id;

-- name: GetStoryThread :many
-- Other stories about the same project (dedupe_keys.project) or sharing a CVE id with story id,
-- published since since, newest first: the project's changelog. Left out are stories the user
-- dismissed, stories whose every topic the user muted (muted as in ListTimeline: a mute stops at a
-- followed descendant), and deals outside the user's country. The planner overestimates `@>`
-- matches ~100x, so with the filters, ORDER BY and LIMIT on stories it walks
-- stories_published_at_idx over the whole window. Instead the materialized thread CTE reads only
-- stories_dedupe_keys_idx matches (needles go in as an array) and filters them per story; only the
-- page joins the rest.
WITH RECURSIVE muted AS (
    SELECT um.topic_id AS id FROM user_topic_mutes um WHERE um.user_id = @user_id
    UNION
    SELECT t.id FROM topics t JOIN muted m ON t.parent_id = m.id
    WHERE NOT EXISTS (SELECT 1 FROM user_topics ut WHERE ut.user_id = @user_id AND ut.topic_id = t.id)
), muted_ids AS (
    SELECT ARRAY(SELECT m.id FROM muted m) AS ids
), needles AS (
    SELECT ARRAY(
        SELECT jsonb_build_object('project', a.dedupe_keys ->> 'project')
        WHERE coalesce(a.dedupe_keys ->> 'project', '') <> ''
        UNION ALL
        SELECT jsonb_build_object('cve_ids', jsonb_build_array(c.id))
        FROM jsonb_array_elements_text(
            CASE WHEN jsonb_typeof(a.dedupe_keys -> 'cve_ids') = 'array' THEN a.dedupe_keys -> 'cve_ids' ELSE '[]' END
        ) AS c (id)
        WHERE c.id <> ''
    ) AS keys
    FROM stories a WHERE a.id = @id
), thread AS MATERIALIZED (
    SELECT c.id, c.published_at FROM stories c
    WHERE c.dedupe_keys @> ANY((SELECT n.keys FROM needles n)::jsonb[])
        AND c.id <> @id
        AND c.published_at >= @since
        AND NOT EXISTS (
            SELECT 1 FROM user_story_dismissals usd WHERE usd.user_id = @user_id AND usd.story_id = c.id
        )
        -- A per-story subplan: an EXISTS here becomes a semi join that hashes every story_topics row.
        AND NOT ARRAY(SELECT st.topic_id FROM story_topics st WHERE st.story_id = c.id)
            <@ (SELECT mi.ids FROM muted_ids mi)::bigint[]
        AND (
            c.kind <> 'deal' OR cardinality(c.countries) = 0
            OR (SELECT u.country FROM users u WHERE u.id = @user_id) = ANY(c.countries)
        )
), page AS (
    SELECT th.id FROM thread th ORDER BY th.published_at DESC, th.id DESC LIMIT @page_size
)
SELECT s.id, s.title, s.summary, s.kind, s.severity, s.importance, s.published_at, uss.read_at,
    s.key_points, s.action_required, s.action_note, s.image_url, s.image_width, s.image_height,
    coalesce(s.dedupe_keys ->> 'version', '')::text AS version,
    (ub.story_id IS NOT NULL)::boolean AS is_bookmarked,
    ARRAY(
        SELECT tp.slug FROM story_topics stp JOIN topics tp ON tp.id = stp.topic_id
        WHERE stp.story_id = s.id ORDER BY tp.slug
    )::text[] AS topics
FROM page p
JOIN stories s ON s.id = p.id
LEFT JOIN user_story_state uss ON uss.story_id = s.id AND uss.user_id = @user_id
LEFT JOIN user_bookmarks ub ON ub.story_id = s.id AND ub.user_id = @user_id
ORDER BY s.published_at DESC, s.id DESC;

-- The single-story writes below return whether the story exists, so the handler can 404 without a
-- separate round trip; they write nothing when it doesn't.

-- name: MarkStoryRead :one
WITH story AS (SELECT id FROM stories WHERE id = @story_id), ins AS (
    INSERT INTO user_story_state (user_id, story_id, read_at)
    SELECT @user_id, story.id, now() FROM story
    ON CONFLICT (user_id, story_id) DO NOTHING
)
SELECT EXISTS (SELECT 1 FROM story);

-- name: MarkStoryUnread :one
WITH del AS (DELETE FROM user_story_state WHERE user_id = @user_id AND story_id = @story_id)
SELECT EXISTS (SELECT 1 FROM stories WHERE id = @story_id);

-- name: DismissStory :one
WITH story AS (SELECT id FROM stories WHERE id = @story_id), ins AS (
    INSERT INTO user_story_dismissals (user_id, story_id)
    SELECT @user_id, story.id FROM story
    ON CONFLICT (user_id, story_id) DO NOTHING
)
SELECT EXISTS (SELECT 1 FROM story);

-- name: UndismissStory :one
WITH del AS (DELETE FROM user_story_dismissals WHERE user_id = @user_id AND story_id = @story_id)
SELECT EXISTS (SELECT 1 FROM stories WHERE id = @story_id);

-- name: BoostStory :one
WITH story AS (SELECT id FROM stories WHERE id = @story_id), ins AS (
    INSERT INTO user_story_boosts (user_id, story_id)
    SELECT @user_id, story.id FROM story
    ON CONFLICT (user_id, story_id) DO NOTHING
)
SELECT EXISTS (SELECT 1 FROM story);

-- name: UnboostStory :one
WITH del AS (DELETE FROM user_story_boosts WHERE user_id = @user_id AND story_id = @story_id)
SELECT EXISTS (SELECT 1 FROM stories WHERE id = @story_id);

-- name: AddBookmark :one
WITH story AS (SELECT id FROM stories WHERE id = @story_id), ins AS (
    INSERT INTO user_bookmarks (user_id, story_id)
    SELECT @user_id, story.id FROM story
    ON CONFLICT (user_id, story_id) DO NOTHING
)
SELECT EXISTS (SELECT 1 FROM story);

-- name: RemoveBookmark :one
WITH del AS (DELETE FROM user_bookmarks WHERE user_id = @user_id AND story_id = @story_id)
SELECT EXISTS (SELECT 1 FROM stories WHERE id = @story_id);

-- name: AddBookmarks :exec
-- Batch form of AddBookmark; ids that are not stories are skipped by the join.
INSERT INTO user_bookmarks (user_id, story_id)
SELECT @user_id, s.id FROM stories s WHERE s.id = ANY(@ids::bigint[])
ON CONFLICT (user_id, story_id) DO NOTHING;

-- name: RemoveBookmarks :exec
DELETE FROM user_bookmarks WHERE user_id = @user_id AND story_id = ANY(@ids::bigint[]);

-- name: ListBookmarks :many
-- The user's bookmarked stories, most recently bookmarked first. Keyset pagination on
-- (bookmarked_at, id).
SELECT s.id, s.title, s.summary, s.kind, s.severity, s.importance, s.published_at, s.created_at AS added_at, uss.read_at,
    s.key_points, s.action_required, s.action_note, s.image_url, s.image_width, s.image_height,
    ub.created_at AS bookmarked_at,
    ARRAY(
        SELECT tp.slug FROM story_topics stp JOIN topics tp ON tp.id = stp.topic_id
        WHERE stp.story_id = s.id ORDER BY tp.slug
    )::text[] AS topics
FROM user_bookmarks ub
JOIN stories s ON s.id = ub.story_id
LEFT JOIN user_story_state uss ON uss.story_id = s.id AND uss.user_id = @user_id
WHERE ub.user_id = @user_id
    AND (
        sqlc.narg(cursor_id)::bigint IS NULL
        OR (ub.created_at, s.id) < (sqlc.narg(cursor_time)::timestamptz, sqlc.narg(cursor_id)::bigint)
    )
ORDER BY ub.created_at DESC, s.id DESC
LIMIT @page_size;

-- name: SetSearchSimilarityThreshold :exec
-- Sets the word similarity SearchStories' `<%` needs, for the current transaction only: a session SET is unsafe behind
-- a transaction pooler.
SELECT set_config('pg_trgm.word_similarity_threshold', '0.4', true);

-- name: SearchStories :many
-- Full-text search over all stories visible to the user, newest first. Only when no visible story matches the words
-- do titles match fuzzily (typos) by trigram word similarity of at least 0.4; otherwise a near word ("click" for
-- "ClickHouse") would bury the real matches. Run it after SetSearchSimilarityThreshold in the same transaction: `<%`
-- (unlike word_similarity() >= 0.4) can use stories_title_trgm_idx. Keyset pagination on (published_at, id).
WITH word_match AS (
    SELECT EXISTS (
        SELECT 1 FROM stories ws
        WHERE ws.search @@ websearch_to_tsquery('english', @query::text)
            AND (
                ws.kind <> 'deal' OR cardinality(ws.countries) = 0
                OR (SELECT u.country FROM users u WHERE u.id = @user_id) = ANY(ws.countries)
            )
    ) AS found
)
SELECT s.id, s.title, s.summary, s.kind, s.severity, s.importance, s.published_at, s.created_at AS added_at, uss.read_at,
    s.key_points, s.action_required, s.action_note, s.image_url, s.image_width, s.image_height,
    (ub.story_id IS NOT NULL)::boolean AS is_bookmarked,
    ARRAY(
        SELECT tp.slug FROM story_topics stp JOIN topics tp ON tp.id = stp.topic_id
        WHERE stp.story_id = s.id ORDER BY tp.slug
    )::text[] AS topics
FROM stories s
LEFT JOIN user_story_state uss ON uss.story_id = s.id AND uss.user_id = @user_id
LEFT JOIN user_bookmarks ub ON ub.story_id = s.id AND ub.user_id = @user_id
CROSS JOIN word_match
WHERE (
        s.search @@ websearch_to_tsquery('english', @query::text)
        OR (NOT word_match.found AND @query::text <% s.title)
    )
    AND (
        s.kind <> 'deal' OR cardinality(s.countries) = 0
        OR (SELECT u.country FROM users u WHERE u.id = @user_id) = ANY(s.countries)
    )
    AND (
        sqlc.narg(cursor_id)::bigint IS NULL
        OR (s.published_at, s.id) < (sqlc.narg(cursor_published_at)::timestamptz, sqlc.narg(cursor_id)::bigint)
    )
ORDER BY s.published_at DESC, s.id DESC
LIMIT @page_size;

-- name: RecordStoryViews :exec
-- Idempotent; ids that are not stories are skipped by the join.
INSERT INTO story_views (user_id, story_id)
SELECT @user_id, s.id FROM stories s WHERE s.id = ANY(@ids::bigint[])
ON CONFLICT DO NOTHING;

-- name: UpsertStorySignal :exec
-- Idempotent upsert of engagement signals for one story; unknown story ids are ignored.
INSERT INTO user_story_signals (user_id, story_id, opened_at, dwell_ms, source_clicked_at, shared_at, updated_at)
SELECT sqlc.arg(user_id)::bigint,
    s.id,
    CASE WHEN sqlc.arg(opened)::boolean THEN now() END,
    GREATEST(0, LEAST(300000, sqlc.arg(dwell_ms)::integer)),
    CASE WHEN sqlc.arg(source_clicked)::boolean THEN now() END,
    CASE WHEN sqlc.arg(shared)::boolean THEN now() END,
    now()
FROM stories s
WHERE s.id = sqlc.arg(story_id)::bigint
ON CONFLICT (user_id, story_id) DO UPDATE
SET opened_at = COALESCE(user_story_signals.opened_at, EXCLUDED.opened_at),
    dwell_ms = GREATEST(user_story_signals.dwell_ms, EXCLUDED.dwell_ms),
    source_clicked_at = COALESCE(user_story_signals.source_clicked_at, EXCLUDED.source_clicked_at),
    shared_at = COALESCE(user_story_signals.shared_at, EXCLUDED.shared_at),
    updated_at = now();

-- name: GetUserAffinityComputedAt :one
SELECT affinity_computed_at FROM users WHERE id = @user_id;

-- name: InvalidateUserAffinity :exec
UPDATE users SET affinity_computed_at = NULL WHERE id = @user_id;

-- name: TouchUserAffinityComputedAt :exec
UPDATE users SET affinity_computed_at = @computed_at WHERE id = @user_id;

-- name: ClearUserTopicAffinity :exec
DELETE FROM user_topic_affinity WHERE user_id = @user_id;

-- name: ClearUserKindAffinity :exec
DELETE FROM user_kind_affinity WHERE user_id = @user_id;

-- name: RecomputeUserTopicAffinity :exec
-- Computes exponentially decayed (14-day half-life) topic affinity with empirical-Bayes smoothing,
-- bounded curve, and sibling (30%) + topic_relations (25%) spillover. Uses LEFT JOINs instead of
-- correlated EXISTS subplans to avoid Postgres JIT spikes.
WITH history AS (
    SELECT sv.story_id, sv.seen_at AS ts FROM story_views sv
    WHERE sv.user_id = sqlc.arg(user_id) AND sv.seen_at >= sqlc.arg(affinity_since)::timestamptz AND sv.seen_at < sqlc.arg(as_of)::timestamptz
    UNION ALL
    SELECT uss.story_id, uss.updated_at AS ts FROM user_story_signals uss
    WHERE uss.user_id = sqlc.arg(user_id) AND uss.updated_at >= sqlc.arg(affinity_since)::timestamptz AND uss.updated_at < sqlc.arg(as_of)::timestamptz
    UNION ALL
    SELECT ub.story_id, ub.created_at AS ts FROM user_bookmarks ub
    WHERE ub.user_id = sqlc.arg(user_id) AND ub.created_at >= sqlc.arg(affinity_since)::timestamptz AND ub.created_at < sqlc.arg(as_of)::timestamptz
    UNION ALL
    SELECT ud.story_id, ud.dismissed_at AS ts FROM user_story_dismissals ud
    WHERE ud.user_id = sqlc.arg(user_id) AND ud.dismissed_at >= sqlc.arg(affinity_since)::timestamptz AND ud.dismissed_at < sqlc.arg(as_of)::timestamptz
    UNION ALL
    SELECT ubo.story_id, ubo.created_at AS ts FROM user_story_boosts ubo
    WHERE ubo.user_id = sqlc.arg(user_id) AND ubo.created_at >= sqlc.arg(affinity_since)::timestamptz AND ubo.created_at < sqlc.arg(as_of)::timestamptz
    UNION ALL
    SELECT ur.story_id, ur.read_at AS ts FROM user_story_state ur
    WHERE ur.user_id = sqlc.arg(user_id) AND ur.read_at >= sqlc.arg(affinity_since)::timestamptz AND ur.read_at < sqlc.arg(as_of)::timestamptz
), latest AS (
    SELECT h.story_id, max(h.ts) AS event_at FROM history h GROUP BY h.story_id
), story_signal AS (
    SELECT l.story_id,
        power(0.5::float8, greatest(extract(epoch FROM (sqlc.arg(as_of)::timestamptz - l.event_at)) / (14.0 * 86400.0), 0.0)) AS decay,
        CASE
            WHEN ud.story_id IS NOT NULL THEN -4.0::float8
            ELSE
                (CASE WHEN ubo.story_id IS NOT NULL THEN 5.0::float8 ELSE 0.0 END)
                + (CASE WHEN ub.story_id IS NOT NULL THEN 4.0::float8 ELSE 0.0 END)
                + (CASE WHEN sig.shared_at IS NOT NULL THEN 3.5::float8 ELSE 0.0 END)
                + (CASE WHEN sig.source_clicked_at IS NOT NULL THEN 3.0::float8 ELSE 0.0 END)
                + (CASE
                    WHEN sig.opened_at IS NOT NULL AND sig.dwell_ms >= 15000 THEN 2.5::float8
                    WHEN sig.opened_at IS NOT NULL THEN 1.2::float8
                    WHEN ur.story_id IS NOT NULL AND sig.story_id IS NULL THEN 0.8::float8
                    ELSE 0.0
                  END)
                + (CASE
                    WHEN ubo.story_id IS NULL AND ub.story_id IS NULL AND sig.opened_at IS NULL AND ur.story_id IS NULL
                        AND sv.story_id IS NOT NULL AND sv.seen_at < sqlc.arg(seen_before)::timestamptz
                    THEN -0.25::float8
                    ELSE 0.0
                  END)
        END AS raw_signal
    FROM latest l
    LEFT JOIN user_story_dismissals ud ON ud.user_id = sqlc.arg(user_id) AND ud.story_id = l.story_id AND ud.dismissed_at < sqlc.arg(as_of)::timestamptz
    LEFT JOIN user_story_boosts ubo ON ubo.user_id = sqlc.arg(user_id) AND ubo.story_id = l.story_id AND ubo.created_at < sqlc.arg(as_of)::timestamptz
    LEFT JOIN user_bookmarks ub ON ub.user_id = sqlc.arg(user_id) AND ub.story_id = l.story_id AND ub.created_at < sqlc.arg(as_of)::timestamptz
    LEFT JOIN user_story_signals sig ON sig.user_id = sqlc.arg(user_id) AND sig.story_id = l.story_id AND sig.updated_at < sqlc.arg(as_of)::timestamptz
    LEFT JOIN user_story_state ur ON ur.user_id = sqlc.arg(user_id) AND ur.story_id = l.story_id AND ur.read_at < sqlc.arg(as_of)::timestamptz
    LEFT JOIN story_views sv ON sv.user_id = sqlc.arg(user_id) AND sv.story_id = l.story_id AND sv.seen_at < sqlc.arg(as_of)::timestamptz
), direct AS (
    SELECT st.topic_id,
        GREATEST(-3.0::float8, LEAST(4.0::float8,
            4.0::float8 * (sum(ss.raw_signal * ss.decay) / (sum(ss.decay) + sqlc.arg(affinity_prior)::float8))
            / (abs(sum(ss.raw_signal * ss.decay) / (sum(ss.decay) + sqlc.arg(affinity_prior)::float8)) + 2.5::float8)
        )) AS score
    FROM story_signal ss
    JOIN story_topics st ON st.story_id = ss.story_id
    WHERE ss.raw_signal <> 0
    GROUP BY st.topic_id
), parent_pos AS (
    SELECT t.parent_id AS root_id, avg(d.score) AS avg_score
    FROM direct d
    JOIN topics t ON t.id = d.topic_id
    WHERE d.score > 0 AND t.parent_id IS NOT NULL
    GROUP BY t.parent_id
), sibling_spill AS (
    SELECT t.id AS topic_id, (pp.avg_score * 0.30)::float8 AS spill
    FROM parent_pos pp
    JOIN topics t ON t.parent_id = pp.root_id OR t.id = pp.root_id
), rel_spill AS (
    SELECT CASE WHEN tr.topic_id = d.topic_id THEN tr.related_id ELSE tr.topic_id END AS topic_id,
        max(d.score * 0.25)::float8 AS spill
    FROM direct d
    JOIN topic_relations tr ON tr.topic_id = d.topic_id OR tr.related_id = d.topic_id
    WHERE d.score > 0
    GROUP BY 1
), combined AS (
    SELECT topic_id, score FROM direct
    UNION ALL
    SELECT topic_id, spill AS score FROM sibling_spill
    UNION ALL
    SELECT topic_id, spill AS score FROM rel_spill
), final_scores AS (
    SELECT c.topic_id,
        CASE
            WHEN min(c.score) < 0 THEN min(c.score)
            ELSE max(c.score)
        END::real AS score
    FROM combined c
    GROUP BY c.topic_id
)
INSERT INTO user_topic_affinity (user_id, topic_id, score, updated_at)
SELECT sqlc.arg(user_id), fs.topic_id, fs.score, sqlc.arg(as_of)::timestamptz
FROM final_scores fs
WHERE abs(fs.score) >= 0.05;

-- name: RecomputeUserKindAffinity :exec
-- Computes exponentially decayed kind preference centered around the user's mean signal, bounded
-- to [-0.8, +1.0] so format preference nudges ranking without hiding critical security alerts.
WITH history AS (
    SELECT uss.story_id, uss.updated_at AS ts FROM user_story_signals uss
    WHERE uss.user_id = sqlc.arg(user_id) AND uss.updated_at >= sqlc.arg(affinity_since)::timestamptz AND uss.updated_at < sqlc.arg(as_of)::timestamptz
    UNION ALL
    SELECT ub.story_id, ub.created_at AS ts FROM user_bookmarks ub
    WHERE ub.user_id = sqlc.arg(user_id) AND ub.created_at >= sqlc.arg(affinity_since)::timestamptz AND ub.created_at < sqlc.arg(as_of)::timestamptz
    UNION ALL
    SELECT ud.story_id, ud.dismissed_at AS ts FROM user_story_dismissals ud
    WHERE ud.user_id = sqlc.arg(user_id) AND ud.dismissed_at >= sqlc.arg(affinity_since)::timestamptz AND ud.dismissed_at < sqlc.arg(as_of)::timestamptz
    UNION ALL
    SELECT ubo.story_id, ubo.created_at AS ts FROM user_story_boosts ubo
    WHERE ubo.user_id = sqlc.arg(user_id) AND ubo.created_at >= sqlc.arg(affinity_since)::timestamptz AND ubo.created_at < sqlc.arg(as_of)::timestamptz
), latest AS (
    SELECT h.story_id, max(h.ts) AS event_at FROM history h GROUP BY h.story_id
), story_signal AS (
    SELECT s.kind,
        power(0.5::float8, greatest(extract(epoch FROM (sqlc.arg(as_of)::timestamptz - l.event_at)) / (14.0 * 86400.0), 0.0)) AS decay,
        CASE
            WHEN ud.story_id IS NOT NULL THEN -3.0::float8
            ELSE
                (CASE WHEN ubo.story_id IS NOT NULL THEN 4.0::float8 ELSE 0.0 END)
                + (CASE WHEN ub.story_id IS NOT NULL THEN 3.0::float8 ELSE 0.0 END)
                + (CASE WHEN sig.shared_at IS NOT NULL THEN 2.5::float8 ELSE 0.0 END)
                + (CASE WHEN sig.source_clicked_at IS NOT NULL THEN 2.0::float8 ELSE 0.0 END)
                + (CASE WHEN sig.opened_at IS NOT NULL AND sig.dwell_ms >= 15000 THEN 2.0::float8
                        WHEN sig.opened_at IS NOT NULL THEN 1.0::float8
                        ELSE 0.0 END)
        END AS raw_signal
    FROM latest l
    JOIN stories s ON s.id = l.story_id
    LEFT JOIN user_story_dismissals ud ON ud.user_id = sqlc.arg(user_id) AND ud.story_id = l.story_id AND ud.dismissed_at < sqlc.arg(as_of)::timestamptz
    LEFT JOIN user_story_boosts ubo ON ubo.user_id = sqlc.arg(user_id) AND ubo.story_id = l.story_id AND ubo.created_at < sqlc.arg(as_of)::timestamptz
    LEFT JOIN user_bookmarks ub ON ub.user_id = sqlc.arg(user_id) AND ub.story_id = l.story_id AND ub.created_at < sqlc.arg(as_of)::timestamptz
    LEFT JOIN user_story_signals sig ON sig.user_id = sqlc.arg(user_id) AND sig.story_id = l.story_id AND sig.updated_at < sqlc.arg(as_of)::timestamptz
), overall AS (
    SELECT coalesce(sum(ss.raw_signal * ss.decay) / nullif(sum(ss.decay), 0), 0)::float8 AS mean FROM story_signal ss
), per_kind AS (
    SELECT ss.kind,
        ((sum(ss.raw_signal * ss.decay) + sqlc.arg(affinity_prior)::float8 * o.mean) / (sum(ss.decay) + sqlc.arg(affinity_prior)::float8) - o.mean) AS delta
    FROM story_signal ss
    CROSS JOIN overall o
    GROUP BY ss.kind, o.mean
)
INSERT INTO user_kind_affinity (user_id, kind, score, updated_at)
SELECT sqlc.arg(user_id),
    pk.kind,
    GREATEST(-0.8::float8, LEAST(1.0::float8, pk.delta / (abs(pk.delta) + 2.0::float8)))::real,
    sqlc.arg(as_of)::timestamptz
FROM per_kind pk
WHERE abs(pk.delta) >= 0.05;

-- name: GetSharedStory :one
-- The public preview behind shared links: only what a link preview shows, nothing user-specific.
SELECT id, title, summary, published_at FROM stories WHERE id = @id;
