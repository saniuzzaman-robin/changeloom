package httpapi

import (
	"slices"
	"strings"

	"github.com/saniuzzaman-robin/changeloom/backend/internal/db"
)

// discoveryStride places at most 1 non-followed discovery story after every 4 followed stories
// (~15–20% of the feed), and never at slot 0 when followed stories are available.
const discoveryStride = 4

// mixPage re-orders one timeline page so that:
//  1. At most mix.MaxTopicRun stories in a row share a root topic, where the page allows it.
//  2. Unread discovery stories (tier != tierFollowed) are interleaved gently (~1 per 4 followed
//     stories) and never occupy slot 0 when unread followed stories are present.
//  3. Read stories stay in their own section at the end.
//
// The page's set of stories never changes, so the cursor taken from the ranked page stays valid.
func mixPage(rows []db.ListTimelineRow, mix TimelineMix) []db.ListTimelineRow {
	if len(rows) < 2 {
		return rows
	}
	out := make([]db.ListTimelineRow, 0, len(rows))
	for start := 0; start < len(rows); {
		end := start + 1
		for end < len(rows) && sameSection(rows[end], rows[start]) {
			end++
		}
		out = append(out, mixSection(rows[start:end], mix)...)
		start = end
	}
	return out
}

// sameSection keeps unread stories together (followed + discovery) and read stories separate.
func sameSection(a, b db.ListTimelineRow) bool {
	return (a.ReadAt != nil) == (b.ReadAt != nil)
}

func mixSection(rows []db.ListTimelineRow, mix TimelineMix) []db.ListTimelineRow {
	remaining := make([]db.ListTimelineRow, len(rows))
	copy(remaining, rows)
	roots := make(map[int64][]string, len(rows))
	for _, r := range rows {
		roots[r.ID] = rootTopics(r.Topics)
	}
	out := make([]db.ListTimelineRow, 0, len(rows))
	followedSinceDiscovery := 0
	for len(remaining) > 0 {
		hasFollowed := slices.ContainsFunc(remaining, func(r db.ListTimelineRow) bool { return r.Tier == tierFollowed })
		allowDiscovery := !hasFollowed || (len(out) > 0 && followedSinceDiscovery >= discoveryStride)

		pick := -1
		// First pass: satisfy both discovery cadence and root-topic run limit.
		for i, r := range remaining {
			if r.Tier != tierFollowed && !allowDiscovery {
				continue
			}
			if fitsMix(out, r, roots, mix) {
				pick = i
				break
			}
		}
		// Second pass: relax root-topic run limit while still respecting discovery cadence.
		if pick == -1 {
			for i, r := range remaining {
				if r.Tier != tierFollowed && !allowDiscovery {
					continue
				}
				pick = i
				break
			}
		}
		if pick == -1 {
			pick = 0
		}
		chosen := remaining[pick]
		out = append(out, chosen)
		remaining = append(remaining[:pick], remaining[pick+1:]...)
		if chosen.Tier == tierFollowed {
			followedSinceDiscovery++
		} else {
			followedSinceDiscovery = 0
		}
	}
	return out
}

// fitsMix reports whether r can follow placed without breaking the root-topic run limit.
func fitsMix(placed []db.ListTimelineRow, r db.ListTimelineRow, roots map[int64][]string, mix TimelineMix) bool {
	if mix.MaxTopicRun < 1 || len(placed) < mix.MaxTopicRun {
		return true
	}
	recent := placed[len(placed)-mix.MaxTopicRun:]
	for _, root := range roots[r.ID] {
		inAll := true
		for _, p := range recent {
			if !slices.Contains(roots[p.ID], root) {
				inAll = false
				break
			}
		}
		if inAll {
			return false
		}
	}
	return true
}

// rootTopics returns the distinct root slugs of topic slugs ("web/react" has root "web").
func rootTopics(slugs []string) []string {
	var out []string
	for _, s := range slugs {
		root, _, _ := strings.Cut(s, "/")
		if !slices.Contains(out, root) {
			out = append(out, root)
		}
	}
	return out
}
