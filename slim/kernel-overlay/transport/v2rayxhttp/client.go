// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim
// Design references Xray's XHTTP implementation (Apache-2.0).

// Package v2rayxhttp implements the MuBox slim XHTTP / SplitHTTP client
// transport.
//
// Scope: Android outbound client only. The package satisfies
// adapter.V2RayClientTransport so VLESS / Trojan outbounds can dial an XHTTP
// session through the existing v2ray transport registry. No server listener is
// implemented here; the server side returns a clear unsupported error from
// transport/v2ray/transport.go.
//
// Protocol parity status: the session URL layout, session id, upload modes and
// header flags follow the Xray SplitHTTP / XHTTP conventions. Wire-level
// compatibility against a real Xray / Mihomo XHTTP server still has to be
// verified on a CI-built AAR and a live server; see XHTTP_PREVIEW_STATUS.md.
//
// Reality detection: EffectiveMode needs to know whether the outbound TLS is
// REALITY. That is read from the tls.Config passed to NewClient by a type
// assertion to *tls.RealityClientConfig (exported in sing-box common/tls,
// built with the with_utls tag that CI always enables). No extra option field
// is needed for it. A kTLS-wrapped Reality config is not unwrapped here; the
// App never enables kernel_tx / kernel_rx, so it cannot occur in MuBox.
package v2rayxhttp

import (
	"bytes"
	"context"
	"crypto/rand"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gofrs/uuid/v5"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/badhttp"
	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	"golang.org/x/net/http2"
)

var _ adapter.V2RayClientTransport = (*Client)(nil)

// XHTTP session modes supported by this client.
const (
	ModePacketUp   = "packet-up"
	ModeStreamUp   = "stream-up"
	ModeStreamOne  = "stream-one"
	ModeStreamDown = "stream-down"
)

// paddingAlphabet is the character set used for the x_padding value.
const paddingAlphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

// defaultPaddingRange is the Xray default for x_padding_bytes ("100-1000").
// Padding is applied to client requests unless the range parses to zero.
const defaultPaddingRange = "100-1000"

// defaultStreamUpServerSecs is the Xray default for sc_stream_up_server_secs
// ("20-80"). It is a server-only setting (the Xray server sends the
// keepalive padding); the client only validates the range.
const defaultStreamUpServerSecs = "20-80"

// intRange is a parsed "min-max" range string such as "100-200". A single
// value ("200") means exactly that value.
type intRange struct {
	min, max int
}

// parseIntRange parses "min-max" or a single value. An empty string returns
// the fallback range parsed from fallback. It mirrors mihomo's ParseRange.
func parseIntRange(s, fallback string) (intRange, error) {
	if strings.TrimSpace(s) == "" {
		s = fallback
	}
	parts := strings.Split(strings.TrimSpace(s), "-")
	if len(parts) == 1 {
		v, err := strconv.Atoi(strings.TrimSpace(parts[0]))
		if err != nil {
			return intRange{}, err
		}
		return intRange{v, v}, nil
	}
	if len(parts) != 2 {
		return intRange{}, E.New("invalid range: " + s)
	}
	minVal, err := strconv.Atoi(strings.TrimSpace(parts[0]))
	if err != nil {
		return intRange{}, err
	}
	maxVal, err := strconv.Atoi(strings.TrimSpace(parts[1]))
	if err != nil {
		return intRange{}, err
	}
	if minVal < 0 || maxVal < minVal {
		return intRange{}, E.New("invalid range: " + s)
	}
	return intRange{minVal, maxVal}, nil
}

// random picks a value in [min, max]. A zero range returns 0.
func (r intRange) random() int {
	if r.max <= r.min {
		return r.min
	}
	n, err := rand.Int(rand.Reader, big.NewInt(int64(r.max-r.min+1)))
	if err != nil {
		return r.min
	}
	return r.min + int(n.Int64())
}

type Client struct {
	// ctx is the outbound's context, used directly with no child
	// context: Client.Close() must never cancel it (see Close).
	ctx        context.Context
	dialer     N.Dialer
	serverAddr M.Socksaddr
	requestURL url.URL
	host       string
	headers    http.Header
	mode       string
	options    option.V2RayXHTTPOptions
	padding    intRange
	// httpClient is the pooled upload/main transport (XMUX-lite, pool.go):
	// a single transport, retired on failure, so a transport broken by a
	// network switch is never retried and the next dial gets a fresh one.
	// One entry only, mirroring Xray's single warm connection: with 3
	// entries DNS dials round-robined onto cold transports and paid a
	// ~2.5-6 s Reality+TLS handshake each, blowing the 5 s DNS deadline
	// on home WiFi (verified on device 2026-12-09).
	httpClient *transportPool
	// downloadPool / downloadPath / downloadHeaders serve the stream-up
	// download side when DownloadSettings is present; nil/empty means the
	// download shares the main client, path and headers.
	downloadPool    *transportPool
	downloadPath    string
	downloadHeaders http.Header
	// streamUpServerSecs is the server-side stream-up keepalive interval
	// range (Xray default "20-80"); recorded for parity, the server
	// performs the keepalive.
	streamUpServerSecs intRange
	// browserUA / browserUACH are the per-Client browser identity
	// (dynamic Chrome version + GREASE, browser.go), computed once.
	browserOnce sync.Once
	browserUA   string
	browserUACH string
}

// isRealityConfig reports whether the TLS config is a REALITY client
// config. It is implemented in reality.go (with_utls builds) and
// reality_no_utls.go (builds without uTLS) so this package compiles under
// either tag set.

// effectiveMode resolves the wire mode following mihomo's EffectiveMode:
// an explicit mode (anything but "" / "auto") wins; otherwise REALITY with
// a download-settings block means stream-up, REALITY without one means
// stream-one, and anything else means packet-up. DownloadSettings is now a
// real option field, so auto + REALITY + download-settings can reach
// stream-up without an explicit mode.
func effectiveMode(mode string, hasReality, hasDownloadConfig bool) string {
	mode = strings.TrimSpace(mode)
	if mode != "" && mode != "auto" {
		return mode
	}
	if hasReality {
		if hasDownloadConfig {
			return ModeStreamUp
		}
		return ModeStreamOne
	}
	return ModePacketUp
}

// hasH2 reports whether the negotiated ALPN list includes HTTP/2.
func hasH2(nextProtos []string) bool {
	for _, proto := range nextProtos {
		if proto == http2.NextProtoTLS {
			return true
		}
	}
	return false
}

func NewClient(ctx context.Context, dialer N.Dialer, serverAddr M.Socksaddr, options option.V2RayXHTTPOptions, tlsConfig tls.Config) (adapter.V2RayClientTransport, error) {
	mode := effectiveMode(options.Mode, isRealityConfig(tlsConfig), options.DownloadSettings != nil)
	// Debug marker so the actual wire mode can be confirmed from the
	// device log: auto + Reality must resolve to stream-one. A packet-up
	// result here would mean the Reality type assertion did not fire.
	log.DebugContext(ctx, "xhttp: effective mode: ", mode, " (configured: ", options.Mode, ")")
	switch mode {
	case ModePacketUp, ModeStreamUp, ModeStreamOne, ModeStreamDown:
	default:
		return nil, E.New("xhttp: unsupported mode: " + mode)
	}

	padding, err := parseIntRange(options.XPaddingBytes, defaultPaddingRange)
	if err != nil {
		return nil, E.Cause(err, "parse x_padding_bytes")
	}

	// sc_stream_up_server_secs is server-only (the Xray server sends the
	// keepalive padding); the client only validates the range so a bad
	// config fails fast instead of being silently dropped.
	streamUpServerSecs, err := parseIntRange(options.SCStreamUpServerSecs, defaultStreamUpServerSecs)
	if err != nil {
		return nil, E.Cause(err, "parse sc_stream_up_server_secs")
	}

	var requestURL url.URL
	if tlsConfig == nil {
		requestURL.Scheme = "http"
	} else {
		requestURL.Scheme = "https"
	}
	requestURL.Host = serverAddr.String()
	if err := badhttp.URLSetPath(&requestURL, options.Path); err != nil {
		return nil, E.Cause(err, "parse xhttp path")
	}
	if !strings.HasPrefix(requestURL.Path, "/") {
		requestURL.Path = "/" + requestURL.Path
	}

	host := ""
	if len(options.Host) > 0 {
		host = options.Host[0]
	} else if tlsConfig != nil && tlsConfig.ServerName() != "" {
		// The SNI is a bare DNS name (no port, never an IP literal in
		// practice), so it is used as-is for the Host header.
		host = tlsConfig.ServerName()
	} else {
		host = serverAddr.String()
	}

	// Transport selection follows the upstream v2rayhttp client: plain
	// connections use *http.Transport (HTTP/1.1); TLS connections use
	// *http2.Transport so H2 is negotiated through the sing-box TLS dialer
	// (which performs TLS / uTLS / REALITY). ALPN is never forced to
	// http/1.1: when the config carries no ALPN list we default it to h2,
	// matching upstream; an explicit http/1.1-only ALPN falls back to
	// *http.Transport with a TLS dialer.
	//
	// The construction is a factory, not a single instance: the transport
	// pool (pool.go) builds a fresh transport per pooled entry, and the
	// stream-up download side gets its own pool from the same factory when
	// DownloadSettings is present.
	if tlsConfig != nil && len(tlsConfig.NextProtos()) == 0 {
		tlsConfig.SetNextProtos([]string{http2.NextProtoTLS})
	}
	newRoundTripper := func() http.RoundTripper {
		if tlsConfig == nil {
			return &http.Transport{
				DialContext: func(dialCtx context.Context, network, addr string) (net.Conn, error) {
					return dialer.DialContext(dialCtx, network, M.ParseSocksaddr(addr))
				},
				IdleConnTimeout:     90 * time.Second,
				MaxIdleConns:        16,
				MaxIdleConnsPerHost: 4,
			}
		}
		tlsDialer := tls.NewDialer(dialer, tlsConfig)
		if hasH2(tlsConfig.NextProtos()) {
			// The initial flow-control window is Go's http2 default
			// (4 MiB per stream, 1 GiB per connection): x/net/http2 does
			// not expose initial SETTINGS as a settable field, and the
			// default was already ruled out as a bottleneck (4 MiB at
			// 250 ms RTT admits ~16 MB/s, far above the 27 kB/s observed
			// on device). ReadIdleTimeout is the part that matters here:
			// it makes the transport ping an idle connection and close
			// it when the peer is gone, so a download stream killed by
			// a network switch surfaces as an error and the outbound
			// redials instead of sitting "connected" with no traffic
			// (the fake-death seen on device 2026-12-08). The timeouts
			// match Xray's (ChromeH2KeepAlivePeriod 45 s,
			// ConnIdleTimeout 300 s): 30 s killed stalled connections
			// before they could recover on slow WiFi.
			return &http2.Transport{
				DialTLSContext: func(dialCtx context.Context, network, addr string, cfg *tls.STDConfig) (net.Conn, error) {
					return tlsDialer.DialTLSContext(dialCtx, M.ParseSocksaddr(addr))
				},
				ReadIdleTimeout: 45 * time.Second,
				IdleConnTimeout: 300 * time.Second,
			}
		}
		return &http.Transport{
			DialTLSContext: func(dialCtx context.Context, network, addr string) (net.Conn, error) {
				return tlsDialer.DialTLSContext(dialCtx, M.ParseSocksaddr(addr))
			},
			IdleConnTimeout:     90 * time.Second,
			MaxIdleConns:        16,
			MaxIdleConnsPerHost: 4,
		}
	}

	// DownloadSettings: a separate download pool when present, so the
	// stream-up download stream runs on its own transport (Xray
	// downloadSettings). Absent, the download shares the main pool.
	var downloadPool *transportPool
	downloadPath := ""
	var downloadHeaders http.Header
	if options.DownloadSettings != nil {
		downloadPool = newTransportPool(newRoundTripper)
		downloadPath = options.DownloadSettings.Path
		downloadHeaders = options.DownloadSettings.Headers.Build()
	}

	return &Client{
		ctx:                ctx,
		dialer:             dialer,
		serverAddr:         serverAddr,
		requestURL:         requestURL,
		host:               host,
		headers:            options.Headers.Build(),
		mode:               mode,
		options:            options,
		padding:            padding,
		httpClient:         newTransportPool(newRoundTripper),
		downloadPool:       downloadPool,
		downloadPath:       downloadPath,
		downloadHeaders:    downloadHeaders,
		streamUpServerSecs: streamUpServerSecs,
	}, nil
}

func (c *Client) DialContext(ctx context.Context) (net.Conn, error) {
	// A session id belongs to exactly one dial: two concurrent dials that
	// share one id land in the same server session and corrupt each other's
	// byte stream (verified on device 2026-12-08: concurrent packet-up dials
	// produced "tls: bad record MAC"). Generate a fresh id per dial, exactly
	// like the Xray client does.
	sessionID, err := newSessionID(c.mode)
	if err != nil {
		return nil, err
	}
	// The effective-mode log in NewClient fires during core setup, before
	// core log capture starts, so it never appears in device logs (0
	// occurrences in all device logs — even a sync.Once repeat on the
	// first dial did not help, because the Once fires at core start,
	// before capture). Fold the mode into the per-dial start line
	// instead, so it is recorded on every dial including the first one
	// captured in the log.
	start := time.Now()
	log.DebugContext(ctx, "xhttp: dial start, effective mode: ", c.mode, " (configured: ", c.options.Mode, ")")
	var conn net.Conn
	var dialErr error
	// Retry once on transport errors: a dead H2 connection fails the
	// first dial fast (pool header timeout, ~5 s), and the retry builds
	// a fresh transport on the pruned pool. Each attempt creates a new
	// pipe/request, so there is no body replay issue. Context
	// cancellation is never retried.
	for attempt := 0; attempt < 2; attempt++ {
		switch c.mode {
		case ModeStreamOne:
			conn, dialErr = c.dialStreamOne(ctx)
		case ModeStreamUp:
			conn, dialErr = c.dialStreamUp(ctx, sessionID)
		default:
			// ModePacketUp and ModeStreamDown both open the download stream first;
			// packet-up additionally runs the chunked upload loop.
			conn, dialErr = c.dialDownloadWithUpload(ctx, sessionID, c.mode == ModePacketUp)
		}
		if dialErr == nil || ctx.Err() != nil {
			break
		}
		if attempt == 0 {
			log.DebugContext(ctx, "xhttp: dial retry, mode: ", c.mode, ", attempt: 1, err: ", dialErr)
		}
	}
	log.DebugContext(ctx, "xhttp: dial finish, mode: ", c.mode, ", duration: ", time.Since(start), ", err: ", dialErr)
	return conn, dialErr
}

// newSessionID returns a fresh session id for one dial. stream-one uses no
// session id.
func newSessionID(mode string) (string, error) {
	if mode == ModeStreamOne {
		return "", nil
	}
	sessionUUID, err := uuid.NewV4()
	if err != nil {
		return "", E.Cause(err, "generate xhttp session id")
	}
	return sessionUUID.String(), nil
}

// Close releases idle connections. It must NOT be terminal: sing-box
// calls InterfaceUpdated -> transport.Close() on every network switch
// (protocol/vless/outbound.go) and keeps dialing on the SAME Client
// afterwards — upstream v2rayhttp.Close() only resets the transport for
// exactly this reason. The old implementation cancelled the client
// context and closed both pools behind closeOnce, so after the first
// switch every later dial failed "transport pool closed or exhausted"
// forever while DialContext kept being called (verified on device
// 2026-12-09 02:44:43: 185 errors, zero recovery until a manual VPN
// restart). With idle-only release the next dial prunes the broken
// entry and builds a fresh transport on the new interface. In-flight
// requests are not aborted here; they fail naturally at the TCP level
// and are retried by fresh dials. The client context is the outbound's
// context and is cancelled at core shutdown, so nothing is leaked.
func (c *Client) Close() error {
	c.httpClient.CloseIdleConnections()
	if c.downloadPool != nil {
		c.downloadPool.CloseIdleConnections()
	}
	return nil
}

// sessionURL joins the session id (and optional sequence number) onto the base
// request path, mirroring the Xray SplitHTTP URL layout.
//
// Xray normalises the configured path to a trailing-slash form
// (config:/mubox/) and validates every request against it. For stream-one
// there is no session id or sequence, so the request must target the base
// path with its trailing slash (/mubox/), exactly as the Xray client does.
// Without it the server rejects every request with
// "failed to validate path, request:/mubox, config:/mubox/" and the
// connection never reaches VLESS (verified on device 2026-12-08).
func (c *Client) sessionURL(sessionID string, seq int64, withSeq bool) string {
	return c.sessionURLWithPath(c.requestURL.Path, sessionID, seq, withSeq)
}

// sessionURLWithPath is sessionURL with an explicit base path, so the
// stream-up download side can use DownloadSettings.Path when present.
func (c *Client) sessionURLWithPath(basePath, sessionID string, seq int64, withSeq bool) string {
	parts := []string{strings.TrimSuffix(basePath, "/")}
	if sessionID != "" {
		parts = append(parts, sessionID)
	}
	if withSeq {
		parts = append(parts, formatSeq(seq))
	}
	path := strings.Join(parts, "/")
	if sessionID == "" && !withSeq {
		// stream-one: no session id / sequence, keep the trailing slash.
		path += "/"
	}
	u := c.requestURL
	u.Path = path
	return u.String()
}

// randomPaddingString returns a random alphanumeric string of the given
// length, used as the x_padding query value.
func randomPaddingString(length int) string {
	if length <= 0 {
		return ""
	}
	out := make([]byte, length)
	for i := range out {
		n, err := rand.Int(rand.Reader, big.NewInt(int64(len(paddingAlphabet))))
		if err != nil {
			out[i] = paddingAlphabet[0]
			continue
		}
		out[i] = paddingAlphabet[n.Int64()]
	}
	return string(out)
}

// applyPadding adds the XHTTP header padding: a Referer header whose value is
// the request URL with an x_padding query parameter of a random length taken
// from the configured range (Xray default 100-1000). A user-supplied Referer
// header is never overwritten.
func (c *Client) applyPadding(request *http.Request) {
	if c.padding.max <= 0 {
		return
	}
	if request.Header.Get("Referer") != "" {
		return
	}
	length := c.padding.random()
	if length <= 0 {
		return
	}
	padded := *request.URL
	query := padded.Query()
	query.Set("x_padding", randomPaddingString(length))
	padded.RawQuery = query.Encode()
	request.Header.Set("Referer", padded.String())
}

// buildRequest creates an HTTP request with the shared headers and Host set.
// body may be nil for requests without a payload. isDownload marks the
// download (GET) stream so the SSE accept header can be applied there.
//
// The option flags are consumed here, not just stored:
//   - NoGRPCHeader: Xray sets Content-Type: application/grpc on every request
//     that carries a body (stream-one / stream-up). When the flag is set the
//     disguise is suppressed. A user-supplied Content-Type is never replaced.
//   - NoSSEHeader: primarily a server-side option (it controls the download
//     Content-Type: text/event-stream). Client-side it controls whether the
//     download GET advertises Accept: text/event-stream.
//   - XPaddingBytes: parsed at construction into a length range; the Referer
//     padding is applied by applyPadding.
func (c *Client) buildRequest(method, rawURL string, body io.Reader, isDownload bool) (*http.Request, error) {
	return c.buildRequestWith(method, rawURL, body, isDownload, c.headers)
}

// buildRequestWith is buildRequest with an explicit base header set, so the
// stream-up download side can use DownloadSettings.Headers when present.
func (c *Client) buildRequestWith(method, rawURL string, body io.Reader, isDownload bool, baseHeaders http.Header) (*http.Request, error) {
	// http.NewRequest is used (instead of a literal &http.Request) so
	// ContentLength is set correctly for sized bodies such as the
	// *bytes.Reader used by packet-up POSTs; a streaming body (io.Pipe)
	// keeps an unknown length and is sent chunked / streamed.
	request, err := http.NewRequest(method, rawURL, body)
	if err != nil {
		return nil, E.Cause(err, "parse xhttp session url")
	}
	request.Header = baseHeaders.Clone()
	request.Host = c.host
	if body != nil {
		if !c.options.NoGRPCHeader && request.Header.Get("Content-Type") == "" {
			request.Header.Set("Content-Type", "application/grpc")
		}
	}
	if isDownload && !c.options.NoSSEHeader && request.Header.Get("Accept") == "" {
		request.Header.Set("Accept", "text/event-stream")
	}
	c.applyDefaultBrowserHeaders(request)
	c.applyPadding(request)
	return request, nil
}

// applyDefaultBrowserHeaders adds Xray-equivalent default browser headers
// (mirroring Xray's TryDefaultHeadersWith "fetch") when the user hasn't
// supplied them, so XHTTP requests look like a real Chrome fetch instead of
// a bare tunnel. It never overwrites a user-supplied header, and it
// preserves the download Accept: text/event-stream set above (Accept is
// only set to */* when still empty).
//
// The Chrome version and Sec-CH-UA are generated per Client (browser.go,
// mirroring Xray's browser.go): the major version is derived from the
// calendar and the GREASE brand is randomised, so the headers neither age
// like a hardcoded version nor present one fixed fingerprint.
func (c *Client) applyDefaultBrowserHeaders(request *http.Request) {
	ua, uach := c.browserHeaders()
	setIfAbsent := func(key, value string) {
		if request.Header.Get(key) == "" {
			request.Header.Set(key, value)
		}
	}
	setIfAbsent("User-Agent", ua)
	setIfAbsent("Accept", "*/*")
	setIfAbsent("Accept-Language", "en-US,en;q=0.9")
	setIfAbsent("Sec-CH-UA", uach)
	setIfAbsent("Sec-CH-UA-Mobile", "?0")
	setIfAbsent("Sec-CH-UA-Platform", `"Windows"`)
	setIfAbsent("Sec-Fetch-Dest", "empty")
	setIfAbsent("Sec-Fetch-Mode", "cors")
	setIfAbsent("Sec-Fetch-Site", "same-origin")
	setIfAbsent("Priority", "u=1, i")
	setIfAbsent("Cache-Control", "no-cache")
	setIfAbsent("Pragma", "no-cache")
	setIfAbsent("DNT", "1")
}

// postPacket sends one packet-up upload POST for the given sequence number and
// discards the (empty) response body. A non-200 status or a transport error
// is returned so the packet writer can retry instead of dropping the packet.
// Each attempt is bounded by a 30s timeout so a hung server cannot stall the
// writer's graceful close indefinitely.
func (c *Client) postPacket(ctx context.Context, sessionID string, seq int64, payload []byte) error {
	reqCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	request, err := c.buildRequest(http.MethodPost, c.sessionURL(sessionID, seq, true), bytes.NewReader(payload), false)
	if err != nil {
		return err
	}
	request = request.WithContext(reqCtx)
	resp, err := c.httpClient.Do(request)
	if err != nil {
		return E.Cause(err, "xhttp upload packet")
	}
	_, _ = io.Copy(io.Discard, resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusCreated {
		return E.New("xhttp: unexpected upload packet status: ", resp.Status)
	}
	return nil
}

