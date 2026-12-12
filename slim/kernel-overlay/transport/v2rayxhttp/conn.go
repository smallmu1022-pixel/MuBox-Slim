// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim
// Design references Xray's XHTTP implementation (Apache-2.0).

package v2rayxhttp

import (
	"context"
	"errors"
	"io"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

// xhttpConn adapts the XHTTP download stream (read side) and upload pipe
// (write side) to the net.Conn interface expected by the VLESS / Trojan
// outbound dialers.
//
// Deadlines are enforced with real timers, following the mihomo approach:
// SetDeadline / SetReadDeadline / SetWriteDeadline start or refresh a timer
// and a zero time cancels it. When a timer fires the connection is closed,
// which unblocks any Read / Write stuck on the download body or the upload
// pipe. Upload / download failures are recorded through fail() so the next
// Read / Write returns the real cause instead of a bare EOF.
type xhttpConn struct {
	remoteAddr net.Addr
	localAddr  net.Addr
	download   io.ReadCloser
	upload     io.WriteCloser

	mu        sync.Mutex
	readTimer *time.Timer
	writeTimer *time.Timer
	err       error

	closeOnce sync.Once
	closed    atomic.Bool
	onClose   func()
	// onTransportError is called at most once per connection, on the
	// first transport error on the download side (not EOF, not a
	// deadline, not after Close). The dialer sets it to retire the
	// pool entry the stream used, so a dead H2 connection is not handed
	// out to the next dial. Without it the pool never learns a connection
	// died in the body phase: Do already returned, so no Do error ever
	// marks the entry broken (verified on device 2026-12-09: 0 pool entry
	// broken vs 54 response body closed in 2 min).
	onTransportError   func()
	transportErrorOnce sync.Once
}

func newXHTTPConn(remoteAddr M.Socksaddr, download io.ReadCloser, upload io.WriteCloser, onClose func()) *xhttpConn {
	return &xhttpConn{
		remoteAddr: remoteAddr,
		localAddr:  M.Socksaddr{},
		download:   download,
		upload:     upload,
		onClose:    onClose,
	}
}

func (c *xhttpConn) loadErr() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.err
}

// fail records the first error and closes the connection. It is used when
// either side (upload POST, download stream, deadline) fails so the peer
// side unblocks with the real cause.
func (c *xhttpConn) fail(err error) {
	if err == nil {
		return
	}
	c.mu.Lock()
	if c.err == nil {
		c.err = err
	}
	c.mu.Unlock()
	c.Close()
}

func (c *xhttpConn) Read(p []byte) (int, error) {
	if c.download == nil {
		return 0, io.EOF
	}
	n, err := c.download.Read(p)
	if err != nil {
		if stored := c.loadErr(); stored != nil {
			return n, stored
		}
		// A transport error on the download side (e.g. "http2: response
		// body closed" after the H2 connection died) retires the pool
		// entry the stream used. EOF is a clean end and a deadline is
		// caller-initiated, so neither reports. A Read that fails only
		// because Close() tore the download down is a normal teardown,
		// not a dead transport: skip the callback when closed, or the
		// pool entry would be retired on every clean session end and
		// the next dial would pay a cold handshake. At most one report
		// per connection: without the Once, a stale conn that keeps
		// failing Reads after a new entry was built would retire the
		// new entry too.
		if isTransportReadError(err) && c.onTransportError != nil && !c.closed.Load() {
			c.transportErrorOnce.Do(c.onTransportError)
		}
	}
	return n, err
}

// isTransportReadError reports whether a download Read error is
// evidence the H2 transport died (and its pool entry should retire).
// Caller-side endings are not: clean EOF, deadline, context
// cancellation and closed-pipe/closed-conn errors happen on healthy
// transports too, and retiring on them burns warm entries for
// nothing (audit P3-23).
func isTransportReadError(err error) bool {
	if err == nil || err == io.EOF {
		return false
	}
	if errors.Is(err, os.ErrDeadlineExceeded) ||
		errors.Is(err, context.Canceled) ||
		errors.Is(err, context.DeadlineExceeded) ||
		errors.Is(err, net.ErrClosed) ||
		errors.Is(err, io.ErrClosedPipe) {
		return false
	}
	return true
}

func (c *xhttpConn) Write(p []byte) (int, error) {
	if c.closed.Load() {
		if stored := c.loadErr(); stored != nil {
			return 0, stored
		}
		return 0, net.ErrClosed
	}
	if c.upload == nil {
		return 0, net.ErrClosed
	}
	n, err := c.upload.Write(p)
	if err != nil {
		if stored := c.loadErr(); stored != nil {
			return n, stored
		}
	}
	return n, err
}

func (c *xhttpConn) Close() error {
	c.closeOnce.Do(func() {
		c.closed.Store(true)
		c.mu.Lock()
		if c.readTimer != nil {
			c.readTimer.Stop()
			c.readTimer = nil
		}
		if c.writeTimer != nil {
			c.writeTimer.Stop()
			c.writeTimer = nil
		}
		c.mu.Unlock()
		if c.download != nil {
			c.download.Close()
		}
		if c.upload != nil {
			_ = c.upload.Close()
		}
		if c.onClose != nil {
			c.onClose()
		}
	})
	return nil
}

func (c *xhttpConn) LocalAddr() net.Addr {
	return c.localAddr
}

func (c *xhttpConn) RemoteAddr() net.Addr {
	return c.remoteAddr
}

// deadlineExpired records a timeout and closes the connection, unblocking
// any Read / Write in progress.
func (c *xhttpConn) deadlineExpired() {
	c.mu.Lock()
	if c.err == nil {
		c.err = os.ErrDeadlineExceeded
	}
	c.mu.Unlock()
	c.Close()
}

// setReadDeadlineLocked (re)starts the read timer. A zero time cancels it.
// The caller must hold c.mu.
func (c *xhttpConn) setReadDeadlineLocked(t time.Time) {
	if c.readTimer != nil {
		c.readTimer.Stop()
		c.readTimer = nil
	}
	if t.IsZero() {
		return
	}
	d := time.Until(t)
	if d <= 0 {
		// Already expired: close asynchronously so we do not deadlock on
		// the mutex held by the caller.
		go c.deadlineExpired()
		return
	}
	c.readTimer = time.AfterFunc(d, c.deadlineExpired)
}

// setWriteDeadlineLocked (re)starts the write timer. A zero time cancels it.
// The caller must hold c.mu.
func (c *xhttpConn) setWriteDeadlineLocked(t time.Time) {
	if c.writeTimer != nil {
		c.writeTimer.Stop()
		c.writeTimer = nil
	}
	if t.IsZero() {
		return
	}
	d := time.Until(t)
	if d <= 0 {
		go c.deadlineExpired()
		return
	}
	c.writeTimer = time.AfterFunc(d, c.deadlineExpired)
}

func (c *xhttpConn) SetDeadline(t time.Time) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.setReadDeadlineLocked(t)
	c.setWriteDeadlineLocked(t)
	return nil
}

func (c *xhttpConn) SetReadDeadline(t time.Time) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.setReadDeadlineLocked(t)
	return nil
}

func (c *xhttpConn) SetWriteDeadline(t time.Time) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.setWriteDeadlineLocked(t)
	return nil
}
