// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim
// Design references Xray's XHTTP implementation (Apache-2.0).

package v2rayxhttp

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"strconv"
	"sync"
	"time"

	E "github.com/sagernet/sing/common/exceptions"
)

func formatSeq(seq int64) string {
	return strconv.FormatInt(seq, 10)
}

// checkResponse validates the HTTP status of an XHTTP session request. Bodies
// of failed responses are closed by the caller through the returned error
// path; successful bodies are owned by the returned conn.
func checkResponse(resp *http.Response) error {
	if resp.StatusCode == http.StatusOK || resp.StatusCode == http.StatusCreated {
		return nil
	}
	resp.Body.Close()
	return E.New("xhttp: unexpected response status: ", resp.Status)
}

// readyReader is an io.ReadCloser whose body arrives asynchronously. Read
// blocks until the HTTP response is ready (or fails). Close never blocks: if
// the response has not arrived yet it fails the reader so the dial goroutine
// unblocks. This keeps a CDN / middlebox that buffers response headers from
// stalling the dial goroutine.
type readyReader struct {
	once      sync.Once
	closeOnce sync.Once
	ch        chan struct{}
	rc        io.ReadCloser
	err       error
	closeErr  error
}

func newReadyReader() *readyReader {
	return &readyReader{ch: make(chan struct{})}
}

func (r *readyReader) set(rc io.ReadCloser) bool {
	set := false
	r.once.Do(func() {
		r.rc = rc
		set = true
		close(r.ch)
	})
	return set
}

func (r *readyReader) fail(err error) {
	r.once.Do(func() {
		r.err = err
		close(r.ch)
	})
}

func (r *readyReader) Read(p []byte) (int, error) {
	<-r.ch
	if r.err != nil {
		return 0, r.err
	}
	return r.rc.Read(p)
}

// Close releases the body if it has arrived, or fails the reader so a
// body that arrives later is rejected (set returns false and the
// background goroutine closes it). It is idempotent and race-safe
// against a concurrent set: if set wins the once while Close is in the
// not-ready branch, fail blocks until set completes and then no-ops, so
// Close re-checks and closes the body set just delivered instead of
// leaking it (audit 5).
func (r *readyReader) Close() error {
	r.closeOnce.Do(func() {
		select {
		case <-r.ch:
			if r.err == nil && r.rc != nil {
				r.closeErr = r.rc.Close()
			}
		default:
			r.fail(io.ErrClosedPipe)
			// fail either recorded the error (ch closed, err set:
			// a later set is rejected and its caller closes the
			// body) or blocked on the once until a concurrent set
			// delivered the body (ch closed, rc set: close it
			// here, nobody else owns it).
			select {
			case <-r.ch:
				if r.err == nil && r.rc != nil {
					r.closeErr = r.rc.Close()
				}
			default:
			}
		}
	})
	return r.closeErr
}

// openDownload opens the download (GET) stream and returns as soon as the
// underlying TCP/TLS connection is established, instead of waiting for the
// response headers. Xray's OpenStream releases the dial on httptrace
// GotConn for the same reason: a CDN / middlebox that buffers response
// headers must not stall the dial (part of the 11.4 s first-dial cold start
// seen on device). The response is delivered through a readyReader, so the
// first Read still blocks until the headers arrive; a non-200 response
// fails the reader then instead of hanging the dial. When DownloadSettings
// is present the download uses its own pool, path and headers; otherwise it
// shares the main client. stream-one already returns early through its own
// readyReader and is untouched.
//
// It also returns the pool entry the download uses, so the caller can bind
// the conn's onTransportError to exactly that entry (per-entry retirement:
// one dead H2 connection must not retire the whole pool). The entry is
// picked BEFORE the dial starts — GotConn fires during Do, before Do
// returns, so Do's return value would arrive too late.
//
// The download request runs on a context derived from the Client (core)
// context, NOT from the dial context (audit 5): a dial-context
// cancellation must not kill an established download stream, but core
// shutdown must. The returned cancel func ends the download context; the
// caller wires it into the conn's onClose so conn Close cancels it too.
// On error the cancel has already been called and nil is returned.
func (c *Client) openDownload(ctx context.Context, sessionID string) (io.ReadCloser, *poolEntry, context.CancelFunc, error) {
	pool := c.httpClient
	rawURL := c.sessionURL(sessionID, 0, false)
	baseHeaders := c.headers
	host := c.host
	if c.downloadPool != nil {
		pool = c.downloadPool
		downloadBasePath := c.downloadPath
		if downloadBasePath == "" {
			// DownloadSettings without a path: same path as the main
			// client (the configured XHTTP path, not the root).
			downloadBasePath = c.requestURL.Path
		}
		// A separate download server (G5) has its own base URL and
		// Host header; without one these are the main client's.
		rawURL = c.downloadSessionURL(downloadBasePath, sessionID, 0, false)
		if len(c.downloadHeaders) > 0 {
			baseHeaders = c.downloadHeaders
		}
		host = c.downloadHost
	}
	request, err := c.buildRequestWithMeta(http.MethodGet, rawURL, nil, true, baseHeaders, host, sessionID, "", false)
	if err != nil {
		return nil, nil, nil, err
	}
	rr := newReadyReader()
	connected := make(chan struct{})
	var connectedOnce sync.Once
	signalConnected := func() { connectedOnce.Do(func() { close(connected) }) }
	trace := &httptrace.ClientTrace{
		GotConn: func(httptrace.GotConnInfo) { signalConnected() },
	}
	// Derive the download GET from the Client (core) context, not the
	// dial context (audit 5): a dial-context cancellation must not kill
	// the in-flight download stream (the select below still returns
	// promptly on ctx.Done()), but core shutdown must end it — the old
	// context.WithoutCancel(ctx) detached it from both, so a download
	// stream outlived the core. The caller cancels downloadCancel from
	// the conn's onClose.
	downloadCtx, downloadCancel := context.WithCancel(c.ctx)
	request = request.WithContext(httptrace.WithClientTrace(downloadCtx, trace))
	// Pick the entry up front (see the comment above): the goroutine
	// runs doOn on it, and the entry is known before GotConn fires.
	entry, _ := pool.pickEntry()
	if entry == nil {
		downloadCancel()
		return nil, nil, nil, E.New("xhttp: transport pool closed or exhausted")
	}
	go func() {
		resp, err := pool.doOn(entry, request)
		if err != nil {
			rr.fail(E.Cause(err, "xhttp open download stream"))
			return
		}
		if err := checkResponse(resp); err != nil {
			rr.fail(err)
			return
		}
		if !rr.set(resp.Body) {
			// The reader was already failed (dial cancelled or conn
			// closed): release the response body so the connection is
			// not leaked.
			resp.Body.Close()
			return
		}
		// SSE: the download body is passed through raw, exactly like the mihomo
		// client, which does not parse data: frames. text/event-stream is
		// primarily a marker that keeps CDNs / middleboxes from buffering the
		// stream. Whether a given server actually wraps the payload in SSE
		// event lines must be confirmed against a real Xray / mihomo response
		// body; do not assume every body carries a data: prefix. See
		// XHTTP_PREVIEW_STATUS.md.
	}()
	select {
	case <-connected:
		return rr, entry, downloadCancel, nil
	case <-rr.ch:
		if rr.err != nil {
			downloadCancel()
			return nil, entry, nil, rr.err
		}
		return rr, entry, downloadCancel, nil
	case <-ctx.Done():
		// Dial cancelled before the download was handed to a conn:
		// reclaim the background stream instead of abandoning it
		// (audit 5). Cancelling downloadCtx aborts the in-flight
		// request; rr.Close covers the races around it — if the
		// body already arrived it is closed here, and if it arrives
		// later set() is rejected and the goroutine above closes
		// it. Without this the background success leaked resp.Body
		// with nobody left to close it.
		downloadCancel()
		_ = rr.Close()
		return nil, entry, nil, ctx.Err()
	}
}

// bufferedPipeCapacity bounds the upload buffer in dialStreamOne: large
// enough to decouple the VLESS write side from the HTTP/2 transport's
// consumption across a few round trips of a typical 64 KiB write, small
// enough to bound memory per connection.
const bufferedPipeCapacity = 256 * 1024

// bufferedPipe is a bounded, in-memory byte pipe between a single writer
// (the VLESS conn) and a single reader (the HTTP request body). Unlike
// io.Pipe, Write returns as soon as the bytes are buffered (up to
// capacity) instead of blocking until the reader consumes them, so the
// write side is not lock-stepped with the transport's pace.
//
// Xray's SplitHTTP client uses a buffered pipe for the same reason; the
// unbuffered io.Pipe used here before serialized every Write against the
// HTTP/2 transport and collapsed sustained throughput to ~27 kB/s on
// device (vs 2.37 MB/s for stock Xray on the same node, 2026-12-08).
// Write keeps io.Pipe's "all bytes or an error" contract: it blocks only
// while the buffer is full.
type bufferedPipe struct {
	mu       sync.Mutex
	notEmpty *sync.Cond
	notFull  *sync.Cond
	buf      bytes.Buffer
	closed   bool
	err      error
}

func newBufferedPipe() *bufferedPipe {
	p := &bufferedPipe{}
	p.notEmpty = sync.NewCond(&p.mu)
	p.notFull = sync.NewCond(&p.mu)
	return p
}

func (p *bufferedPipe) Write(b []byte) (int, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	written := 0
	for written < len(b) {
		if p.closed {
			return written, io.ErrClosedPipe
		}
		room := bufferedPipeCapacity - p.buf.Len()
		if room <= 0 {
			p.notFull.Wait()
			continue
		}
		n := len(b) - written
		if n > room {
			n = room
		}
		p.buf.Write(b[written : written+n])
		written += n
		p.notEmpty.Signal()
	}
	return written, nil
}

func (p *bufferedPipe) Read(b []byte) (int, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for p.buf.Len() == 0 {
		if p.closed {
			if p.err != nil {
				return 0, p.err
			}
			return 0, io.EOF
		}
		p.notEmpty.Wait()
	}
	n, _ := p.buf.Read(b)
	p.notFull.Signal()
	return n, nil
}

func (p *bufferedPipe) Close() error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if !p.closed {
		p.closed = true
		p.notEmpty.Broadcast()
		p.notFull.Broadcast()
	}
	return nil
}

// CloseWithError closes the pipe and reports err to a blocked reader,
// mirroring io.PipeWriter.CloseWithError. A blocked writer gets
// io.ErrClosedPipe.
func (p *bufferedPipe) CloseWithError(err error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if !p.closed {
		p.closed = true
		p.err = err
		p.notEmpty.Broadcast()
		p.notFull.Broadcast()
	}
}

// dialStreamOne opens a single bidirectional HTTP stream: the request body is
// the client upload pipe and the response body is the download stream. The
// response is established in the background behind a readyReader so the dial
// returns as soon as the upload transport is connected (httptrace GotConn),
// even if a middlebox buffers response headers. The dial WAITS for that
// signal (or an upload failure) instead of returning immediately: previously
// it returned (conn, nil) in ~10µs even with a dead pool, and the failure
// only surfaced as "connection download closed" on first Read — the
// misleading "dial finish err: nil" seen in device logs.
func (c *Client) dialStreamOne(ctx context.Context) (net.Conn, error) {
	// One pipe serves both ends: the request body reads from it and the
	// conn writes to it. The concrete type is kept (not converted to
	// io.Reader/io.WriteCloser) because the error paths below call
	// CloseWithError, which the interfaces do not carry.
	pipe := newBufferedPipe()
	uploadReader, uploadWriter := pipe, pipe
	rr := newReadyReader()
	reqCtx, reqCancel := context.WithCancel(c.ctx)
	conn := newXHTTPConn(c.serverAddr, rr, uploadWriter, func() {
		reqCancel()
	})
	// Body-read transport errors retire ONLY the entry this stream used:
	// the download stream runs on the main pool, and Do already returned,
	// so without this the pool never learns the connection died (see
	// conn.go). The entry is picked up front — GotConn fires during Do,
	// before Do returns, so the entry is not available at Do-return time.
	entry, _ := c.httpClient.pickEntry()
	if entry == nil {
		reqCancel()
		return nil, E.New("xhttp: transport pool closed or exhausted")
	}
	conn.onTransportError = func() { c.httpClient.markBrokenEntry(entry) }
	// connected fires when the upload transport is established (GotConn)
	// or the upload fails (rr.fail); the dial waits for it below.
	connected := make(chan struct{})
	var connectedOnce sync.Once
	signalConnected := func() { connectedOnce.Do(func() { close(connected) }) }
	trace := &httptrace.ClientTrace{
		GotConn: func(httptrace.GotConnInfo) { signalConnected() },
	}
	go func() {
		request, err := c.buildRequest(c.uplinkHTTPMethod(), c.sessionURL("", 0, false), uploadReader, false)
		if err != nil {
			rr.fail(err)
			uploadWriter.CloseWithError(err)
			signalConnected()
			return
		}
		request = request.WithContext(httptrace.WithClientTrace(reqCtx, trace))
		resp, err := c.httpClient.doOn(entry, request)
		if err != nil {
			rr.fail(err)
			uploadWriter.CloseWithError(err)
			signalConnected()
			return
		}
		if err := checkResponse(resp); err != nil {
			rr.fail(err)
			uploadWriter.CloseWithError(err)
			signalConnected()
			return
		}
		if !rr.set(resp.Body) {
			// The conn was already closed (fail won the race): release
			// the response body so the connection is not leaked.
			resp.Body.Close()
		}
	}()
	select {
	case <-connected:
		if rr.err != nil {
			reqCancel()
			return nil, rr.err
		}
		return conn, nil
	case <-ctx.Done():
		reqCancel()
		return nil, ctx.Err()
	}
}

// dialStreamUp keeps one long-lived upload request open and opens a separate
// download request for the response stream. An upload failure is propagated
// to the connection (conn.fail) instead of being swallowed, so the next Read
// / Write returns the real cause and the connection is torn down.
//
// The download side goes through openDownload, which uses the separate
// download pool / URL / Host when DownloadSettings is present (another
// server and its own TLS config included).
func (c *Client) dialStreamUp(ctx context.Context, sessionID string) (net.Conn, error) {
	download, entry, downloadCancel, err := c.openDownload(ctx, sessionID)
	if err != nil {
		return nil, err
	}
	uploadReader, uploadWriter := io.Pipe()
	reqCtx, reqCancel := context.WithCancel(c.ctx)
	conn := newXHTTPConn(c.serverAddr, download, uploadWriter, func() {
		reqCancel()
		// Conn Close also ends the download context (audit 5), so a
		// download whose headers have not arrived yet is aborted
		// instead of lingering until the pool header timeout.
		downloadCancel()
	})
	// The download side uses the download pool when present, else the
	// main pool (same selection as openDownload). Retire only the entry
	// the download actually used.
	downloadPool := c.httpClient
	if c.downloadPool != nil {
		downloadPool = c.downloadPool
	}
	conn.onTransportError = func() { downloadPool.markBrokenEntry(entry) }
	go func() {
		request, err := c.buildRequestWithMeta(c.uplinkHTTPMethod(), c.sessionURL(sessionID, 0, false), uploadReader, false, c.headers, c.host, sessionID, "", false)
		if err != nil {
			uploadReader.CloseWithError(err)
			conn.fail(err)
			return
		}
		request = request.WithContext(reqCtx)
		resp, _, err := c.httpClient.Do(request)
		if err != nil {
			uploadReader.CloseWithError(err)
			conn.fail(err)
			return
		}
		defer resp.Body.Close()
		// The upload response body is normally empty; it is closed when
		// the request context ends (conn close) so the connection is
		// released back to the transport pool.
		<-reqCtx.Done()
	}()
	return conn, nil
}

// dialDownloadWithUpload opens the download stream first (packet-up mode).
// The upload side is a packetWriter that buffers writes and emits ordered
// POST packets.
func (c *Client) dialDownloadWithUpload(ctx context.Context, sessionID string) (net.Conn, error) {
	download, entry, downloadCancel, err := c.openDownload(ctx, sessionID)
	if err != nil {
		return nil, err
	}
	// Retire only the entry the download actually used (same pool
	// selection as openDownload: the download pool when present, else
	// the main pool).
	downloadPool := c.httpClient
	if c.downloadPool != nil {
		downloadPool = c.downloadPool
	}
	onTransportError := func() { downloadPool.markBrokenEntry(entry) }
	maxPost := int(c.options.SCMaxEachPostBytes)
	interval := time.Duration(c.options.SCMinPostsIntervalMs) * time.Millisecond
	buffered := int(c.options.SCMaxBufferedPosts)
	// Bind this dial's session id into the sender; passing c.postPacket
	// directly would lose the id (it is no longer a Client field).
	sender := func(pctx context.Context, seq int64, payload []byte) error {
		return c.postPacket(pctx, sessionID, seq, payload)
	}
	writer := newPacketWriter(sender, c.ctx, maxPost, interval, buffered)
	conn := newXHTTPConn(c.serverAddr, download, writer, func() {
		// Graceful flush of any buffered remainder; the packet writer
		// bounds each POST attempt, so this cannot hang indefinitely.
		_ = writer.Close()
		// Conn Close also ends the download context (audit 5).
		downloadCancel()
	})
	// An upload (packet) failure must tear the conn down so the read
	// side unblocks with the real cause instead of hanging on the
	// download stream forever (audit 6, parity with stream-up's
	// conn.fail above). setOnFail also fires if the writer already
	// failed before this wiring.
	writer.setOnFail(conn.fail)
	conn.onTransportError = onTransportError
	return conn, nil
}

