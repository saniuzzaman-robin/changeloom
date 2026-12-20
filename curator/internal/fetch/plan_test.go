package fetch_test

import (
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/saniuzzaman-robin/changeloom/curator/internal/fetch"
)

func slugsOf(g fetch.Group) []string {
	out := make([]string, len(g.Topics))
	for i, t := range g.Topics {
		out[i] = t.Slug
	}
	return out
}

func hours(h ...int) [5]time.Duration {
	var out [5]time.Duration
	for i, n := range h {
		out[i] = time.Duration(n) * time.Hour
	}
	return out
}

func TestPlan(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	never := time.Unix(0, 0)
	settings := fetch.PlanSettings{
		TopicsPerCall: 3, MaxCalls: 2, StoriesPerTopic: 5, HotMinEngaged: 1,
		WarmInterval: 24 * time.Hour, PriorityIntervals: hours(48, 96, 168, 336, 672), MaxAge: 14 * 24 * time.Hour,
	}

	// No priority set: every topic counts as the default, 3 (cold interval 168h).
	topics := []fetch.Topic{
		// Hot through the parent's engaged users: due on every run, even fetched an hour ago.
		{Slug: "web", HasChildren: true, Engaged7d: 2},
		{Slug: "web/react", ParentSlug: "web", LastFetchedAt: now.Add(-time.Hour)},
		{Slug: "web/vue", ParentSlug: "web", LastFetchedAt: never},
		// Warm through the parent's profession users: due only after the warm interval.
		{Slug: "lang", HasChildren: true, ProfessionUsers: 1},
		{Slug: "lang/go", ParentSlug: "lang", LastFetchedAt: now.Add(-30 * time.Hour)},
		{Slug: "lang/rust", ParentSlug: "lang", LastFetchedAt: now.Add(-2 * time.Hour)},
		// Warm through followers, fetched within the warm interval: not due.
		{Slug: "sec", Followers: 1, LastFetchedAt: now.Add(-23 * time.Hour)},
		// Cold (a launched profession's, no demand): due only after the priority's interval, oldest first.
		{Slug: "db", Launched: true, LastFetchedAt: now.Add(-100 * time.Hour)},
		{Slug: "cloud", Launched: true, LastFetchedAt: now.Add(-200 * time.Hour)},
		{Slug: "ops", Launched: true, LastFetchedAt: never},
	}
	groups, deferred := fetch.Plan(topics, settings, now)

	// Families: web (hot), lang (warm), then cold by age: ops, cloud. First fit with 3 per call:
	// [web/react web/vue lang/go] [ops cloud].
	if len(groups) != 2 {
		t.Fatalf("got %d groups: %+v", len(groups), groups)
	}
	if got := slugsOf(groups[0]); !slices.Equal(got, []string{"web/react", "web/vue", "lang/go"}) {
		t.Errorf("group 0 = %v", got)
	}
	if got := slugsOf(groups[1]); !slices.Equal(got, []string{"ops", "cloud"}) {
		t.Errorf("group 1 = %v", got)
	}
	if groups[0].Slug != "web+lang" {
		t.Errorf("group 0 slug = %q", groups[0].Slug)
	}
	if groups[0].PerTopic != settings.StoriesPerTopic {
		t.Errorf("group 0 per topic = %d", groups[0].PerTopic)
	}
	if len(deferred) != 0 {
		t.Errorf("deferred = %v", deferred)
	}
	// Since is the oldest fetch in the group, floored at the max age.
	if want := now.Add(-settings.MaxAge); !groups[0].Since.Equal(want) {
		t.Errorf("group 0 since = %v, want %v", groups[0].Since, want)
	}

	settings.MaxCalls = 1
	groups, deferred = fetch.Plan(topics, settings, now)
	if len(groups) != 1 || !slices.Equal(deferred, []string{"ops", "cloud"}) {
		t.Errorf("with one call: groups %v, deferred %v", groups, deferred)
	}
}

func TestPlanSplitsLargeFamilies(t *testing.T) {
	now := time.Now()
	var topics []fetch.Topic
	for _, s := range []string{"a/1", "a/2", "a/3", "a/4", "a/5"} {
		topics = append(topics, fetch.Topic{Slug: s, ParentSlug: "a", Engaged7d: 1, LastFetchedAt: now})
	}
	groups, _ := fetch.Plan(topics, fetch.PlanSettings{TopicsPerCall: 2, MaxCalls: 10, HotMinEngaged: 1, WarmInterval: time.Hour, PriorityIntervals: hours(1, 1, 1, 1, 1), MaxAge: time.Hour}, now)
	if len(groups) != 3 || !slices.Equal(slugsOf(groups[2]), []string{"a/5"}) || groups[1].Slug != "a" {
		t.Fatalf("groups = %+v", groups)
	}
	// Hot topics fetched a moment ago still start from their last fetch.
	if !groups[0].Since.Equal(now) {
		t.Errorf("since = %v, want %v", groups[0].Since, now)
	}
}

func TestPlanPriority(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	never := time.Unix(0, 0)
	settings := fetch.PlanSettings{
		TopicsPerCall: 1, MaxCalls: 3, StoriesPerTopic: 5, HotMinEngaged: 1,
		WarmInterval: 100 * time.Hour, PriorityIntervals: hours(48, 96, 168, 336, 672), MaxAge: 14 * 24 * time.Hour,
	}
	topics := []fetch.Topic{
		// Cold: each priority has its own interval; within the tier, priority beats age.
		{Slug: "cold3", Priority: 3, Launched: true, LastFetchedAt: never},
		{Slug: "cold1", Priority: 1, Launched: true, LastFetchedAt: now.Add(-50 * time.Hour)},
		{Slug: "cold2", Priority: 2, Launched: true, LastFetchedAt: now.Add(-50 * time.Hour)},  // not due: 96h
		{Slug: "cold4", Priority: 4, Launched: true, LastFetchedAt: now.Add(-300 * time.Hour)}, // not due: 336h
		{Slug: "cold5", Priority: 5, Launched: true, LastFetchedAt: now.Add(-700 * time.Hour)},
		// Hot beats every cold topic, whatever its priority.
		{Slug: "hot5", Priority: 5, Engaged7d: 1, LastFetchedAt: now.Add(-time.Hour)},
		// Warm: the shorter of the warm interval and the priority's.
		{Slug: "warm1", Priority: 1, Followers: 1, LastFetchedAt: now.Add(-50 * time.Hour)}, // 48h: due
		{Slug: "warm3", Priority: 3, Followers: 1, LastFetchedAt: now.Add(-50 * time.Hour)}, // 100h: not due
	}
	groups, deferred := fetch.Plan(topics, settings, now)
	var got []string
	for _, g := range groups {
		got = append(got, slugsOf(g)...)
	}
	if !slices.Equal(got, []string{"hot5", "warm1", "cold1"}) {
		t.Errorf("planned = %v", got)
	}
	if !slices.Equal(deferred, []string{"cold3", "cold5"}) {
		t.Errorf("deferred = %v", deferred)
	}
}

func TestPlanLaunchAndHeadlines(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	never := time.Unix(0, 0)
	settings := fetch.PlanSettings{
		TopicsPerCall: 1, MaxCalls: 10, StoriesPerTopic: 5, HotMinEngaged: 1,
		WarmInterval: 24 * time.Hour, PriorityIntervals: hours(48, 96, 168, 336, 672), MaxAge: 14 * 24 * time.Hour,
	}
	topics := []fetch.Topic{
		// Headlines are warm without any demand: due after the warm interval, not the priority's.
		{Slug: "news/due", ParentSlug: "news", Priority: 5, Headline: true, LastFetchedAt: now.Add(-30 * time.Hour)},
		{Slug: "news/fresh", ParentSlug: "news", Priority: 5, Headline: true, LastFetchedAt: now.Add(-2 * time.Hour)},
		// Outside the launched professions: never due without demand, however stale.
		{Slug: "law/courts", ParentSlug: "law", Priority: 1, LastFetchedAt: never},
		// ...but demand still brings it in: followers make it warm, users who open its stories hot
		// (and the family goes first as hot, siblings in slug order).
		{Slug: "law/followed", ParentSlug: "law", Priority: 1, Followers: 1, LastFetchedAt: never},
		{Slug: "law/opened", ParentSlug: "law", Priority: 1, Engaged7d: 1, LastFetchedAt: now.Add(-time.Hour)},
		// Launched, no demand: cold.
		{Slug: "tech/x", ParentSlug: "tech", Priority: 1, Launched: true, LastFetchedAt: never},
	}
	groups, deferred := fetch.Plan(topics, settings, now)
	var got []string
	for _, g := range groups {
		got = append(got, slugsOf(g)...)
	}
	if want := []string{"law/followed", "law/opened", "news/due", "tech/x"}; !slices.Equal(got, want) {
		t.Errorf("planned = %v, want %v", got, want)
	}
	if len(deferred) != 0 {
		t.Errorf("deferred = %v", deferred)
	}
}

func TestPlanFamilyTakesBestPriority(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	never := time.Unix(0, 0)
	settings := fetch.PlanSettings{
		TopicsPerCall: 2, MaxCalls: 1, HotMinEngaged: 1,
		WarmInterval: 24 * time.Hour, PriorityIntervals: hours(48, 96, 168, 336, 672), MaxAge: 14 * 24 * time.Hour,
	}
	topics := []fetch.Topic{
		{Slug: "a", HasChildren: true},
		{Slug: "a/x", ParentSlug: "a", Priority: 4, Launched: true, LastFetchedAt: never},
		{Slug: "a/y", ParentSlug: "a", Priority: 1, Launched: true, LastFetchedAt: now.Add(-50 * time.Hour)},
		{Slug: "b", Priority: 2, Launched: true, LastFetchedAt: never},
	}
	// Family a ranks as priority 1 (a/y), so it goes before b.
	groups, deferred := fetch.Plan(topics, settings, now)
	if len(groups) != 1 || !slices.Equal(slugsOf(groups[0]), []string{"a/x", "a/y"}) || !slices.Equal(deferred, []string{"b"}) {
		t.Errorf("groups %+v, deferred %v", groups, deferred)
	}
}

func TestPlanHotMinInterval(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	settings := fetch.PlanSettings{
		TopicsPerCall: 1, MaxCalls: 10, StoriesPerTopic: 5, HotMinEngaged: 1, HotInterval: time.Hour,
		WarmInterval: 24 * time.Hour, PriorityIntervals: hours(48, 96, 168, 336, 672), MaxAge: 14 * 24 * time.Hour,
	}
	topics := []fetch.Topic{
		{Slug: "justfetched", Priority: 3, Engaged7d: 3, LastFetchedAt: now.Add(-3 * time.Minute)},
		{Slug: "due", Priority: 3, Engaged7d: 3, LastFetchedAt: now.Add(-2 * time.Hour)},
	}
	groups, _ := fetch.Plan(topics, settings, now)
	if len(groups) != 1 || groups[0].Topics[0].Slug != "due" {
		t.Fatalf("groups = %+v, want only the topic not fetched in the last hour", groups)
	}
}

func TestPlanCooldown(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	settings := fetch.PlanSettings{
		TopicsPerCall: 1, MaxCalls: 10, StoriesPerTopic: 5, HotMinEngaged: 1, HotInterval: time.Hour,
		Cooldown: 8 * time.Hour, WarmInterval: 24 * time.Hour, PriorityIntervals: hours(48, 96, 168, 336, 672), MaxAge: 14 * 24 * time.Hour,
	}
	topics := []fetch.Topic{
		{Slug: "cooling", Priority: 3, Engaged7d: 3, LastFetchedAt: now.Add(-7 * time.Hour)},
		{Slug: "due", Priority: 3, Engaged7d: 3, LastFetchedAt: now.Add(-9 * time.Hour)},
	}
	groups, _ := fetch.Plan(topics, settings, now)
	if len(groups) != 1 || groups[0].Topics[0].Slug != "due" {
		t.Fatalf("groups = %+v, want only the topic fetched over 8h ago", groups)
	}
}

func TestPlanEngagement(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	never := time.Unix(0, 0)
	settings := fetch.PlanSettings{
		TopicsPerCall: 1, MaxCalls: 10, StoriesPerTopic: 5, HotMinEngaged: 2,
		WarmInterval: 24 * time.Hour, PriorityIntervals: hours(48, 96, 168, 336, 672), MaxAge: 14 * 24 * time.Hour,
	}
	// Every topic is priority 3: cold interval 168h.
	topics := []fetch.Topic{
		// Hot: enough users opened or saved a story; the most engaged go first.
		{Slug: "hota", Priority: 3, Engaged7d: 2, Views7d: 9, LastFetchedAt: now.Add(-time.Hour)},
		{Slug: "hotb", Priority: 3, Engaged7d: 5, LastFetchedAt: now.Add(-time.Hour)},
		// Fewer engaged users than hot: warm, even without followers.
		{Slug: "warmfew", Priority: 3, Engaged7d: 1, Views7d: 3, LastFetchedAt: now.Add(-30 * time.Hour)},
		{Slug: "warmfresh", Priority: 3, Engaged7d: 1, LastFetchedAt: now.Add(-2 * time.Hour)},
		// Seen but opened or saved by nobody: the priority's interval, even when followed.
		{Slug: "ignoredfresh", Priority: 3, Followers: 3, Views7d: 4, LastFetchedAt: now.Add(-30 * time.Hour)},
		{Slug: "ignoredstale", Priority: 3, Followers: 3, Views7d: 4, LastFetchedAt: now.Add(-200 * time.Hour)},
		// Views alone no longer make a topic hot; outside the launched professions they keep it
		// cold, the most viewed first.
		{Slug: "seenonly", Priority: 3, Views7d: 1, LastFetchedAt: never},
		{Slug: "seenmore", Priority: 3, Views7d: 6, LastFetchedAt: never},
		{Slug: "seenfresh", Priority: 3, Views7d: 6, LastFetchedAt: now.Add(-30 * time.Hour)},
	}
	groups, deferred := fetch.Plan(topics, settings, now)
	var got []string
	for _, g := range groups {
		got = append(got, slugsOf(g)...)
	}
	if want := []string{"hotb", "hota", "warmfew", "seenmore", "ignoredstale", "seenonly"}; !slices.Equal(got, want) {
		t.Errorf("planned = %v, want %v", got, want)
	}
	if len(deferred) != 0 {
		t.Errorf("deferred = %v", deferred)
	}
}

func TestPlanMinLookback(t *testing.T) {
	now := time.Now()
	topics := []fetch.Topic{{Slug: "a/1", ParentSlug: "a", Engaged7d: 1, LastFetchedAt: now.Add(-48 * time.Hour)}}
	settings := fetch.PlanSettings{TopicsPerCall: 5, MaxCalls: 10, HotMinEngaged: 1, WarmInterval: time.Hour, PriorityIntervals: hours(1, 1, 1, 1, 1), MaxAge: 14 * 24 * time.Hour}

	for name, tc := range map[string]struct {
		lookback time.Duration
		want     time.Time
	}{
		"none":          {0, now.Add(-48 * time.Hour)},
		"widens":        {7 * 24 * time.Hour, now.Add(-7 * 24 * time.Hour)},
		"keeps older":   {time.Hour, now.Add(-48 * time.Hour)},
		"capped by age": {30 * 24 * time.Hour, now.Add(-14 * 24 * time.Hour)},
	} {
		settings.MinLookback = tc.lookback
		groups, _ := fetch.Plan(topics, settings, now)
		if len(groups) != 1 || !groups[0].Since.Equal(tc.want) {
			t.Errorf("%s: groups = %+v, want since %v", name, groups, tc.want)
		}
	}
}

func TestPlanBacksOffEmptyTopics(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	settings := fetch.PlanSettings{
		TopicsPerCall: 10, MaxCalls: 10, HotMinEngaged: 1, WarmInterval: 24 * time.Hour,
		PriorityIntervals: hours(48, 96, 168, 336, 672), MaxAge: 14 * 24 * time.Hour,
		BackoffAfter: 3, BackoffMaxMultiplier: 4,
	}
	// Warm (followed) topics fetched 60h ago; their interval is 24h before any backoff.
	fetched := now.Add(-60 * time.Hour)
	topic := func(slug string, empty int) fetch.Topic {
		return fetch.Topic{Slug: slug, Followers: 1, LastFetchedAt: fetched, EmptyFetches: empty}
	}
	topics := []fetch.Topic{
		topic("a", 2),  // below BackoffAfter: 24h, due
		topic("b", 3),  // x2 = 48h, due
		topic("c", 4),  // x4 = 96h, not due yet
		topic("d", 20), // capped at x4 = 96h, not due yet
		{Slug: "hot", Engaged7d: 2, LastFetchedAt: fetched, EmptyFetches: 20}, // hot topics never back off
	}
	groups, _ := fetch.Plan(topics, settings, now)
	var got []string
	for _, g := range groups {
		got = append(got, slugsOf(g)...)
	}
	slices.Sort(got)
	if want := []string{"a", "b", "hot"}; !slices.Equal(got, want) {
		t.Errorf("due = %v, want %v", got, want)
	}

	settings.BackoffMaxMultiplier = 1
	groups, _ = fetch.Plan(topics, settings, now)
	if n := len(slugsOf(groups[0])); n != 5 {
		t.Errorf("with the backoff off %d topics are due, want 5", n)
	}
}

func TestPlanBreaking(t *testing.T) {
	now := time.Date(2026, 10, 2, 12, 0, 0, 0, time.UTC)
	settings := fetch.BreakingSettings{
		TopicsPerCall:   2,
		MaxCalls:        2,
		StoriesPerTopic: 1,
		MinImportance:   5,
		HotMinEngaged:   1,
		Lookback:        6 * time.Hour,
	}
	topics := []fetch.Topic{
		{Slug: "cold", Launched: true, Priority: 1},                                                       // no demand: skipped
		{Slug: "parent", HasChildren: true, Followers: 10},                                                // parent: skipped, demand inherited by child
		{Slug: "parent/child", ParentSlug: "parent", Priority: 3, LastFetchedAt: now.Add(-1 * time.Hour)}, // warm via parent, ignores cooldown
		{Slug: "hot", Engaged7d: 5, Priority: 3, LastFetchedAt: now.Add(-10 * time.Minute)},               // hot, ignores cooldown
		{Slug: "headline", Headline: true, Priority: 2},                                                   // warm via headline
		{Slug: "followed", Followers: 3, Priority: 4},                                                     // warm via followers
		{Slug: "extra", Followers: 1, Priority: 5},                                                        // warm, cut by MaxCalls=2 (2*2=4 topics)
	}

	groups := fetch.PlanBreaking(topics, settings, now)
	if len(groups) != 2 {
		t.Fatalf("got %d groups, want 2: %+v", len(groups), groups)
	}

	// Expected order: hot (engaged=5), parent/child (demand=10), followed (demand=3), headline (demand=0, priority=2).
	// extra (demand=1) is still ahead of headline (demand=0), so headline is cut by MaxCalls=2.
	wantFirst := []string{"hot", "parent/child"}
	if got := slugsOf(groups[0]); !slices.Equal(got, wantFirst) {
		t.Errorf("group 0 topics = %v, want %v", got, wantFirst)
	}
	wantSecond := []string{"followed", "extra"}
	if got := slugsOf(groups[1]); !slices.Equal(got, wantSecond) {
		t.Errorf("group 1 topics = %v, want %v", got, wantSecond)
	}

	for i, g := range groups {
		if !g.Breaking {
			t.Errorf("group %d: Breaking = false, want true", i)
		}
		if !strings.HasPrefix(g.Slug, "breaking:") {
			t.Errorf("group %d: Slug = %q, want breaking: prefix", i, g.Slug)
		}
		if wantSince := now.Add(-6 * time.Hour); !g.Since.Equal(wantSince) {
			t.Errorf("group %d: Since = %v, want %v", i, g.Since, wantSince)
		}
		if g.MinImportance != 5 || g.PerTopic != 1 {
			t.Errorf("group %d: MinImportance=%d PerTopic=%d, want 5, 1", i, g.MinImportance, g.PerTopic)
		}
	}
}
