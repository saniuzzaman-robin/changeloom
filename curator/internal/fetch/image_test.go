package fetch

import (
	"bytes"
	"context"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func makePNG(t *testing.T, w, h int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	img.Set(0, 0, color.RGBA{R: 20, G: 120, B: 220, A: 255})
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestExtractMetaImagePriority(t *testing.T) {
	doc := `<!doctype html><html><head>
		<meta name="twitter:image" content="https://cdn.example.com/tw.jpg">
		<meta property="og:image" content="https://cdn.example.com/og.jpg">
		<meta property="og:image:secure_url" content="https://cdn.example.com/secure.jpg">
	</head><body><meta property="og:image:secure_url" content="https://cdn.example.com/body.jpg"></body></html>`

	got := extractMetaImage(strings.NewReader(doc))
	if got != "https://cdn.example.com/secure.jpg" {
		t.Fatalf("got %q, want secure_url", got)
	}
}

func TestHTTPImageFetcher_ValidAndFallback(t *testing.T) {
	goodPNG := makePNG(t, 800, 450)
	tinyPNG := makePNG(t, 100, 100)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/bad-page":
			w.Header().Set("Content-Type", "text/html")
			_, _ = w.Write([]byte(`<html><head><meta property="og:image" content="/tiny.png"></head></html>`))
		case "/good-page":
			w.Header().Set("Content-Type", "text/html")
			_, _ = w.Write([]byte(`<html><head><meta property="og:image" content="/hero.png"></head></html>`))
		case "/svg-page":
			w.Header().Set("Content-Type", "text/html")
			_, _ = w.Write([]byte(`<html><head><meta property="og:image" content="/logo.svg"></head></html>`))
		case "/tiny.png":
			w.Header().Set("Content-Type", "image/png")
			_, _ = w.Write(tinyPNG)
		case "/hero.png":
			w.Header().Set("Content-Type", "image/png")
			_, _ = w.Write(goodPNG)
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	f := newHTTPImageFetcherWithOptions(true)

	// Falls back from tiny image on source 1 to valid 800x450 image on source 2.
	meta, ok := f.Fetch(context.Background(), []Source{
		{URL: srv.URL + "/bad-page", Name: "Bad"},
		{URL: srv.URL + "/good-page", Name: "Good"},
	})
	if !ok {
		t.Fatal("expected verified image from fallback source")
	}
	if meta.URL != srv.URL+"/hero.png" || meta.Width != 800 || meta.Height != 450 {
		t.Fatalf("unexpected meta: %+v", meta)
	}

	// Rejects SVG candidate.
	if _, ok := f.Fetch(context.Background(), []Source{{URL: srv.URL + "/svg-page", Name: "SVG"}}); ok {
		t.Fatal("expected SVG image to be rejected")
	}

	// Production fetcher refuses loopback addresses.
	prod := newHTTPImageFetcher()
	if _, ok := prod.Fetch(context.Background(), []Source{{URL: srv.URL + "/good-page", Name: "Loopback"}}); ok {
		t.Fatal("expected production fetcher to refuse loopback address")
	}
}
