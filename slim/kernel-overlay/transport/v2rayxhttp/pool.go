// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim
// Design references Xray's XHTTP implementation (Apache-2.0).

package v2rayxhttp

import (
	"context"
	"io"
	"net/http"
	"sync"
	"time"

	"github.com/sagernet/sing-box/log"
	E "github.com/sagernet/sing/common/exceptions"
)

// XMUX-lite: a tiny pool of HTTP transports per outbound Client, mirroring
// Xray's XmuxManager at a fraction of the complexity. Xray caches one
// XmuxManager per (target, config) and rotates a few H2 connections with
// reuse limits and TTL, retiring a client whose transport fails so the next
// dial gets a fresh one. MuBox previously built exactly one http.Client per
// outbound and reused it forever, so a transport broken by a network switch
// was retried until the ReadIdleTimeout finally surfaced the error — and
// every dial paid a fresh TLS handshake once the single connection went
// stale (part of the 11.4 s first-dial cold start seen on device).
//
// The pool keeps at most poolMaxEntries transports. Entries are shared
// concurrently (http.Client is safe for concurrent use); an entry is retired
// when a request through it fails for a transport reason, when it gets too
// old, or when it has sat idle too long. A retired entry is never handed
// out again. This is deliberately simpler than Xray's XMUX: no per-request
// reuse counters, no H3, no hKeepAlivePeriod tuning — the age/idle limits
// below are the only rotation rules.

const (
	// poolMaxEntries caps the transports held per Client. It is 1,
	// mirroring Xray's single warm connection per (target, config):
	// with 3 entries DNS dials round-robined across transports and a
	// cold Reality+TLS handshake on home WiFi cost ~2.5-6 s each,
	// blowing the 5 s DNS deadline (verified on device 2026-12-09).
	poolMaxEntries = 1
	// poolMaxAge retires a transport after 30 minutes (Xray's
	// hMaxReusableSecs default window is 1800-3000 s).
	poolMaxAge = 30 * time.Minute
	// poolMaxIdle drops a transport that has not served a request for
	// 5 minutes, so a stale post-switch connection is not reused.
	poolMaxIdle = 5 * time.Minute
	// poolHeaderTimeout bounds the response-header wait in Do. A dead H2
	// connection (WiFi NAT silently dropping the mapping, no RST) leaves
	// new requests hanging 8.5-10 s before the TCP timeout or the DNS
	// 10 s deadline fires (verified on device 2026-12-09: pool Do p90
	// 8.70 s, DNS failures 9-23 per 2 min). 5 s leaves ~2x headroom over
	// a normal cold Reality+TLS handshake (1.8-2.5 s) and leaves room
	// for one dial retry inside the DNS deadline. The timeout only
	// bounds the header wait: once Do returns, it is disarmed and the
	// established body stream is unaffected.
	poolHeaderTimeout = 5 * time.Second
	// standbyReverifyInterval re-probes the standby connection. 30 s is
	// under the H2 ReadIdleTimeout (45 s), so the standby never dies of
	// ping timeout, and the probe keeps the NAT mapping fresh.
	standbyReverifyInterval = 30 * time.Second
)

type poolEntry struct {
	// id identifies the entry across replacements, so dial logging can
	// tell a fresh transport from a reused one.
	id       int
	client   *http.Client
	broken   bool
	created  time.Time
	lastUsed time.Time
}

type transportPool struct {
	mu           sync.Mutex
	entries      []*poolEntry
	next         int
	nextID       int
	newTransport func() http.RoundTripper
	closed       bool
	// standby is one pre-warmed spare transport (G1 "main + standby"
	// failover). The main connection is still entries[0]
	// (poolMaxEntries = 1, unchanged); the standby is a second,
	// independent H2 connection on its own local port / NAT mapping, so
	// a mass-death that kills the main connection does not kill the
	// standby with it: one mass-death is one H2 connection dying (one
	// 5-tuple, one NAT mapping), and the standby is a different one.
	// It is kept alive by the H2 ping (ReadIdleTimeout 45 s) plus a
	// warm re-probe every standbyReverifyInterval.
	standby *poolEntry
	// standbyWarming guards warmStandby so at most one warm is in
	// flight; a failed warm is retried on the next pick.
	standbyWarming bool
	// warm establishes a connection on a raw client (a light probe
	// request); nil means no standby is wanted (download pool).
	warm func(*http.Client) error
	// stopCh / stopOnce stop the standby reverify goroutine on Close.
	// Close is rarely called, but the stop must be correct so no
	// goroutine outlives the pool.
	stopCh   chan struct{}
	stopOnce sync.Once
}

func newTransportPool(newTransport func() http.RoundTripper, warm func(*http.Client) error) *transportPool {
	p := &transportPool{newTransport: newTransport, warm: warm, stopCh: make(chan struct{})}
	// Build the (single) entry up front: the transport is a cheap
	// struct until first use (dialing is lazy). With one entry every
	// dial reuses the same warm connection, exactly like Xray.
	now := time.Now()
	for i := 0; i < poolMaxEntries; i++ {
		p.entries = append(p.entries, &poolEntry{id: p.nextID, client: &http.Client{Transport: newTransport()}, created: now, lastUsed: now})
		p.nextID++
	}
	if warm != nil {
		go p.warmStandby()
	}
	return p
}

// closeIdle releases the idle connections of one entry's transport.
// Safe for in-flight requests: CloseIdleConnections only releases
// connections with no active request.
func closeIdleEntry(e *poolEntry) {
	if c, ok := e.client.Transport.(interface{ CloseIdleConnections() }); ok {
		c.CloseIdleConnections()
	}
}

// warmStandby builds one standby entry and warms it in the background.
// One-shot: on success the entry becomes p.standby and a reverify
// goroutine keeps it; on failure it is dropped and the next pick
// retries. Never holds p.mu while warming (network I/O).
func (p *transportPool) warmStandby() {
	p.mu.Lock()
	if p.closed || p.warm == nil || p.standby != nil || p.standbyWarming {
		p.mu.Unlock()
		return
	}
	p.standbyWarming = true
	id := p.nextID
	p.nextID++
	p.mu.Unlock()

	entry := &poolEntry{id: id, client: &http.Client{Transport: p.newTransport()}, created: time.Now(), lastUsed: time.Now()}
	err := p.warm(entry.client)

	p.mu.Lock()
	p.standbyWarming = false
	if err != nil || p.closed {
		p.mu.Unlock()
		closeIdleEntry(entry)
		if err != nil {
			log.DebugContext(context.Background(), "xhttp: pool standby warm failed, entry: ", entry.id, ", err: ", err)
		}
		return
	}
	p.standby = entry
	p.mu.Unlock()
	log.DebugContext(context.Background(), "xhttp: pool standby ready, entry: ", entry.id)
	go p.reverifyStandby(entry)
}

// reverifyStandby re-probes the standby every standbyReverifyInterval:
// success keeps it (and refreshes lastUsed), failure drops it and starts
// a fresh warm. It exits when the standby is promoted or replaced, when
// the pool is closed, or when the warm function itself is gone. A warm
// that fails because the Client context was cancelled also ends the
// goroutine, so a cancelled Client never leaves a ticking reverify
// behind — at most one more interval elapses after cancellation.
func (p *transportPool) reverifyStandby(entry *poolEntry) {
	ticker := time.NewTicker(standbyReverifyInterval)
	defer ticker.Stop()
	for {
		select {
		case <-p.stopCh:
			return
		case <-ticker.C:
		}
		if p.warm == nil {
			return
		}
		err := p.warm(entry.client)
		p.mu.Lock()
		if p.standby != entry {
			// Promoted or replaced meanwhile; this goroutine is done.
			p.mu.Unlock()
			return
		}
		if err != nil || time.Since(entry.created) > poolMaxAge {
			p.standby = nil
			p.mu.Unlock()
			closeIdleEntry(entry)
			log.DebugContext(context.Background(), "xhttp: pool standby dropped, entry: ", entry.id, ", err: ", err)
			go p.warmStandby()
			return
		}
		entry.lastUsed = time.Now()
		p.mu.Unlock()
	}
}

// pruneLocked drops broken, expired and long-idle entries. The caller must
// hold p.mu. Closing idle connections of a dropped transport is safe for
// in-flight requests: CloseIdleConnections only releases connections with
// no active request.
func (p *transportPool) pruneLocked(now time.Time) {
	kept := make([]*poolEntry, 0, len(p.entries))
	for _, e := range p.entries {
		if e.broken || now.Sub(e.created) > poolMaxAge || now.Sub(e.lastUsed) > poolMaxIdle {
			if c, ok := e.client.Transport.(interface{ CloseIdleConnections() }); ok {
				c.CloseIdleConnections()
			}
			continue
		}
		kept = append(kept, e)
	}
	p.entries = kept
}

// pickLocked returns a healthy entry, creating one when the pool has room.
// The caller must hold p.mu. The second return value reports whether the
// entry was freshly created (vs reused). With a single entry this always
// returns the same warm transport until it is retired; if pruning emptied
// the pool a fresh entry is built on demand.
//
// G1 failover: when pruning emptied the pool (the main connection died)
// a healthy standby is promoted to entries[0] instead of building a cold
// transport, and a new standby is warmed in the background. A promoted
// entry reports fresh=false — its connection is already established, which
// is exactly why the next dial is fast. Spawning warmStandby under p.mu
// is safe: it blocks on p.mu until pickLocked returns, and it never runs
// network I/O while holding the mutex.
func (p *transportPool) pickLocked() (*poolEntry, bool) {
	if p.closed {
		return nil, false
	}
	now := time.Now()
	p.pruneLocked(now)
	if len(p.entries) == 0 {
		// Standby health is guarded by the reverify probe (every 30 s)
		// plus the 5 s header timeout on first use; there is no broken
		// flag to check here — a standby whose probe failed is dropped
		// by reverifyStandby before the next pick. Age is the only
		// promotion gate.
		if p.standby != nil && now.Sub(p.standby.created) <= poolMaxAge {
			e := p.standby
			p.standby = nil
			p.entries = append(p.entries, e)
			log.DebugContext(context.Background(), "xhttp: pool standby promoted, entry: ", e.id)
			go p.warmStandby()
			return e, false
		}
		if p.standby != nil {
			// Expired standby: drop it, a fresh one is warmed for
			// the new main entry below.
			closeIdleEntry(p.standby)
			p.standby = nil
		}
		e := &poolEntry{id: p.nextID, client: &http.Client{Transport: p.newTransport()}, created: now, lastUsed: now}
		p.nextID++
		p.entries = append(p.entries, e)
		if p.warm != nil && !p.standbyWarming {
			go p.warmStandby()
		}
		return e, true
	}
	if p.warm != nil && p.standby == nil && !p.standbyWarming {
		// No standby (e.g. the last warm failed): retry on this pick.
		go p.warmStandby()
	}
	e := p.entries[p.next%len(p.entries)]
	p.next++
	return e, false
}

// markBrokenLocked retires an entry so it is never handed out again. The
// caller must hold p.mu.
func (p *transportPool) markBrokenLocked(entry *poolEntry) {
	entry.broken = true
}

// markBroken retires every current entry, so the next dial builds a fresh
// transport. Used by the body-read error callback (conn.go): when a
// download stream dies on a transport error, the pool learns about it
// immediately instead of handing the dead entry to the next dial.
// The standby is deliberately NOT retired here: it is a different H2
// connection (different local port / NAT mapping), and the point of the
// standby is to survive exactly this death. If the standby is dead too,
// its reverify probe (or the header timeout on first use) catches it.
func (p *transportPool) markBroken() {
	p.mu.Lock()
	for _, e := range p.entries {
		e.broken = true
	}
	p.mu.Unlock()
}

// cancelOnCloseBody cancels the Do request context when the response body
// is closed, so the header-timeout context created in Do does not leak
// past the stream's lifetime.
type cancelOnCloseBody struct {
	io.ReadCloser
	cancel context.CancelFunc
}

func (b *cancelOnCloseBody) Close() error {
	b.cancel()
	return b.ReadCloser.Close()
}

// Do sends the request through a pooled transport. A transport error retires
// that entry (a broken transport is never retried); the next dial then
// builds or picks a fresh one. Errors caused by our own context
// (cancellation, deadline) do not retire the transport: a slow server must
// not burn the pool. Each call is logged (entry id, fresh vs reused,
// duration; a retired entry logs its error) so slow dials can be traced
// to cold handshakes.
//
// The response-header wait is bounded by poolHeaderTimeout (5 s): Do runs
// in a goroutine and a timer aborts a hung header wait, retiring the
// entry. Once Do returns headers, the timeout is disarmed — the body
// stream is wrapped so closing it cancels the timeout context, and the
// timeout never fires against an established stream.
func (p *transportPool) Do(req *http.Request) (*http.Response, error) {
	p.mu.Lock()
	entry, fresh := p.pickLocked()
	p.mu.Unlock()
	if entry == nil {
		return nil, E.New("xhttp: transport pool closed or exhausted")
	}
	start := time.Now()
	log.DebugContext(req.Context(), "xhttp: pool Do start, entry: ", entry.id, ", fresh: ", fresh)
	doCtx, cancel := context.WithCancel(req.Context())
	type doResult struct {
		resp *http.Response
		err  error
	}
	done := make(chan doResult, 1)
	go func() {
		resp, err := entry.client.Do(req.WithContext(doCtx))
		done <- doResult{resp, err}
	}()
	var result doResult
	select {
	case result = <-done:
		// Headers arrived (or Do failed fast). The timeout is disarmed
		// by wrapping the body: closing it cancels doCtx. doCtx is a
		// child of req.Context() and is also cancelled when the caller
		// cancels, so nothing leaks past the request's lifetime.
	case <-time.After(poolHeaderTimeout):
		// Header timeout: abort the hung Do and retire the entry.
		cancel()
		result = <-done
		if result.err == nil {
			result.resp.Body.Close()
			result.err = E.New("xhttp: pool header timeout")
		}
		duration := time.Since(start)
		if req.Context().Err() == nil {
			p.mu.Lock()
			p.markBrokenLocked(entry)
			p.mu.Unlock()
			log.DebugContext(req.Context(), "xhttp: pool entry broken (header timeout), entry: ", entry.id, ", duration: ", duration)
		}
		return nil, result.err
	}
	duration := time.Since(start)
	if result.err != nil {
		cancel() // Do failed; no body to protect.
		if req.Context().Err() == nil {
			p.mu.Lock()
			p.markBrokenLocked(entry)
			p.mu.Unlock()
			log.DebugContext(req.Context(), "xhttp: pool entry broken, entry: ", entry.id, ", duration: ", duration, ", err: ", result.err)
		}
		return nil, result.err
	}
	p.mu.Lock()
	entry.lastUsed = time.Now()
	p.mu.Unlock()
	log.DebugContext(req.Context(), "xhttp: pool Do finish, entry: ", entry.id, ", duration: ", duration)
	result.resp.Body = &cancelOnCloseBody{ReadCloser: result.resp.Body, cancel: cancel}
	return result.resp, nil
}

// CloseIdleConnections releases idle connections on every pooled transport,
// including the standby.
func (p *transportPool) CloseIdleConnections() {
	p.mu.Lock()
	entries := append([]*poolEntry(nil), p.entries...)
	if p.standby != nil {
		entries = append(entries, p.standby)
	}
	p.mu.Unlock()
	for _, e := range entries {
		closeIdleEntry(e)
	}
}

// Close marks the pool closed and releases all pooled transports. It also
// stops the standby reverify goroutine (stopOnce: Close is safe to call
// more than once). Note Client.Close() deliberately does NOT call this:
// sing-box calls transport Close() on every network switch and keeps
// dialing on the same Client afterwards (see Client.Close).
func (p *transportPool) Close() {
	p.stopOnce.Do(func() { close(p.stopCh) })
	p.mu.Lock()
	p.closed = true
	entries := p.entries
	p.entries = nil
	standby := p.standby
	p.standby = nil
	p.mu.Unlock()
	for _, e := range entries {
		closeIdleEntry(e)
	}
	if standby != nil {
		closeIdleEntry(standby)
	}
}
