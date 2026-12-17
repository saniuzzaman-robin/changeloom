package httpapi

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"time"

	"github.com/jackc/pgx/v5"

	"github.com/saniuzzaman-robin/changeloom/backend/internal/db"
)

// cursorVersion marks timeline cursors whose score matches the current ranking; older ones (tier
// cursors, scores from before the affinity tier, the topic affinity bonus or the action-required
// points, or cursors without the followed flag) are rejected so the client reloads from the first
// page.
const cursorVersion = 7

// cursor is the keyset position of the last item on a page. Timeline cursors also carry their
// version and the time the first page was ranked at, which fixes every score for the pages that
// follow; bookmark and search cursors use only PublishedAt and ID.
type cursor struct {
	Version     int       `json:"v,omitzero"`
	AsOf        time.Time `json:"a,omitzero"`
	IsRead      bool      `json:"r"`
	Score       float64   `json:"s,omitzero"`
	PublishedAt time.Time `json:"p"`
	ID          int64     `json:"i"`
}

func (c cursor) encode() string {
	b, _ := json.Marshal(c) // cannot fail: plain struct of basic types, and scores are finite
	return base64.RawURLEncoding.EncodeToString(b)
}

func decodeCursor(s string) (cursor, error) {
	var c cursor
	b, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil {
		return c, fmt.Errorf("invalid cursor: %w", err)
	}
	if err := json.Unmarshal(b, &c); err != nil || c.ID <= 0 || c.PublishedAt.IsZero() {
		return c, errors.New("invalid cursor")
	}
	return c, nil
}

// maxKindFilter bounds the kind filter: there are nine kinds, so more values can only be repeats.
const maxKindFilter = 9

// Timeline tiers, as ranked by ListTimeline.
const (
	tierFollowed   = 0
	tierAffinity   = 1
	tierProfession = 2
	tierRelated    = 3
	tierHeadline   = 4
	tierExplore    = 5
)

var tierMatch = map[int32]StorySummaryMatch{
	tierFollowed:   StorySummaryMatchFollowed,
	tierAffinity:   StorySummaryMatchAffinity,
	tierProfession: StorySummaryMatchProfession,
	tierRelated:    StorySummaryMatchRelated,
	tierHeadline:   StorySummaryMatchHeadline,
	tierExplore:    StorySummaryMatchExplore,
}

// GetTimeline returns a page of recent stories ranked by the user's interests.
func (s *Server) GetTimeline(w http.ResponseWriter, r *http.Request, params GetTimelineParams) {
	user := mustUser(r)

	limit := defaultPageSize
	if params.Limit != nil {
		limit = *params.Limit
	}
	if limit < 1 || limit > maxPageSize {
		writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("limit must be between 1 and %d", maxPageSize))
		return
	}

	kinds := []string{} // empty, not nil: a NULL array would filter out every story
	if params.Kind != nil {
		if len(*params.Kind) > maxKindFilter {
			writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("at most %d kind values", maxKindFilter))
			return
		}
		for _, k := range *params.Kind {
			if !k.Valid() {
				writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("unknown kind %q", k))
				return
			}
			kinds = append(kinds, string(k))
		}
	}

	asOf := s.now()
	var c *cursor
	if params.Cursor != nil {
		decoded, err := decodeCursor(*params.Cursor)
		if err != nil {
			writeError(w, http.StatusBadRequest, "bad_request", err.Error())
			return
		}
		if decoded.Version != cursorVersion || decoded.AsOf.IsZero() {
			writeError(w, http.StatusBadRequest, "bad_request", "outdated cursor: reload the timeline from the first page")
			return
		}
		c, asOf = &decoded, decoded.AsOf
	}
	if c == nil {
		if err := s.ensureUserAffinity(r.Context(), user.ID, asOf); err != nil {
			internalError(w, r, "refresh user affinity", err)
			return
		}
	}
	score := s.opts.TimelineScore
	arg := db.ListTimelineParams{
		UserID:           user.ID,
		Kinds:            kinds,
		ReadFilter:       params.Read,
		ActionFilter:     params.Action,
		Since:            asOf.Add(-s.opts.TimelineWindow),
		PageSize:         int32(limit + 1), //nolint:gosec // limit is bounded by maxPageSize
		AsOf:             asOf,
		TierWeight:       score.TierWeight,
		ImportanceWeight: score.ImportanceWeight,
		SeverityWeight:   score.SeverityWeight,
		DecayHours:       score.AgeDecay.Hours(),
		FetchLagWeight:   score.FetchLagWeight,
		SeenPenalty:      score.SeenPenalty,
		SeenBefore:       asOf.Add(-score.SeenGrace),
		ActionWeight:     score.ActionWeight,
	}
	if c != nil {
		arg.CursorRead, arg.CursorScore, arg.CursorPublishedAt, arg.CursorID =
			&c.IsRead, &c.Score, &c.PublishedAt, &c.ID
	}

	rows, err := s.q.ListTimeline(r.Context(), arg)
	if err != nil {
		internalError(w, r, "list timeline", err)
		return
	}

	var next *string
	if len(rows) > limit {
		rows = rows[:limit]
		last := rows[limit-1]
		c := cursor{
			Version: cursorVersion, AsOf: asOf, IsRead: last.ReadAt != nil,
			Score:       last.Score,
			PublishedAt: last.PublishedAt, ID: last.ID,
		}.encode()
		next = &c
	}
	// Every row carries the count of the whole set; only the first page sends it.
	var unseen *int64
	if c == nil {
		n := int64(0)
		if len(rows) > 0 {
			n = rows[0].UnseenCount
		}
		unseen = &n
	}
	rows = mixPage(rows, s.opts.TimelineMix)
	items := make([]StorySummary, len(rows))
	for i, row := range rows {
		match, ok := tierMatch[row.Tier]
		if !ok {
			internalError(w, r, "list timeline", fmt.Errorf("unknown tier %d for story %d", row.Tier, row.ID))
			return
		}
		items[i] = StorySummary{
			Id:             row.ID,
			Title:          row.Title,
			Summary:        row.Summary,
			Kind:           StoryKind(row.Kind),
			Severity:       (*Severity)(row.Severity),
			Importance:     int(row.Importance),
			PublishedAt:    row.PublishedAt,
			AddedAt:        &row.AddedAt,
			Topics:         row.Topics,
			IsRead:         row.ReadAt != nil,
			ReadAt:         row.ReadAt,
			IsBookmarked:   row.IsBookmarked,
			Match:          &match,
			MatchReason:    optionalString(row.MatchReason),
			KeyPoints:      &row.KeyPoints,
			ActionRequired: &row.ActionRequired,
			ActionNote:     row.ActionNote,
			ImageUrl:       row.ImageUrl,
			ImageWidth:     optionalInt16(row.ImageWidth),
			ImageHeight:    optionalInt16(row.ImageHeight),
			Seen:           &row.Seen,
		}
	}
	writeJSON(w, http.StatusOK, struct {
		Items       []StorySummary `json:"items"`
		NextCursor  *string        `json:"next_cursor,omitempty"`
		UnseenCount *int64         `json:"unseen_count,omitempty"`
	}{items, next, unseen})
}

// GetStory returns one story with its body and sources.
func (s *Server) GetStory(w http.ResponseWriter, r *http.Request, id StoryID) {
	user := mustUser(r)

	row, err := s.q.GetStory(r.Context(), db.GetStoryParams{UserID: user.ID, ID: id})
	if errors.Is(err, pgx.ErrNoRows) {
		writeError(w, http.StatusNotFound, "not_found", "story not found")
		return
	}
	if err != nil {
		internalError(w, r, "get story", err)
		return
	}
	if len(row.SourceUrls) != len(row.SourceNames) {
		internalError(w, r, "get story", fmt.Errorf("story %d: %d source urls but %d names", id, len(row.SourceUrls), len(row.SourceNames)))
		return
	}
	sources := make([]StorySource, len(row.SourceUrls))
	for i, url := range row.SourceUrls {
		sources[i] = StorySource{Url: url, Name: row.SourceNames[i]}
	}
	threadRows, err := s.q.GetStoryThread(r.Context(), db.GetStoryThreadParams{
		UserID: user.ID, ID: id,
		Since:    time.Now().Add(-s.opts.StoryThreadWindow),
		PageSize: int32(s.opts.StoryThreadLimit), //nolint:gosec // config bounds it by maxStoryThreadLimit
	})
	if err != nil {
		internalError(w, r, "get story thread", err)
		return
	}
	thread := make([]StoryThreadItem, len(threadRows))
	for i, t := range threadRows {
		thread[i] = StoryThreadItem{
			Id:             t.ID,
			Title:          t.Title,
			Summary:        t.Summary,
			Kind:           StoryKind(t.Kind),
			Severity:       (*Severity)(t.Severity),
			Importance:     int(t.Importance),
			PublishedAt:    t.PublishedAt,
			Topics:         t.Topics,
			IsRead:         t.ReadAt != nil,
			ReadAt:         t.ReadAt,
			IsBookmarked:   t.IsBookmarked,
			KeyPoints:      &t.KeyPoints,
			ActionRequired: &t.ActionRequired,
			ActionNote:     t.ActionNote,
			ImageUrl:       t.ImageUrl,
			ImageWidth:     optionalInt16(t.ImageWidth),
			ImageHeight:    optionalInt16(t.ImageHeight),
			Version:        optionalString(t.Version),
		}
	}
	writeJSON(w, http.StatusOK, Story{
		Id:             row.ID,
		Title:          row.Title,
		Summary:        row.Summary,
		BodyMd:         row.BodyMd,
		Kind:           StoryKind(row.Kind),
		Severity:       (*Severity)(row.Severity),
		Importance:     int(row.Importance),
		PublishedAt:    row.PublishedAt,
		AddedAt:        &row.AddedAt,
		Topics:         row.Topics,
		IsRead:         row.ReadAt != nil,
		ReadAt:         row.ReadAt,
		IsBookmarked:   row.IsBookmarked,
		Sources:        sources,
		KeyPoints:      &row.KeyPoints,
		ActionRequired: &row.ActionRequired,
		ActionNote:     row.ActionNote,
		ImageUrl:       row.ImageUrl,
		ImageWidth:     optionalInt16(row.ImageWidth),
		ImageHeight:    optionalInt16(row.ImageHeight),
		Version:        optionalString(row.Version),
		Thread:         &thread,
	})
}

// optionalString is nil for an empty string, so the field is left out of the response.
func optionalString(v string) *string {
	if v == "" {
		return nil
	}
	return &v
}

func optionalInt16(v *int16) *int {
	if v == nil {
		return nil
	}
	n := int(*v)
	return &n
}

// MarkStoryRead records that the user read the story.
func (s *Server) MarkStoryRead(w http.ResponseWriter, r *http.Request, id StoryID) {
	s.setRead(w, r, id, true)
}

// MarkStoryUnread clears the user's read state for the story.
func (s *Server) MarkStoryUnread(w http.ResponseWriter, r *http.Request, id StoryID) {
	s.setRead(w, r, id, false)
}

// DismissStory hides the story from the user's timeline.
func (s *Server) DismissStory(w http.ResponseWriter, r *http.Request, id StoryID) {
	s.setDismissed(w, r, id, true)
}

// UndismissStory shows a dismissed story in the user's timeline again.
func (s *Server) UndismissStory(w http.ResponseWriter, r *http.Request, id StoryID) {
	s.setDismissed(w, r, id, false)
}

// BoostStory ranks the story's topics higher in the user's timeline ("More like this").
func (s *Server) BoostStory(w http.ResponseWriter, r *http.Request, id StoryID) {
	s.setBoosted(w, r, id, true)
}

// UnboostStory undoes BoostStory.
func (s *Server) UnboostStory(w http.ResponseWriter, r *http.Request, id StoryID) {
	s.setBoosted(w, r, id, false)
}

// maxViewIDs is the most story ids one views request may carry.
const (
	maxViewIDs   = 100
	maxSignalIDs = 50
	maxDwellMS   = 300000
)

// RecordStorySignals records engagement signals (open, dwell time, source click, share) for stories.
func (s *Server) RecordStorySignals(w http.ResponseWriter, r *http.Request) {
	user := mustUser(r)

	var body RecordStorySignalsJSONRequestBody
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBodyBytes))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&body); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid JSON body: "+err.Error())
		return
	}
	if body.Signals == nil || len(body.Signals) > maxSignalIDs {
		writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("signals is required and holds at most %d items", maxSignalIDs))
		return
	}
	if len(body.Signals) == 0 {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	params := make([]db.UpsertStorySignalParams, len(body.Signals))
	for i, sig := range body.Signals {
		if sig.StoryId <= 0 {
			writeError(w, http.StatusBadRequest, "bad_request", "story_id must be positive")
			return
		}
		p := db.UpsertStorySignalParams{UserID: user.ID, StoryID: sig.StoryId}
		if sig.Opened != nil {
			p.Opened = *sig.Opened
		}
		if sig.DwellMs != nil {
			if *sig.DwellMs < 0 || *sig.DwellMs > maxDwellMS {
				writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("dwell_ms must be between 0 and %d", maxDwellMS))
				return
			}
			p.DwellMs = int32(*sig.DwellMs) //nolint:gosec // bounded by maxDwellMS
		}
		if sig.SourceClicked != nil {
			p.SourceClicked = *sig.SourceClicked
		}
		if sig.Shared != nil {
			p.Shared = *sig.Shared
		}
		params[i] = p
	}
	if err := pgx.BeginFunc(r.Context(), s.pool, func(tx pgx.Tx) error {
		qtx := s.q.WithTx(tx)
		for _, p := range params {
			if err := qtx.UpsertStorySignal(r.Context(), p); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		internalError(w, r, "record story signals", err)
		return
	}
	s.invalidateUserAffinity(r.Context(), user.ID)
	w.WriteHeader(http.StatusNoContent)
}

// RecordStoryViews records that stories were visible in the user's feed. It is idempotent and
// ignores ids that are not stories.
func (s *Server) RecordStoryViews(w http.ResponseWriter, r *http.Request) {
	user := mustUser(r)

	var body RecordStoryViewsJSONRequestBody
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBodyBytes))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&body); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid JSON body: "+err.Error())
		return
	}
	if body.Ids == nil || len(body.Ids) > maxViewIDs {
		writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("ids is required and holds at most %d ids", maxViewIDs))
		return
	}
	if err := s.q.RecordStoryViews(r.Context(), db.RecordStoryViewsParams{UserID: user.ID, Ids: body.Ids}); err != nil {
		internalError(w, r, "record story views", err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) setRead(w http.ResponseWriter, r *http.Request, id StoryID, read bool) {
	user := mustUser(r)

	var exists bool
	var err error
	if read {
		exists, err = s.q.MarkStoryRead(r.Context(), db.MarkStoryReadParams{UserID: user.ID, StoryID: id})
	} else {
		exists, err = s.q.MarkStoryUnread(r.Context(), db.MarkStoryUnreadParams{UserID: user.ID, StoryID: id})
	}
	if err != nil {
		internalError(w, r, "set story read state", err)
		return
	}
	if !exists {
		writeError(w, http.StatusNotFound, "not_found", "story not found")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) setDismissed(w http.ResponseWriter, r *http.Request, id StoryID, dismissed bool) {
	user := mustUser(r)

	var exists bool
	var err error
	if dismissed {
		exists, err = s.q.DismissStory(r.Context(), db.DismissStoryParams{UserID: user.ID, StoryID: id})
	} else {
		exists, err = s.q.UndismissStory(r.Context(), db.UndismissStoryParams{UserID: user.ID, StoryID: id})
	}
	if err != nil {
		internalError(w, r, "set story dismissed", err)
		return
	}
	if !exists {
		writeError(w, http.StatusNotFound, "not_found", "story not found")
		return
	}
	s.invalidateUserAffinity(r.Context(), user.ID)
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) setBoosted(w http.ResponseWriter, r *http.Request, id StoryID, boosted bool) {
	user := mustUser(r)

	var exists bool
	var err error
	if boosted {
		exists, err = s.q.BoostStory(r.Context(), db.BoostStoryParams{UserID: user.ID, StoryID: id})
	} else {
		exists, err = s.q.UnboostStory(r.Context(), db.UnboostStoryParams{UserID: user.ID, StoryID: id})
	}
	if err != nil {
		internalError(w, r, "set story boosted", err)
		return
	}
	if !exists {
		writeError(w, http.StatusNotFound, "not_found", "story not found")
		return
	}
	s.invalidateUserAffinity(r.Context(), user.ID)
	w.WriteHeader(http.StatusNoContent)
}

// sharedStoryMaxAge is how long a link preview may be cached by crawlers and the CDN in front.
const sharedStoryMaxAge = 10 * time.Minute

// GetSharedStory serves the public preview behind shared story links: title, summary and date
// only, no auth and nothing user-specific. It sits outside /v1/, so it is covered by the per-IP
// rate limit alone.
func (s *Server) GetSharedStory(w http.ResponseWriter, r *http.Request, id StoryID) {
	row, err := s.q.GetSharedStory(r.Context(), id)
	if errors.Is(err, pgx.ErrNoRows) {
		writeError(w, http.StatusNotFound, "not_found", "story not found")
		return
	}
	if err != nil {
		internalError(w, r, "get shared story", err)
		return
	}
	w.Header().Set("Cache-Control", fmt.Sprintf("public, max-age=%d", int(sharedStoryMaxAge.Seconds())))
	writeJSON(w, http.StatusOK, SharedStory{Id: row.ID, Title: row.Title, Summary: row.Summary, PublishedAt: row.PublishedAt})
}
