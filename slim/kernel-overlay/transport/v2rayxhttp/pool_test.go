// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim
// Design references Xray's XHTTP implementation (Apache-2.0).

package v2rayxhttp

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
)

// stubRoundTripper is a RoundTripper that returns a canned response or
// error without touching the network. It lets the pool tests exercise
// Do/doOn without a server.
type stubRoundTripper struct {
	err        error
	statusCode int
}

func (s stubRoundTripper) RoundTrip(req *http.Request) (*http.Response, error) {
	if s.err != nil {
		return nil, s.err
	}
	code := s.statusCode
	if code == 0 {
		code = http.StatusOK
	}
	return &http.Response{
		Status:     http.StatusText(code),
		StatusCode: code,
		Header:     make(http.Header),
		Body:       io.NopCloser(strings.NewReader("")),
		Request:    req,
	}, nil
}

// blockingRoundTripper blocks until the request context is done, then
// returns its error. It models a dead H2 connection: the request hangs
// until the pool's header timeout cancels it.
type blockingRoundTripper struct{}

func (blockingRoundTripper) RoundTrip(req *http.Request) (*http.Response, error) {
	<-req.Context().Done()
	return nil, req.Context().Err()
}

func newTestPool(warm func(*http.Client) error, rt http.RoundTripper) *transportPool {
	return newTransportPool(func() http.RoundTripper { return rt }, warm)
}

func poolEntryIDs(p *transportPool) []int {
	p.mu.Lock()
	defer p.mu.Unlock()
	ids := make([]int, 0, len(p.entries))
	for _, e := range p.entries {
		ids = append(ids, e.id)
	}
	return ids
}

func TestPoolStartsWithThreeEntries(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	if got := len(poolEntryIDs(p)); got != poolMaxEntries {
		t.Fatalf("pool entries = %d, want %d", got, poolMaxEntries)
	}
}

func TestPoolPickPrefersWarmEntries(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	// Only entry 0 is warm: every pick must land on it, so DNS dials
	// never pay a cold handshake once one entry is warm (PR #29).
	p.mu.Lock()
	p.entries[0].warm = true
	p.mu.Unlock()
	for i := 0; i < 5; i++ {
		e, _ := p.pickEntry()
		if e == nil || e.id != 0 {
			t.Fatalf("pick %d = entry %v, want warm entry 0", i, e)
		}
	}
}

func TestPoolPickRoundRobinsWarmEntries(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	p.mu.Lock()
	for _, e := range p.entries {
		e.warm = true
	}
	p.mu.Unlock()
	// Three warm entries: picks spread 0, 1, 2, 0, 1, 2.
	want := []int{0, 1, 2, 0, 1, 2}
	for i, w := range want {
		e, _ := p.pickEntry()
		if e == nil || e.id != w {
			t.Fatalf("pick %d = entry %v, want %d", i, e, w)
		}
	}
}

func TestPoolPickUsesColdEntryWhenNoneWarm(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	// No warm entry (cold start): picks still work, round-robin over
	// all entries — a cold entry is usable, just slower.
	seen := map[int]bool{}
	for i := 0; i < 3; i++ {
		e, _ := p.pickEntry()
		if e == nil {
			t.Fatalf("pick %d = nil, want an entry", i)
		}
		seen[e.id] = true
	}
	if len(seen) != 3 {
		t.Fatalf("cold picks covered %v, want all 3 entries", seen)
	}
}

func TestPoolPerEntryBudgetRetirement(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	// Spend entry 0's whole request budget: the next pick must drop it
	// and hand out a sibling, not retire the whole pool.
	p.mu.Lock()
	spent := p.entries[0]
	spent.requests = spent.maxRequests
	p.mu.Unlock()
	e, _ := p.pickEntry()
	if e == nil || e.id == spent.id {
		t.Fatalf("pick after budget spent = entry %v, want a sibling of %d", e, spent.id)
	}
	for _, id := range poolEntryIDs(p) {
		if id == spent.id {
			t.Fatalf("over-budget entry %d still in pool", spent.id)
		}
	}
}

func TestPoolPerEntryLifetimeRetirement(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	// Age entry 1 past its reusable deadline: it must be pruned at the
	// next pick while its siblings keep serving.
	p.mu.Lock()
	aged := p.entries[1]
	aged.unreusableAt = time.Now().Add(-time.Minute)
	p.mu.Unlock()
	e, _ := p.pickEntry()
	if e == nil || e.id == aged.id {
		t.Fatalf("pick after lifetime expired = entry %v, want a sibling of %d", e, aged.id)
	}
	for _, id := range poolEntryIDs(p) {
		if id == aged.id {
			t.Fatalf("expired entry %d still in pool", aged.id)
		}
	}
}

func TestPoolMarkBrokenEntryIsPerEntry(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	// One H2 death must retire only that entry: the other two keep
	// serving, so a single death does not burn the whole pool and force
	// three cold handshakes (the old global markBroken() did exactly
	// that).
	p.mu.Lock()
	dead := p.entries[0]
	for _, e := range p.entries {
		e.warm = true
	}
	p.mu.Unlock()
	p.markBrokenEntry(dead)
	seen := map[int]bool{}
	for i := 0; i < 6; i++ {
		e, _ := p.pickEntry()
		if e == nil {
			t.Fatalf("pick %d = nil, want an entry", i)
		}
		if e.id == dead.id {
			t.Fatalf("pick %d returned broken entry %d", i, dead.id)
		}
		seen[e.id] = true
	}
	if len(seen) != 2 {
		t.Fatalf("picks after one death covered %v, want the 2 surviving entries", seen)
	}
}

func TestPoolWarmFailureLeavesEntryColdButUsable(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	// A failed warm is advisory: the entry stays cold but usable (its
	// first Do pays a cold handshake) and is NOT marked broken — a
	// WiFi storm can fail probes while real requests still succeed.
	p.warm = func(*http.Client) error { return errors.New("probe failed") }
	p.mu.Lock()
	entry := p.entries[0]
	p.mu.Unlock()
	p.warmEntry(entry)
	p.mu.Lock()
	warm, broken := entry.warm, entry.broken
	p.mu.Unlock()
	if warm {
		t.Fatal("failed warm must not mark the entry warm")
	}
	if broken {
		t.Fatal("failed warm must not mark the entry broken")
	}
	e, _ := p.pickEntry()
	if e == nil {
		t.Fatal("pick after failed warm = nil, want the cold entry")
	}
}

func TestPoolWarmSuccessMarksWarm(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	p.warm = func(*http.Client) error { return nil }
	p.mu.Lock()
	entry := p.entries[0]
	p.mu.Unlock()
	p.warmEntry(entry)
	p.mu.Lock()
	warm := entry.warm
	p.mu.Unlock()
	if !warm {
		t.Fatal("successful warm must mark the entry warm")
	}
}

func TestPoolReprobeFailureRetiresWarmEntry(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	// A failed re-probe IS evidence of death (the entry was alive):
	// the entry is retired and a top-up is triggered.
	p.warm = func(*http.Client) error { return errors.New("reprobe failed") }
	p.mu.Lock()
	entry := p.entries[0]
	entry.warm = true
	p.mu.Unlock()
	p.reprobeEntry(entry)
	p.mu.Lock()
	broken := entry.broken
	p.mu.Unlock()
	if !broken {
		t.Fatal("failed re-probe must mark the warm entry broken")
	}
}

func TestPoolDoMarksWarmOnSuccess(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, "https://example.com/mubox", nil)
	if err != nil {
		t.Fatalf("new request: %v", err)
	}
	resp, entry, err := p.Do(req)
	if err != nil {
		t.Fatalf("Do: %v", err)
	}
	resp.Body.Close()
	if entry == nil {
		t.Fatal("Do must return the entry it used")
	}
	p.mu.Lock()
	warm := entry.warm
	p.mu.Unlock()
	if !warm {
		t.Fatal("successful Do must mark the entry warm")
	}
}

func TestPoolDoRetiresEntryOnTransportError(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{err: errors.New("connection reset")})
	defer p.Close()
	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, "https://example.com/mubox", nil)
	if err != nil {
		t.Fatalf("new request: %v", err)
	}
	_, entry, err := p.Do(req)
	if err == nil {
		t.Fatal("Do with a failing transport must return an error")
	}
	if entry == nil {
		t.Fatal("Do must return the entry even when it fails")
	}
	p.mu.Lock()
	broken := entry.broken
	p.mu.Unlock()
	if !broken {
		t.Fatal("transport error must retire the entry")
	}
	// The next pick must hand out a sibling, not the dead entry.
	next, _ := p.pickEntry()
	if next == nil || next.id == entry.id {
		t.Fatalf("pick after transport error = entry %v, want a sibling of %d", next, entry.id)
	}
}

func TestPoolDoHeaderTimeoutRetiresEntry(t *testing.T) {
	p := newTestPool(nil, blockingRoundTripper{})
	defer p.Close()
	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, "https://example.com/mubox", nil)
	if err != nil {
		t.Fatalf("new request: %v", err)
	}
	start := time.Now()
	_, entry, err := p.Do(req)
	elapsed := time.Since(start)
	if err == nil {
		t.Fatal("Do on a hung transport must return an error")
	}
	if !strings.Contains(err.Error(), "header timeout") {
		t.Fatalf("Do error = %q, want a header timeout", err)
	}
	// The timeout fires at poolHeaderTimeout (5 s), not at the TCP
	// timeout (~10 s) and not immediately.
	if elapsed < poolHeaderTimeout || elapsed > poolHeaderTimeout+2*time.Second {
		t.Fatalf("Do took %v, want ~%v", elapsed, poolHeaderTimeout)
	}
	if entry == nil {
		t.Fatal("Do must return the entry even on timeout")
	}
	p.mu.Lock()
	broken := entry.broken
	p.mu.Unlock()
	if !broken {
		t.Fatal("header timeout must retire the entry")
	}
}

func TestPoolMaintainTopsUpAfterDeaths(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	p.warm = func(*http.Client) error { return nil }
	// Kill two entries: the maintainer must top the pool back up to 3.
	p.mu.Lock()
	p.entries[0].broken = true
	p.entries[1].broken = true
	p.mu.Unlock()
	p.maintainOnce()
	// maintainOnce warms the replacement entries in the background;
	// give the goroutines a moment to finish (they are instant with a
	// succeeding warm), then check the count.
	deadline := time.Now().Add(2 * time.Second)
	for {
		if got := len(poolEntryIDs(p)); got == poolMaxEntries {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("pool entries after maintain = %d, want %d", len(poolEntryIDs(p)), poolMaxEntries)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func TestPoolEntryBudgetsRandomizedInRange(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	defer p.Close()
	now := time.Now()
	p.mu.Lock()
	entries := append([]*poolEntry(nil), p.entries...)
	p.mu.Unlock()
	for _, e := range entries {
		if e.maxRequests < poolMaxRequestsMin || e.maxRequests > poolMaxRequestsMax {
			t.Fatalf("entry %d maxRequests = %d, want [%d, %d]", e.id, e.maxRequests, poolMaxRequestsMin, poolMaxRequestsMax)
		}
		lifetime := e.unreusableAt.Sub(e.created)
		if lifetime < time.Duration(poolMaxReusableSecsMin)*time.Second || lifetime > time.Duration(poolMaxReusableSecsMax)*time.Second {
			t.Fatalf("entry %d reusable lifetime = %v, want [%ds, %ds]", e.id, lifetime, poolMaxReusableSecsMin, poolMaxReusableSecsMax)
		}
		if e.created.Before(now.Add(-time.Minute)) || e.created.After(now.Add(time.Minute)) {
			t.Fatalf("entry %d created = %v, want ~now", e.id, e.created)
		}
	}
}

func TestPoolCloseStopsPool(t *testing.T) {
	p := newTestPool(nil, stubRoundTripper{})
	p.Close()
	if e, _ := p.pickEntry(); e != nil {
		t.Fatalf("pick after Close = entry %v, want nil", e)
	}
	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, "https://example.com/mubox", nil)
	if err != nil {
		t.Fatalf("new request: %v", err)
	}
	if _, _, err := p.Do(req); err == nil {
		t.Fatal("Do after Close must return an error")
	}
}

// The download pool must be created with the same 3-entry Xmux as the
// main pool when DownloadSettings is present (v1.2.4 created it with a
// nil warm and no standby at all). With a nil dialer the warm is nil
// by design (a probe would panic dialing through it); production
// passes a real dialer and attaches warmDownloadStandby.
func TestDownloadPoolCreatedWithThreeEntries(t *testing.T) {
	addr := M.ParseSocksaddr("example.com:443")
	ctx := context.Background()
	c, err := NewClient(ctx, nil, addr, option.V2RayXHTTPOptions{
		Mode:             "packet-up",
		DownloadSettings: &option.V2RayXHTTPDownloadSettings{},
	}, nil)
	if err != nil {
		t.Fatalf("NewClient with DownloadSettings: %v", err)
	}
	client := c.(*Client)
	if client.downloadPool == nil {
		t.Fatal("downloadPool must be created when DownloadSettings is present")
	}
	if got := len(poolEntryIDs(client.downloadPool)); got != poolMaxEntries {
		t.Fatalf("download pool entries = %d, want %d", got, poolMaxEntries)
	}
	if client.downloadPool.warm != nil {
		t.Fatal("download pool warm must be nil with a nil dialer (by design)")
	}
	if got := len(poolEntryIDs(client.httpClient)); got != poolMaxEntries {
		t.Fatalf("main pool entries = %d, want %d", got, poolMaxEntries)
	}
}

// warmDownloadStandby must probe the DOWNLOAD leg (its own URL, headers
// and host), not the main leg, so a separate download server gets a
// genuinely warm connection.
func TestWarmDownloadStandbyProbesDownloadURL(t *testing.T) {
	u, err := url.Parse("https://example.com/mubox")
	if err != nil {
		t.Fatalf("parse url: %v", err)
	}
	dlURL, err := url.Parse("https://dl.example.com/dl")
	if err != nil {
		t.Fatalf("parse download url: %v", err)
	}
	c := &Client{
		ctx:             context.Background(),
		requestURL:      *u,
		downloadURL:     *dlURL,
		host:            "example.com",
		downloadHost:    "dl.example.com",
		headers:         http.Header{"X-Main": []string{"1"}},
		downloadHeaders: http.Header{"X-Download": []string{"1"}},
		downloadPath:    "/dl",
	}
	var gotReq *http.Request
	raw := &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
		gotReq = req
		return &http.Response{
			Status:     "200 OK",
			StatusCode: http.StatusOK,
			Header:     make(http.Header),
			Body:       io.NopCloser(strings.NewReader("")),
			Request:    req,
		}, nil
	})}
	if err := c.warmDownloadStandby(raw); err != nil {
		t.Fatalf("warmDownloadStandby: %v", err)
	}
	if gotReq == nil {
		t.Fatal("warm probe never issued a request")
	}
	if gotReq.URL.Host != "dl.example.com" {
		t.Fatalf("warm probe host = %q, want dl.example.com", gotReq.URL.Host)
	}
	if got := gotReq.Header.Get("X-Download"); got != "1" {
		t.Fatalf("warm probe X-Download = %q, want 1", got)
	}
	if got := gotReq.Header.Get("X-Main"); got != "" {
		t.Fatalf("warm probe must not carry the main leg's headers, got X-Main = %q", got)
	}
}

// roundTripFunc adapts a function to http.RoundTripper for tests.
type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }
