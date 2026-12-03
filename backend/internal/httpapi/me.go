package httpapi

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"

	"github.com/saniuzzaman-robin/changeloom/backend/internal/auth"
	"github.com/saniuzzaman-robin/changeloom/backend/internal/db"
)

// countryCode matches an upper-case ISO 3166-1 alpha-2 code.
var countryCode = regexp.MustCompile(`^[A-Z]{2}$`)

// topicsMaxAge is how long clients may reuse GET /v1/topics without revalidating.
const topicsMaxAge = 5 * time.Minute

// resolveUser returns the user for a verified identity, creating it on first sign-in and storing
// the token's email when it differs from the stored one.
func (s *Server) resolveUser(r *http.Request, id auth.Identity) (auth.User, error) {
	u, err := s.q.GetUserByFirebaseUID(r.Context(), id.UID)
	switch {
	case err == nil && !emailChanged(u.Email, id.Email):
		return auth.User{ID: u.ID, Email: u.Email}, nil
	case err != nil && !errors.Is(err, pgx.ErrNoRows):
		return auth.User{}, fmt.Errorf("get user: %w", err)
	}
	saved, err := s.q.UpsertUser(r.Context(), db.UpsertUserParams{FirebaseUid: id.UID, Email: id.Email})
	if err != nil {
		return auth.User{}, fmt.Errorf("save user: %w", err)
	}
	return auth.User{ID: saved.ID, Email: saved.Email}, nil
}

// emailChanged reports whether the token carries an email other than the stored one. A token
// without an email keeps the stored one.
func emailChanged(stored, token *string) bool {
	return token != nil && (stored == nil || *stored != *token)
}

// ListTopics returns every topic. The catalog is the same for every user and changes at most a few
// times a day, so the response is cacheable and carries an ETag of its body.
func (s *Server) ListTopics(w http.ResponseWriter, r *http.Request) {
	rows, err := s.q.ListTopics(r.Context())
	if err != nil {
		internalError(w, r, "list topics", err)
		return
	}
	items := make([]Topic, len(rows))
	for i, t := range rows {
		items[i] = Topic{Slug: t.Slug, Name: t.Name, Parent: t.ParentSlug, Description: t.Description}
		// Absent means false: most topics are not headlines, so the flag is sent only when set.
		if t.Headline {
			items[i].Headline = &t.Headline
		}
	}
	profRows, err := s.q.ListProfessions(r.Context())
	if err != nil {
		internalError(w, r, "list professions", err)
		return
	}
	// Professions and interests share a table and a shape; they are listed apart so released apps, which
	// only know professions, never offer an interest.
	professions := []Profession{}
	interests := []Profession{}
	for _, p := range profRows {
		kind := ProfessionKind(p.Kind)
		item := Profession{Slug: p.Slug, Name: p.Name, Description: p.Description, Topics: p.Topics, Launched: &p.Launched, Kind: &kind}
		if kind == ProfessionKindInterest {
			interests = append(interests, item)
		} else {
			professions = append(professions, item)
		}
	}
	body, err := json.Marshal(struct {
		Items       []Topic      `json:"items"`
		Professions []Profession `json:"professions"`
		Interests   []Profession `json:"interests"`
	}{items, professions, interests})
	if err != nil {
		internalError(w, r, "encode topics", err)
		return
	}
	sum := sha256.Sum256(body)
	etag := `"` + hex.EncodeToString(sum[:16]) + `"`
	w.Header().Set("Cache-Control", fmt.Sprintf("private, max-age=%d", int(topicsMaxAge.Seconds())))
	w.Header().Set("ETag", etag)
	if etagMatches(r.Header.Get("If-None-Match"), etag) {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	if _, err := w.Write(body); err != nil {
		slog.ErrorContext(r.Context(), "write topics response", "err", err)
	}
}

// ListMyTopicSuggestions returns topics near the user's followed ones that they might follow.
func (s *Server) ListMyTopicSuggestions(w http.ResponseWriter, r *http.Request) {
	user := mustUser(r)
	asOf := s.now()
	rows, err := s.q.ListTopicSuggestions(r.Context(), db.ListTopicSuggestionsParams{
		UserID:           user.ID,
		Since:            asOf.Add(-s.opts.TopicSuggestionWindow),
		AsOf:             asOf,
		AffinitySince:    asOf.Add(-s.opts.TimelineScore.AffinityWindow),
		AffinityPrior:    s.opts.TimelineScore.AffinityPrior,
		BoostEngagements: s.opts.TimelineScore.BoostEngagements,
		PageSize:         int32(s.opts.TopicSuggestionLimit), //nolint:gosec // config bounds it by maxTopicSuggestionLimit
	})
	if err != nil {
		internalError(w, r, "list topic suggestions", err)
		return
	}
	items := make([]Topic, len(rows))
	for i, t := range rows {
		items[i] = Topic{Slug: t.Slug, Name: t.Name, Parent: t.ParentSlug, Description: t.Description}
		if t.Headline {
			items[i].Headline = &t.Headline
		}
	}
	writeJSON(w, http.StatusOK, struct {
		Items []Topic `json:"items"`
	}{items})
}

// etagMatches reports whether an If-None-Match header names etag, comparing weakly as RFC 9110
// requires for If-None-Match.
func etagMatches(header, etag string) bool {
	for candidate := range strings.SplitSeq(header, ",") {
		candidate = strings.TrimPrefix(strings.TrimSpace(candidate), "W/")
		if candidate == "*" || candidate == etag {
			return true
		}
	}
	return false
}

// GetMe returns the signed-in user.
func (s *Server) GetMe(w http.ResponseWriter, r *http.Request) {
	s.writeMe(w, r, mustUser(r))
}

// DeleteMe deletes the signed-in user and, by cascade, all of their data.
func (s *Server) DeleteMe(w http.ResponseWriter, r *http.Request) {
	if err := s.q.DeleteUser(r.Context(), mustUser(r).ID); err != nil {
		internalError(w, r, "delete user", err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// PutMyTopics replaces the user's followed topics.
func (s *Server) PutMyTopics(w http.ResponseWriter, r *http.Request) {
	user := mustUser(r)

	var body PutMyTopicsJSONRequestBody
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBodyBytes))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&body); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid JSON body: "+err.Error())
		return
	}
	if body.Topics == nil {
		writeError(w, http.StatusBadRequest, "bad_request", "topics is required")
		return
	}
	slugs := slices.Compact(slices.Sorted(slices.Values(body.Topics)))

	var unknown []string
	err := pgx.BeginFunc(r.Context(), s.pool, func(tx pgx.Tx) error {
		q := s.q.WithTx(tx)
		var ids []int64
		var err error
		ids, unknown, err = topicIDs(r.Context(), q, slugs)
		if err != nil || len(unknown) > 0 {
			return err
		}
		if err := q.DeleteUserTopics(r.Context(), user.ID); err != nil {
			return fmt.Errorf("clear user topics: %w", err)
		}
		if err := q.InsertUserTopics(r.Context(), db.InsertUserTopicsParams{UserID: user.ID, TopicIds: ids}); err != nil {
			return fmt.Errorf("insert user topics: %w", err)
		}
		// A topic is followed or muted, never both.
		if err := q.DeleteUserTopicMutesByIDs(r.Context(), db.DeleteUserTopicMutesByIDsParams{UserID: user.ID, TopicIds: ids}); err != nil {
			return fmt.Errorf("unmute followed topics: %w", err)
		}
		return nil
	})
	if err != nil {
		internalError(w, r, "put my topics", err)
		return
	}
	if len(unknown) > 0 {
		writeError(w, http.StatusBadRequest, "unknown_topics", "unknown topic slugs: "+strings.Join(unknown, ", "))
		return
	}
	s.writeMe(w, r, user)
}

// PutMyMutedTopics replaces the user's muted topics and unfollows the ones that were followed.
func (s *Server) PutMyMutedTopics(w http.ResponseWriter, r *http.Request) {
	user := mustUser(r)

	var body PutMyMutedTopicsJSONRequestBody
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBodyBytes))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&body); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid JSON body: "+err.Error())
		return
	}
	if body.Topics == nil {
		writeError(w, http.StatusBadRequest, "bad_request", "topics is required")
		return
	}
	slugs := slices.Compact(slices.Sorted(slices.Values(body.Topics)))

	var unknown []string
	err := pgx.BeginFunc(r.Context(), s.pool, func(tx pgx.Tx) error {
		q := s.q.WithTx(tx)
		var ids []int64
		var err error
		ids, unknown, err = topicIDs(r.Context(), q, slugs)
		if err != nil || len(unknown) > 0 {
			return err
		}
		if err := q.DeleteUserTopicMutes(r.Context(), user.ID); err != nil {
			return fmt.Errorf("clear user topic mutes: %w", err)
		}
		if err := q.InsertUserTopicMutes(r.Context(), db.InsertUserTopicMutesParams{UserID: user.ID, TopicIds: ids}); err != nil {
			return fmt.Errorf("insert user topic mutes: %w", err)
		}
		// A topic is followed or muted, never both.
		if err := q.DeleteUserTopicsByIDs(r.Context(), db.DeleteUserTopicsByIDsParams{UserID: user.ID, TopicIds: ids}); err != nil {
			return fmt.Errorf("unfollow muted topics: %w", err)
		}
		return nil
	})
	if err != nil {
		internalError(w, r, "put my muted topics", err)
		return
	}
	if len(unknown) > 0 {
		writeError(w, http.StatusBadRequest, "unknown_topics", "unknown topic slugs: "+strings.Join(unknown, ", "))
		return
	}
	s.writeMe(w, r, user)
}

// topicIDs resolves topic slugs to ids, returning the slugs that are not topics.
func topicIDs(ctx context.Context, q *db.Queries, slugs []string) (ids []int64, unknown []string, err error) {
	found, err := q.GetTopicIDsBySlugs(ctx, slugs)
	if err != nil {
		return nil, nil, fmt.Errorf("look up topics: %w", err)
	}
	ids = make([]int64, 0, len(found))
	known := make(map[string]bool, len(found))
	for _, t := range found {
		ids = append(ids, t.ID)
		known[t.Slug] = true
	}
	for _, slug := range slugs {
		if !known[slug] {
			unknown = append(unknown, slug)
		}
	}
	return ids, unknown, nil
}

// maxInterests bounds the interests a user can pick.
const maxInterests = 5

// PutMyProfessions replaces the user's professions. Interests are left as they are.
func (s *Server) PutMyProfessions(w http.ResponseWriter, r *http.Request) {
	var body PutMyProfessionsJSONRequestBody
	if !decodeBody(w, r, &body) {
		return
	}
	if body.Professions == nil {
		writeError(w, http.StatusBadRequest, "bad_request", "professions is required")
		return
	}
	s.replacePicks(w, r, "profession", "professions", body.Professions)
}

// PutMyInterests replaces the user's interests. Professions are left as they are.
func (s *Server) PutMyInterests(w http.ResponseWriter, r *http.Request) {
	var body PutMyInterestsJSONRequestBody
	if !decodeBody(w, r, &body) {
		return
	}
	if body.Interests == nil {
		writeError(w, http.StatusBadRequest, "bad_request", "interests is required")
		return
	}
	if len(body.Interests) > maxInterests {
		writeError(w, http.StatusBadRequest, "bad_request", fmt.Sprintf("at most %d interests", maxInterests))
		return
	}
	s.replacePicks(w, r, "interest", "interests", body.Interests)
}

// decodeBody reads a size-bounded JSON body into v, answering 400 itself when it is invalid.
func decodeBody(w http.ResponseWriter, r *http.Request, v any) bool {
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBodyBytes))
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid JSON body: "+err.Error())
		return false
	}
	return true
}

// replacePicks replaces the user's picks of one kind ("profession" or "interest") with slugs, in one
// transaction. A slug that does not exist with that kind is rejected as unknown_<field>.
func (s *Server) replacePicks(w http.ResponseWriter, r *http.Request, kind, field string, picked []string) {
	user := mustUser(r)
	slugs := slices.Compact(slices.Sorted(slices.Values(picked)))

	var unknown []string
	err := pgx.BeginFunc(r.Context(), s.pool, func(tx pgx.Tx) error {
		q := s.q.WithTx(tx)
		found, err := q.GetProfessionIDsBySlugs(r.Context(), db.GetProfessionIDsBySlugsParams{Slugs: slugs, Kind: kind})
		if err != nil {
			return fmt.Errorf("look up %s: %w", field, err)
		}
		ids := make([]int64, 0, len(found))
		known := make(map[string]bool, len(found))
		for _, p := range found {
			ids = append(ids, p.ID)
			known[p.Slug] = true
		}
		for _, slug := range slugs {
			if !known[slug] {
				unknown = append(unknown, slug)
			}
		}
		if len(unknown) > 0 {
			return nil
		}
		if err := q.DeleteUserProfessions(r.Context(), db.DeleteUserProfessionsParams{UserID: user.ID, Kind: kind}); err != nil {
			return fmt.Errorf("clear user %s: %w", field, err)
		}
		if err := q.InsertUserProfessions(r.Context(), db.InsertUserProfessionsParams{UserID: user.ID, ProfessionIds: ids}); err != nil {
			return fmt.Errorf("insert user %s: %w", field, err)
		}
		return nil
	})
	if err != nil {
		internalError(w, r, "put my "+field, err)
		return
	}
	if len(unknown) > 0 {
		writeError(w, http.StatusBadRequest, "unknown_"+field, "unknown "+kind+" slugs: "+strings.Join(unknown, ", "))
		return
	}
	s.writeMe(w, r, user)
}

// PutMyCountry sets or clears the user's country.
func (s *Server) PutMyCountry(w http.ResponseWriter, r *http.Request) {
	user := mustUser(r)

	var body PutMyCountryJSONRequestBody
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBodyBytes))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&body); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "invalid JSON body: "+err.Error())
		return
	}
	if body.Country != nil && !countryCode.MatchString(*body.Country) {
		writeError(w, http.StatusBadRequest, "bad_request", "country must be an upper-case ISO 3166-1 alpha-2 code")
		return
	}
	if err := s.q.SetUserCountry(r.Context(), db.SetUserCountryParams{UserID: user.ID, Country: body.Country}); err != nil {
		internalError(w, r, "set user country", err)
		return
	}
	s.writeMe(w, r, user)
}

func (s *Server) writeMe(w http.ResponseWriter, r *http.Request, user auth.User) {
	row, err := s.q.GetMe(r.Context(), user.ID)
	if err != nil {
		internalError(w, r, "get me", err)
		return
	}
	me := Me{
		Id:          user.ID,
		Email:       user.Email,
		Topics:      row.Topics,
		Professions: row.Professions,
		Country:     row.Country,
		Stats:       MeStats{Saved: row.Saved, Read: row.Read},
	}
	// Absent means none: most users have no interests yet.
	if len(row.Interests) > 0 {
		me.Interests = &row.Interests
	}
	// Absent means none: most users mute nothing.
	if len(row.MutedTopics) > 0 {
		me.MutedTopics = &row.MutedTopics
	}
	writeJSON(w, http.StatusOK, me)
}
