package httpapi

import (
	"context"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"

	"github.com/saniuzzaman-robin/changeloom/backend/internal/db"
)

// affinityStaleAfter is how long a user's cached topic/kind affinity profile is reused before
// recomputing on the next timeline request. Explicit feedback (boost, dismiss, bookmark, signals,
// mute) invalidates the cache immediately.
const affinityStaleAfter = 5 * time.Minute

// ensureUserAffinity refreshes user_topic_affinity and user_kind_affinity when the user's cached
// profile is missing or older than affinityStaleAfter.
func (s *Server) ensureUserAffinity(ctx context.Context, userID int64, asOf time.Time) error {
	computedAt, err := s.q.GetUserAffinityComputedAt(ctx, userID)
	if err != nil {
		return fmt.Errorf("read affinity timestamp: %w", err)
	}
	if computedAt != nil && asOf.Sub(*computedAt) < affinityStaleAfter {
		return nil
	}
	score := s.opts.TimelineScore
	affinitySince := asOf.Add(-score.AffinityWindow)
	seenBefore := asOf.Add(-score.SeenGrace)

	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		qtx := s.q.WithTx(tx)
		if err := qtx.ClearUserTopicAffinity(ctx, userID); err != nil {
			return fmt.Errorf("clear topic affinity: %w", err)
		}
		if err := qtx.ClearUserKindAffinity(ctx, userID); err != nil {
			return fmt.Errorf("clear kind affinity: %w", err)
		}
		if err := qtx.RecomputeUserTopicAffinity(ctx, db.RecomputeUserTopicAffinityParams{
			UserID:        userID,
			AffinitySince: affinitySince,
			AsOf:          asOf,
			SeenBefore:    seenBefore,
			AffinityPrior: score.AffinityPrior,
		}); err != nil {
			return fmt.Errorf("recompute topic affinity: %w", err)
		}
		if err := qtx.RecomputeUserKindAffinity(ctx, db.RecomputeUserKindAffinityParams{
			UserID:        userID,
			AffinitySince: affinitySince,
			AsOf:          asOf,
			AffinityPrior: score.AffinityPrior,
		}); err != nil {
			return fmt.Errorf("recompute kind affinity: %w", err)
		}
		if err := qtx.TouchUserAffinityComputedAt(ctx, db.TouchUserAffinityComputedAtParams{
			UserID:     userID,
			ComputedAt: &asOf,
		}); err != nil {
			return fmt.Errorf("touch affinity timestamp: %w", err)
		}
		return nil
	})
}

func (s *Server) invalidateUserAffinity(ctx context.Context, userID int64) {
	// Best-effort cache invalidation; the staleness TTL guarantees eventual refresh even on error.
	_ = s.q.InvalidateUserAffinity(ctx, userID)
}
