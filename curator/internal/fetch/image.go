package fetch

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"image"
	_ "image/gif"  // register GIF decoder for image.DecodeConfig
	_ "image/jpeg" // register JPEG decoder for image.DecodeConfig
	_ "image/png"  // register PNG decoder for image.DecodeConfig
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"syscall"
	"time"

	"golang.org/x/net/html"
)

const (
	imagePageTimeout    = 6 * time.Second
	imageProbeTimeout   = 6 * time.Second
	imageMaxRedirects   = 5
	imageMaxHeadBytes   = 256 << 10 // 256 KiB of HTML head
	imageMaxProbeBytes  = 64 << 10  // 64 KiB for header decode
	imageMaxSources     = 2
	imageEnrichParallel = 4
	imageMinWidth       = 400
	imageMinHeight      = 200
	imageMaxDimension   = 8000
	imageMinAspectRatio = 0.7
	imageMaxAspectRatio = 2.8
	imageFetcherUA      = "changeloom-curator/1.0"
)

// ImageMeta is a verified third-party article photo.
type ImageMeta struct {
	URL    string
	Width  int16
	Height int16
}

// ImageFetcher resolves and verifies a lead photo from a story's source URLs.
type ImageFetcher interface {
	Fetch(ctx context.Context, sources []Source) (ImageMeta, bool)
}

type httpImageFetcher struct {
	client       *http.Client
	allowPrivate bool
}

func newHTTPImageFetcher() *httpImageFetcher {
	return newHTTPImageFetcherWithOptions(false)
}

func newHTTPImageFetcherWithOptions(allowPrivate bool) *httpImageFetcher {
	dialer := &net.Dialer{Timeout: 5 * time.Second}
	if !allowPrivate {
		dialer.Control = refusePrivateAddress
	}
	client := &http.Client{
		Timeout:   imagePageTimeout,
		Transport: &http.Transport{DialContext: dialer.DialContext},
		CheckRedirect: func(_ *http.Request, via []*http.Request) error {
			if len(via) >= imageMaxRedirects {
				return errors.New("too many redirects")
			}
			return nil
		},
	}
	return &httpImageFetcher{client: client, allowPrivate: allowPrivate}
}

func refusePrivateAddress(_, address string, _ syscall.RawConn) error {
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		return fmt.Errorf("parse address %q: %w", address, err)
	}
	ip := net.ParseIP(host)
	if ip == nil || ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsUnspecified() {
		return fmt.Errorf("refusing non-public address %s", host)
	}
	return nil
}

// Fetch tries up to imageMaxSources source pages in order and returns the first verified HTTPS
// photo suitable for a 16:9 card banner.
func (f *httpImageFetcher) Fetch(ctx context.Context, sources []Source) (ImageMeta, bool) {
	tried := 0
	for _, src := range sources {
		if tried >= imageMaxSources {
			break
		}
		if ctx.Err() != nil {
			return ImageMeta{}, false
		}
		tried++
		candidate, ok := f.extractCandidate(ctx, src.URL)
		if !ok {
			continue
		}
		meta, ok := f.verifyImage(ctx, candidate)
		if ok {
			return meta, true
		}
	}
	return ImageMeta{}, false
}

func (f *httpImageFetcher) extractCandidate(ctx context.Context, pageURL string) (string, bool) {
	pctx, cancel := context.WithTimeout(ctx, imagePageTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(pctx, http.MethodGet, pageURL, http.NoBody)
	if err != nil {
		return "", false
	}
	req.Header.Set("User-Agent", imageFetcherUA)
	req.Header.Set("Accept", "text/html,application/xhtml+xml")

	resp, err := f.client.Do(req)
	if err != nil {
		return "", false
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return "", false
	}
	ct := strings.ToLower(resp.Header.Get("Content-Type"))
	if ct != "" && !strings.Contains(ct, "html") && !strings.Contains(ct, "xml") {
		return "", false
	}

	raw := extractMetaImage(io.LimitReader(resp.Body, imageMaxHeadBytes))
	if raw == "" {
		return "", false
	}
	resolved, ok := resolveImageURL(resp.Request.URL, raw, f.allowPrivate)
	if !ok {
		return "", false
	}
	return resolved, true
}

// extractMetaImage scans HTML head meta tags and returns the best image candidate in priority
// order: og:image:secure_url > og:image > twitter:image > twitter:image:src.
func extractMetaImage(r io.Reader) string {
	z := html.NewTokenizer(r)
	var ogSecure, ogImage, twImage, twImageSrc string
	for {
		tt := z.Next()
		switch tt {
		case html.ErrorToken:
			return firstNonEmpty(ogSecure, ogImage, twImage, twImageSrc)
		case html.EndTagToken:
			tn, _ := z.TagName()
			if bytes.EqualFold(tn, []byte("head")) {
				return firstNonEmpty(ogSecure, ogImage, twImage, twImageSrc)
			}
		case html.StartTagToken, html.SelfClosingTagToken:
			tn, hasAttr := z.TagName()
			if bytes.EqualFold(tn, []byte("body")) {
				return firstNonEmpty(ogSecure, ogImage, twImage, twImageSrc)
			}
			if !bytes.EqualFold(tn, []byte("meta")) || !hasAttr {
				continue
			}
			var key, content string
			for {
				k, v, more := z.TagAttr()
				ks := strings.ToLower(string(k))
				switch ks {
				case "property", "name":
					if key == "" {
						key = strings.ToLower(strings.TrimSpace(string(v)))
					}
				case "content":
					content = strings.TrimSpace(string(v))
				}
				if !more {
					break
				}
			}
			if content == "" {
				continue
			}
			switch key {
			case "og:image:secure_url":
				if ogSecure == "" {
					ogSecure = content
				}
			case "og:image", "og:image:url":
				if ogImage == "" {
					ogImage = content
				}
			case "twitter:image":
				if twImage == "" {
					twImage = content
				}
			case "twitter:image:src":
				if twImageSrc == "" {
					twImageSrc = content
				}
			}
		}
	}
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if v != "" {
			return v
		}
	}
	return ""
}

func resolveImageURL(base *url.URL, raw string, allowHTTP bool) (string, bool) {
	raw = strings.TrimSpace(raw)
	if raw == "" || strings.HasPrefix(strings.ToLower(raw), "data:") {
		return "", false
	}
	u, err := url.Parse(raw)
	if err != nil {
		return "", false
	}
	if base != nil {
		u = base.ResolveReference(u)
	}
	u.Fragment = ""
	scheme := strings.ToLower(u.Scheme)
	if scheme != "https" && (!allowHTTP || scheme != "http") {
		return "", false
	}
	if u.Hostname() == "" {
		return "", false
	}
	lowerPath := strings.ToLower(u.Path)
	if strings.HasSuffix(lowerPath, ".svg") || strings.HasSuffix(lowerPath, ".ico") ||
		strings.Contains(lowerPath, "/favicon") || strings.Contains(strings.ToLower(u.Hostname()), "gravatar.com") {
		return "", false
	}
	return u.String(), true
}

func (f *httpImageFetcher) verifyImage(ctx context.Context, imgURL string) (ImageMeta, bool) {
	pctx, cancel := context.WithTimeout(ctx, imageProbeTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(pctx, http.MethodGet, imgURL, http.NoBody)
	if err != nil {
		return ImageMeta{}, false
	}
	req.Header.Set("User-Agent", imageFetcherUA)
	req.Header.Set("Accept", "image/webp,image/jpeg,image/png,image/gif,*/*;q=0.5")
	req.Header.Set("Range", fmt.Sprintf("bytes=0-%d", imageMaxProbeBytes-1))

	resp, err := f.client.Do(req)
	if err != nil {
		return ImageMeta{}, false
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent {
		return ImageMeta{}, false
	}
	ct := strings.ToLower(resp.Header.Get("Content-Type"))
	if !strings.HasPrefix(ct, "image/") || strings.Contains(ct, "svg") || strings.Contains(ct, "icon") {
		return ImageMeta{}, false
	}
	head, err := io.ReadAll(io.LimitReader(resp.Body, imageMaxProbeBytes))
	if err != nil || len(head) < 16 {
		return ImageMeta{}, false
	}
	w, h, ok := decodeImageDimensions(head)
	if !ok {
		return ImageMeta{}, false
	}
	if w < imageMinWidth || h < imageMinHeight || w > imageMaxDimension || h > imageMaxDimension {
		return ImageMeta{}, false
	}
	ratio := float64(w) / float64(h)
	if ratio < imageMinAspectRatio || ratio > imageMaxAspectRatio {
		return ImageMeta{}, false
	}
	finalURL := imgURL
	if resp.Request != nil && resp.Request.URL != nil {
		if resolved, valid := resolveImageURL(nil, resp.Request.URL.String(), f.allowPrivate); valid {
			finalURL = resolved
		}
	}
	return ImageMeta{URL: finalURL, Width: int16(w), Height: int16(h)}, true //nolint:gosec // bounded by imageMaxDimension
}

// decodeImageDimensions reads width and height from JPEG, PNG, GIF, or WebP headers.
func decodeImageDimensions(data []byte) (int, int, bool) {
	if cfg, _, err := image.DecodeConfig(bytes.NewReader(data)); err == nil && cfg.Width > 0 && cfg.Height > 0 {
		return cfg.Width, cfg.Height, true
	}
	return decodeWebPDimensions(data)
}

// decodeWebPDimensions parses VP8, VP8L, and VP8X WebP container headers without extra deps.
func decodeWebPDimensions(b []byte) (int, int, bool) {
	if len(b) < 30 || string(b[0:4]) != "RIFF" || string(b[8:12]) != "WEBP" {
		return 0, 0, false
	}
	switch string(b[12:16]) {
	case "VP8X":
		w := int(b[24]) | int(b[25])<<8 | int(b[26])<<16
		h := int(b[27]) | int(b[28])<<8 | int(b[29])<<16
		return w + 1, h + 1, true
	case "VP8 ":
		// Lossy VP8 bitstream: frame tag (3 bytes) + start code 0x9d 0x01 0x2a at offset 23.
		if b[23] != 0x9d || b[24] != 0x01 || b[25] != 0x2a {
			return 0, 0, false
		}
		w := int(binary.LittleEndian.Uint16(b[26:28]) & 0x3fff)
		h := int(binary.LittleEndian.Uint16(b[28:30]) & 0x3fff)
		return w, h, w > 0 && h > 0
	case "VP8L":
		if b[20] != 0x2f {
			return 0, 0, false
		}
		bits := binary.LittleEndian.Uint32(b[21:25])
		w := int(bits&0x3fff) + 1
		h := int((bits>>14)&0x3fff) + 1
		return w, h, true
	default:
		return 0, 0, false
	}
}

func (f *Fetcher) enrichImages(ctx context.Context, stories []Story) {
	if f.images == nil || len(stories) == 0 {
		return
	}
	var wg sync.WaitGroup
	sem := make(chan struct{}, imageEnrichParallel)
	for i := range stories {
		select {
		case sem <- struct{}{}:
		case <-ctx.Done():
			return
		}
		wg.Add(1)
		go func(idx int) {
			defer func() { <-sem; wg.Done() }()
			meta, ok := f.images.Fetch(ctx, stories[idx].Sources)
			if !ok {
				return
			}
			stories[idx].ImageURL = &meta.URL
			stories[idx].ImageWidth = &meta.Width
			stories[idx].ImageHeight = &meta.Height
		}(i)
	}
	wg.Wait()
	attached := 0
	for _, s := range stories {
		if s.ImageURL != nil {
			attached++
		}
	}
	slog.DebugContext(ctx, "enriched story images", "stories", len(stories), "attached", attached)
}
