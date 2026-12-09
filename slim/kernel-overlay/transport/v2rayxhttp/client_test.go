// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim
// Design references Xray's XHTTP implementation (Apache-2.0).

package v2rayxhttp

import (
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
)

func newTestClient(t *testing.T, opts option.V2RayXHTTPOptions) *Client {
	t.Helper()
	padding, err := parseIntRange(opts.XPaddingBytes, defaultPaddingRange)
	if err != nil {
		t.Fatalf("parse padding: %v", err)
	}
	u, err := url.Parse("https://example.com/mubox")
	if err != nil {
		t.Fatalf("parse url: %v", err)
	}
	return &Client{
		requestURL: *u,
		host:       "example.com",
		headers:    opts.Headers.Build(),
		mode:       ModePacketUp,
		options:    opts,
		padding:    padding,
	}
}

func TestEffectiveMode(t *testing.T) {
	cases := []struct {
		name              string
		mode              string
		hasReality        bool
		hasDownloadConfig bool
		want              string
	}{
		{"explicit stream-one wins", "stream-one", false, false, "stream-one"},
		{"explicit packet-up wins over reality", "packet-up", true, false, "packet-up"},
		{"explicit stream-up wins", "stream-up", false, false, "stream-up"},
		{"explicit stream-down wins", "stream-down", true, true, "stream-down"},
		{"empty no reality", "", false, false, "packet-up"},
		{"auto no reality", "auto", false, false, "packet-up"},
		{"auto reality no download", "auto", true, false, "stream-one"},
		{"empty reality no download", "", true, false, "stream-one"},
		{"auto reality with download", "auto", true, true, "stream-up"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := effectiveMode(tc.mode, tc.hasReality, tc.hasDownloadConfig); got != tc.want {
				t.Fatalf("effectiveMode(%q, %v, %v) = %q, want %q", tc.mode, tc.hasReality, tc.hasDownloadConfig, got, tc.want)
			}
		})
	}
}

func TestIsRealityConfig(t *testing.T) {
	if isRealityConfig(nil) {
		t.Fatal("nil config must not be reality")
	}
	if isRealityConfig(&tls.STDClientConfig{}) {
		t.Fatal("STD client config must not be reality")
	}
}

func TestParseIntRange(t *testing.T) {
	cases := []struct {
		in, fallback string
		wantMin      int
		wantMax      int
		wantErr      bool
	}{
		{"100-200", "100-1000", 100, 200, false},
		{"200", "100-1000", 200, 200, false},
		{"", "100-1000", 100, 1000, false},
		{"200-100", "100-1000", 0, 0, true},
		{"abc", "100-1000", 0, 0, true},
		{"1-2-3", "100-1000", 0, 0, true},
	}
	for _, tc := range cases {
		got, err := parseIntRange(tc.in, tc.fallback)
		if tc.wantErr {
			if err == nil {
				t.Fatalf("parseIntRange(%q) expected error", tc.in)
			}
			continue
		}
		if err != nil {
			t.Fatalf("parseIntRange(%q) unexpected error: %v", tc.in, err)
		}
		if got.min != tc.wantMin || got.max != tc.wantMax {
			t.Fatalf("parseIntRange(%q) = %+v, want min=%d max=%d", tc.in, got, tc.wantMin, tc.wantMax)
		}
	}
}

func TestBuildRequestHeadersAndGRPC(t *testing.T) {
	c := newTestClient(t, option.V2RayXHTTPOptions{})
	// Body present, NoGRPCHeader false: gRPC disguise must be set.
	req, err := c.buildRequest(http.MethodPost, "https://example.com/mubox/test-session-id", strings.NewReader("x"), false)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := req.Header.Get("Content-Type"); got != "application/grpc" {
		t.Fatalf("Content-Type = %q, want application/grpc", got)
	}
	if got := req.Host; got != "example.com" {
		t.Fatalf("Host = %q, want example.com", got)
	}

	// NoGRPCHeader true: no gRPC disguise.
	c2 := newTestClient(t, option.V2RayXHTTPOptions{NoGRPCHeader: true})
	req2, err := c2.buildRequest(http.MethodPost, "https://example.com/mubox/test-session-id", strings.NewReader("x"), false)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := req2.Header.Get("Content-Type"); got != "" {
		t.Fatalf("Content-Type = %q, want empty with NoGRPCHeader", got)
	}

	// User-supplied Content-Type is never replaced.
	c3 := newTestClient(t, option.V2RayXHTTPOptions{
		Headers: badoption.HTTPHeader{"Content-Type": {"application/octet-stream"}},
	})
	req3, err := c3.buildRequest(http.MethodPost, "https://example.com/mubox/test-session-id", strings.NewReader("x"), false)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := req3.Header.Get("Content-Type"); got != "application/octet-stream" {
		t.Fatalf("Content-Type = %q, want user value preserved", got)
	}
}

func TestBuildRequestSSEAccept(t *testing.T) {
	c := newTestClient(t, option.V2RayXHTTPOptions{})
	req, err := c.buildRequest(http.MethodGet, "https://example.com/mubox/test-session-id", nil, true)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := req.Header.Get("Accept"); got != "text/event-stream" {
		t.Fatalf("Accept = %q, want text/event-stream on download", got)
	}

	c2 := newTestClient(t, option.V2RayXHTTPOptions{NoSSEHeader: true})
	req2, err := c2.buildRequest(http.MethodGet, "https://example.com/mubox/test-session-id", nil, true)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := req2.Header.Get("Accept"); got != "*/*" {
		t.Fatalf("Accept = %q, want browser default */* with NoSSEHeader", got)
	}

	// Upload requests do not get the SSE Accept header; they get the
	// browser default */* instead.
	req3, err := c.buildRequest(http.MethodPost, "https://example.com/mubox/test-session-id", strings.NewReader("x"), false)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := req3.Header.Get("Accept"); got != "*/*" {
		t.Fatalf("Accept = %q, want browser default */* on upload", got)
	}
}

func TestBuildRequestBrowserHeaders(t *testing.T) {
	c := newTestClient(t, option.V2RayXHTTPOptions{})
	req, err := c.buildRequest(http.MethodPost, "https://example.com/mubox/test-session-id", strings.NewReader("x"), false)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	// Xray-equivalent default browser headers are present.
	if got := req.Header.Get("User-Agent"); !strings.Contains(got, "Chrome/") || !strings.Contains(got, "Mozilla/5.0") {
		t.Fatalf("User-Agent = %q, want a Chrome UA", got)
	}
	// Sec-CH-UA carries Chromium + Google Chrome at the computed major
	// version plus one GREASE "Not?A Brand" entry, in shuffled order.
	uach := req.Header.Get("Sec-CH-UA")
	if !strings.Contains(uach, `"Chromium";v="`) || !strings.Contains(uach, `"Google Chrome";v="`) || !strings.Contains(uach, "Brand") {
		t.Fatalf("Sec-CH-UA = %q, want Chromium + Google Chrome + GREASE brand", uach)
	}
	// The computed major version must be sane (>= 158, the corrected
	// anchor) and consistent between the UA and Sec-CH-UA.
	ua := req.Header.Get("User-Agent")
	uaVersion := strings.Split(strings.Split(ua, "Chrome/")[1], ".")[0]
	if v, err := strconv.Atoi(uaVersion); err != nil || v < 158 {
		t.Fatalf("UA Chrome major = %q, want >= 158", uaVersion)
	}
	if !strings.Contains(uach, `"Chromium";v="`+uaVersion+`"`) {
		t.Fatalf("Sec-CH-UA %q does not match UA version %q", uach, uaVersion)
	}
	if got := req.Header.Get("Sec-Fetch-Mode"); got != "cors" {
		t.Fatalf("Sec-Fetch-Mode = %q, want cors", got)
	}
	if got := req.Header.Get("Sec-Fetch-Dest"); got != "empty" {
		t.Fatalf("Sec-Fetch-Dest = %q, want empty", got)
	}
	if got := req.Header.Get("Sec-Fetch-Site"); got != "same-origin" {
		t.Fatalf("Sec-Fetch-Site = %q, want same-origin", got)
	}
	if got := req.Header.Get("Accept-Language"); got != "en-US,en;q=0.9" {
		t.Fatalf("Accept-Language = %q, want en-US,en;q=0.9", got)
	}
	if got := req.Header.Get("Sec-CH-UA-Mobile"); got != "?0" {
		t.Fatalf("Sec-CH-UA-Mobile = %q, want ?0", got)
	}
	// Download keeps its SSE Accept header, not the browser */*.
	reqDL, err := c.buildRequest(http.MethodGet, "https://example.com/mubox/test-session-id", nil, true)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := reqDL.Header.Get("Accept"); got != "text/event-stream" {
		t.Fatalf("Accept = %q, want text/event-stream preserved on download", got)
	}
	// A user-supplied User-Agent is never overwritten.
	c2 := newTestClient(t, option.V2RayXHTTPOptions{
		Headers: badoption.HTTPHeader{"User-Agent": {"MyAgent/1.0"}},
	})
	req2, err := c2.buildRequest(http.MethodPost, "https://example.com/mubox/test-session-id", strings.NewReader("x"), false)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := req2.Header.Get("User-Agent"); got != "MyAgent/1.0" {
		t.Fatalf("User-Agent = %q, want user value preserved", got)
	}
}

func TestBuildRequestPadding(t *testing.T) {
	c := newTestClient(t, option.V2RayXHTTPOptions{XPaddingBytes: "10-20"})
	req, err := c.buildRequest(http.MethodGet, "https://example.com/mubox/test-session-id", nil, true)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	referer := req.Header.Get("Referer")
	if referer == "" {
		t.Fatal("Referer padding missing")
	}
	u, err := url.Parse(referer)
	if err != nil {
		t.Fatalf("parse Referer: %v", err)
	}
	pad := u.Query().Get("x_padding")
	if len(pad) < 10 || len(pad) > 20 {
		t.Fatalf("x_padding length = %d, want in [10,20]", len(pad))
	}
	// A user-supplied Referer is never overwritten.
	c2 := newTestClient(t, option.V2RayXHTTPOptions{
		XPaddingBytes: "10-20",
		Headers:       badoption.HTTPHeader{"Referer": {"https://example.com/keep"}},
	})
	req2, err := c2.buildRequest(http.MethodGet, "https://example.com/mubox/test-session-id", nil, true)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	if got := req2.Header.Get("Referer"); got != "https://example.com/keep" {
		t.Fatalf("Referer = %q, want user value preserved", got)
	}
}

func TestBuildRequestCustomHeadersPreserved(t *testing.T) {
	c := newTestClient(t, option.V2RayXHTTPOptions{
		Headers: badoption.HTTPHeader{
			"X-Custom": {"one", "two"},
			"Host":     {"custom.example.com"},
		},
	})
	req, err := c.buildRequest(http.MethodGet, "https://example.com/mubox/test-session-id", nil, true)
	if err != nil {
		t.Fatalf("buildRequest: %v", err)
	}
	vals := req.Header.Values("X-Custom")
	if len(vals) != 2 || vals[0] != "one" || vals[1] != "two" {
		t.Fatalf("X-Custom = %v, want [one two]", vals)
	}
	// The Host header field (not the Header map) still comes from the client host.
	if req.Host != "example.com" {
		t.Fatalf("Host = %q, want example.com", req.Host)
	}
}

func TestSessionURL(t *testing.T) {
	c := newTestClient(t, option.V2RayXHTTPOptions{})
	if got := c.sessionURL("test-session-id", 0, false); got != "https://example.com/mubox/test-session-id" {
		t.Fatalf("sessionURL = %q", got)
	}
	if got := c.sessionURL("test-session-id", 3, true); got != "https://example.com/mubox/test-session-id/3" {
		t.Fatalf("sessionURL with seq = %q", got)
	}
	// stream-one has no session id: the request must keep the trailing
	// slash, otherwise Xray rejects it with "failed to validate path,
	// request:/mubox, config:/mubox/".
	if got := c.sessionURL("", 0, false); got != "https://example.com/mubox/" {
		t.Fatalf("stream-one sessionURL = %q", got)
	}
}

// Two packet-up dials must get different session ids. Sharing one id makes
// concurrent dials corrupt each other on the server (verified on device
// 2026-12-08: concurrent packet-up dials produced "tls: bad record MAC").
func TestNewSessionIDUniquePerDial(t *testing.T) {
	id1, err := newSessionID(ModePacketUp)
	if err != nil {
		t.Fatalf("newSessionID: %v", err)
	}
	id2, err := newSessionID(ModePacketUp)
	if err != nil {
		t.Fatalf("newSessionID: %v", err)
	}
	if id1 == "" || id2 == "" {
		t.Fatal("session id must not be empty for packet-up")
	}
	if id1 == id2 {
		t.Fatalf("two packet-up dials got the same session id %q", id1)
	}
	if id, err := newSessionID(ModeStreamOne); err != nil || id != "" {
		t.Fatalf("stream-one session id = %q, err = %v, want empty", id, err)
	}
}

