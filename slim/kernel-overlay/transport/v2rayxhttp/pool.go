package v2rayxhttp

import (
	"net/http"
	"sync"
	"time"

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
	// poolMaxEntries caps the transports held per Client (Xray's xmux
	// defaults to a similar small pool).
	poolMaxEntries = 3
	// poolMaxAge retires a transport after 30 minutes (Xray's
	// hMaxReusableSecs default window is 1800-3000 s).
	poolMaxAge = 30 * time.Minute
	// poolMaxIdle drops a transport that has not served a request for
	// 5 minutes, so a stale post-switch connection is not reused.
	poolMaxIdle = 5 * time.Minute
)

type poolEntry struct {
	client   *http.Client
	broken   bool
	created  time.Time
	lastUsed time.Time
}

type transportPool struct {
	mu           sync.Mutex
	entries      []*poolEntry
	next         int
	newTransport func() http.RoundTripper
	closed       bool
}

func newTransportPool(newTransport func() http.RoundTripper) *transportPool {
	p := &transportPool{newTransport: newTransport}
	// Build the full set of spares up front: the transports are cheap
	// structs until first use (dialing is lazy), and having warm spares
	// means a dial after a failure does not pay a rebuild.
	now := time.Now()
	for i := 0; i < poolMaxEntries; i++ {
		p.entries = append(p.entries, &poolEntry{client: &http.Client{Transport: newTransport()}, created: now, lastUsed: now})
	}
	return p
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
// The caller must hold p.mu. Entries are handed out round-robin so every
// transport stays warm and a single broken one only fails its share of
// dials before it is retired; if pruning emptied the pool a fresh entry is
// built on demand.
func (p *transportPool) pickLocked() *poolEntry {
	if p.closed {
		return nil
	}
	now := time.Now()
	p.pruneLocked(now)
	if len(p.entries) == 0 {
		e := &poolEntry{client: &http.Client{Transport: p.newTransport()}, created: now, lastUsed: now}
		p.entries = append(p.entries, e)
		return e
	}
	e := p.entries[p.next%len(p.entries)]
	p.next++
	return e
}

// markBrokenLocked retires an entry so it is never handed out again. The
// caller must hold p.mu.
func (p *transportPool) markBrokenLocked(entry *poolEntry) {
	entry.broken = true
}

// Do sends the request through a pooled transport. A transport error retires
// that entry (a broken transport is never retried); the next dial then
// builds or picks a fresh one. Errors caused by our own context
// (cancellation, deadline) do not retire the transport: a slow server must
// not burn the pool.
func (p *transportPool) Do(req *http.Request) (*http.Response, error) {
	p.mu.Lock()
	entry := p.pickLocked()
	p.mu.Unlock()
	if entry == nil {
		return nil, E.New("xhttp: transport pool closed or exhausted")
	}
	resp, err := entry.client.Do(req)
	if err != nil {
		if req.Context().Err() == nil {
			p.mu.Lock()
			p.markBrokenLocked(entry)
			p.mu.Unlock()
		}
		return nil, err
	}
	p.mu.Lock()
	entry.lastUsed = time.Now()
	p.mu.Unlock()
	return resp, nil
}

// CloseIdleConnections releases idle connections on every pooled transport.
func (p *transportPool) CloseIdleConnections() {
	p.mu.Lock()
	entries := append([]*poolEntry(nil), p.entries...)
	p.mu.Unlock()
	for _, e := range entries {
		if c, ok := e.client.Transport.(interface{ CloseIdleConnections() }); ok {
			c.CloseIdleConnections()
		}
	}
}

// Close marks the pool closed and releases all pooled transports.
func (p *transportPool) Close() {
	p.mu.Lock()
	p.closed = true
	entries := p.entries
	p.entries = nil
	p.mu.Unlock()
	for _, e := range entries {
		if c, ok := e.client.Transport.(interface{ CloseIdleConnections() }); ok {
			c.CloseIdleConnections()
		}
	}
}
