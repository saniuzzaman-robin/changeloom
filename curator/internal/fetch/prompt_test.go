package fetch_test

import (
	"strings"
	"testing"
	"time"

	"github.com/saniuzzaman-robin/changeloom/curator/internal/config"
	"github.com/saniuzzaman-robin/changeloom/curator/internal/fetch"
)

func TestPromptDealsSectionOnlyForDealTopics(t *testing.T) {
	since := time.Date(2026, 10, 2, 0, 0, 0, 0, time.UTC)
	news := fetch.Group{Topics: []fetch.Topic{{Slug: "languages/go", Name: "Go"}}, Since: since, PerTopic: 5}
	deals := fetch.Group{Topics: []fetch.Topic{{Slug: "deals/laptops", Name: "Laptop Deals"}}, Since: since, PerTopic: 5}

	for _, style := range []config.PromptStyle{config.PromptFrontier, config.PromptCompact} {
		if p := fetch.Prompt(style, news, nil); strings.Contains(p, "## Deals") {
			t.Errorf("%s prompt for a news topic has the deals section", style)
		}
		p := fetch.Prompt(style, deals, nil)
		if !strings.Contains(p, "## Deals") || strings.Contains(p, "%%") || !strings.Contains(p, "10%") {
			t.Errorf("%s prompt for a deal topic lacks a clean deals section:\n%s", style, p)
		}
	}
}

func TestPromptAsksForMajorStoriesOnly(t *testing.T) {
	since := time.Date(2026, 10, 2, 0, 0, 0, 0, time.UTC)
	news := fetch.Group{Topics: []fetch.Topic{{Slug: "languages/go", Name: "Go"}}, Since: since, PerTopic: 3, MinImportance: 3}
	deals := fetch.Group{Topics: []fetch.Topic{{Slug: "deals/laptops", Name: "Laptop Deals"}}, Since: since, PerTopic: 3}

	for _, style := range []config.PromptStyle{config.PromptFrontier, config.PromptCompact} {
		p := fetch.Prompt(style, news, nil)
		for _, recall := range []string{"importance 1 or 2", "even a minor one", "should not come back empty", "should only come back empty"} {
			if strings.Contains(p, recall) {
				t.Errorf("%s prompt still asks for minor items (%q)", style, recall)
			}
		}
		if !strings.Contains(p, "Only return stories of importance 3 or higher") || !strings.Contains(p, "sorry to miss") {
			t.Errorf("%s prompt lacks the bar:\n%s", style, p)
		}
		if p := fetch.Prompt(style, deals, nil); strings.Contains(p, "Only return stories of importance") || strings.Contains(p, "%!") {
			t.Errorf("%s deals prompt states a floor or has a format error:\n%s", style, p)
		}
	}
}

func TestPromptKnownStoriesListTitlesOnly(t *testing.T) {
	g := fetch.Group{Topics: []fetch.Topic{{Slug: "languages/go", Name: "Go"}}, Since: time.Now(), PerTopic: 5}
	p := fetch.Prompt(config.PromptFrontier, g, []fetch.StoryRef{{Title: "Go 1.26 released"}})
	if !strings.Contains(p, "## Already covered") || !strings.Contains(p, "- Go 1.26 released\n") {
		t.Errorf("prompt lacks the known story:\n%s", p)
	}
}

func TestPromptBreakingSection(t *testing.T) {
	since := time.Date(2026, 10, 2, 6, 30, 0, 0, time.UTC)
	regular := fetch.Group{Topics: []fetch.Topic{{Slug: "languages/go", Name: "Go"}}, Since: since, PerTopic: 3, MinImportance: 3}
	breaking := fetch.Group{Topics: []fetch.Topic{{Slug: "languages/go", Name: "Go"}}, Since: since, PerTopic: 1, MinImportance: 5, Breaking: true}

	for _, style := range []config.PromptStyle{config.PromptFrontier, config.PromptCompact} {
		if p := fetch.Prompt(style, regular, nil); strings.Contains(p, "## Breaking news") {
			t.Errorf("%s regular prompt unexpectedly has breaking section", style)
		}
		p := fetch.Prompt(style, breaking, nil)
		if !strings.Contains(p, "## Breaking news") || !strings.Contains(p, "2026-10-02T06:30:00Z") || !strings.Contains(p, "importance 5 or higher") {
			t.Errorf("%s breaking prompt missing expected breaking instructions:\n%s", style, p)
		}
	}
}
