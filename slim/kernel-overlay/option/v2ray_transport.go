// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim
// Design references Xray's XHTTP implementation (Apache-2.0).

package option

import (
	"reflect"

	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/schema"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json"
	"github.com/sagernet/sing/common/json/badjson"
	"github.com/sagernet/sing/common/json/badoption"
)

type _V2RayTransportOptions struct {
	Type               string                  `json:"type" enum:"http,ws,quic,grpc,httpupgrade,xhttp"`
	HTTPOptions        V2RayHTTPOptions        `json:"-"`
	WebsocketOptions   V2RayWebsocketOptions   `json:"-"`
	QUICOptions        V2RayQUICOptions        `json:"-"`
	GRPCOptions        V2RayGRPCOptions        `json:"-"`
	HTTPUpgradeOptions V2RayHTTPUpgradeOptions `json:"-"`
	XHTTPOptions       V2RayXHTTPOptions       `json:"-"`
}

type V2RayTransportOptions _V2RayTransportOptions

func (o V2RayTransportOptions) MarshalJSON() ([]byte, error) {
	var v any
	switch o.Type {
	case C.V2RayTransportTypeHTTP:
		v = o.HTTPOptions
	case C.V2RayTransportTypeWebsocket:
		v = o.WebsocketOptions
	case C.V2RayTransportTypeQUIC:
		v = o.QUICOptions
	case C.V2RayTransportTypeGRPC:
		v = o.GRPCOptions
	case C.V2RayTransportTypeHTTPUpgrade:
		v = o.HTTPUpgradeOptions
	case C.V2RayTransportTypeXHTTP:
		v = o.XHTTPOptions
	case "":
		return nil, E.New("missing transport type")
	default:
		return nil, E.New("unknown transport type: " + o.Type)
	}
	return badjson.MarshallObjects(_V2RayTransportOptions(o), v)
}

func (o *V2RayTransportOptions) UnmarshalJSON(bytes []byte) error {
	err := json.Unmarshal(bytes, (*_V2RayTransportOptions)(o))
	if err != nil {
		return err
	}
	var v any
	switch o.Type {
	case C.V2RayTransportTypeHTTP:
		v = &o.HTTPOptions
	case C.V2RayTransportTypeWebsocket:
		v = &o.WebsocketOptions
	case C.V2RayTransportTypeQUIC:
		v = &o.QUICOptions
	case C.V2RayTransportTypeGRPC:
		v = &o.GRPCOptions
	case C.V2RayTransportTypeHTTPUpgrade:
		v = &o.HTTPUpgradeOptions
	case C.V2RayTransportTypeXHTTP:
		v = &o.XHTTPOptions
	default:
		return E.New("unknown transport type: " + o.Type)
	}
	err = badjson.UnmarshallExcluded(bytes, (*_V2RayTransportOptions)(o), v)
	if err != nil {
		return err
	}
	return nil
}

func (o V2RayTransportOptions) DescribeSchema(builder schema.Builder) (*schema.Node, error) {
	return builder.Define("V2RayTransport", func() (*schema.Node, error) {
		return schema.DiscriminatedUnion(builder, "type", true, []schema.UnionVariant{
			{Value: C.V2RayTransportTypeHTTP, StructType: reflect.TypeFor[V2RayHTTPOptions]()},
			{Value: C.V2RayTransportTypeWebsocket, StructType: reflect.TypeFor[V2RayWebsocketOptions]()},
			{Value: C.V2RayTransportTypeQUIC, StructType: reflect.TypeFor[V2RayQUICOptions]()},
			{Value: C.V2RayTransportTypeGRPC, StructType: reflect.TypeFor[V2RayGRPCOptions]()},
			{Value: C.V2RayTransportTypeHTTPUpgrade, StructType: reflect.TypeFor[V2RayHTTPUpgradeOptions]()},
			{Value: C.V2RayTransportTypeXHTTP, StructType: reflect.TypeFor[V2RayXHTTPOptions]()},
		}, nil)
	})
}

type V2RayHTTPOptions struct {
	Host        badoption.Listable[string] `json:"host,omitempty"`
	Path        string                     `json:"path,omitempty"`
	Method      string                     `json:"method,omitempty"`
	Headers     badoption.HTTPHeader       `json:"headers,omitempty"`
	IdleTimeout badoption.Duration         `json:"idle_timeout,omitempty"`
	PingTimeout badoption.Duration         `json:"ping_timeout,omitempty"`
}

type V2RayWebsocketOptions struct {
	Path                string               `json:"path,omitempty"`
	Headers             badoption.HTTPHeader `json:"headers,omitempty"`
	MaxEarlyData        uint32               `json:"max_early_data,omitempty"`
	EarlyDataHeaderName string               `json:"early_data_header_name,omitempty"`
}

type V2RayQUICOptions struct{}

type V2RayGRPCOptions struct {
	ServiceName         string             `json:"service_name,omitempty"`
	IdleTimeout         badoption.Duration `json:"idle_timeout,omitempty"`
	PingTimeout         badoption.Duration `json:"ping_timeout,omitempty"`
	PermitWithoutStream bool               `json:"permit_without_stream,omitempty"`
	ForceLite           bool               `json:"-"` // for test
}

type V2RayHTTPUpgradeOptions struct {
	Host    string               `json:"host,omitempty"`
	Path    string               `json:"path,omitempty"`
	Headers badoption.HTTPHeader `json:"headers,omitempty"`
}

// V2RayXHTTPOptions carries the XHTTP / SplitHTTP client transport settings.
//
// Field names match the JSON emitted by the MuBox App layer (see
// TransportConfig in app/src/main/java/com/mubox/app/model/SingBoxTransportConfig.kt).
// The App normalizes "splithttp" to "xhttp" before serialization, so the
// kernel only ever sees type "xhttp".
type V2RayXHTTPOptions struct {
	Host badoption.Listable[string] `json:"host,omitempty"`
	Path string                     `json:"path,omitempty"`
	// Mode is one of "packet-up", "stream-up", "stream-one", "stream-down".
	// Empty or "auto" is resolved by effectiveMode (mihomo EffectiveMode):
	// an explicit mode always wins; otherwise REALITY without a
	// download-settings block means stream-one, REALITY with one means
	// stream-up, and anything else means packet-up.
	Mode string `json:"mode,omitempty"`
	// Headers are forwarded verbatim to every outbound HTTP request.
	Headers badoption.HTTPHeader `json:"headers,omitempty"`
	// SCMaxEachPostBytes caps the payload size of a single upload POST in
	// packet-up mode. Zero means the transport default applies.
	SCMaxEachPostBytes uint32 `json:"sc_max_each_post_bytes,omitempty"`
	// SCMinPostsIntervalMs spaces consecutive upload POSTs by at least this
	// many milliseconds.
	SCMinPostsIntervalMs uint32 `json:"sc_min_posts_interval_ms,omitempty"`
	// SCMaxBufferedPosts limits the number of upload requests queued while the
	// server download stream is busy.
	SCMaxBufferedPosts uint32 `json:"sc_max_buffered_posts,omitempty"`
	// XPaddingBytes is a range string such as "100-200" used to pad request
	// bodies; it is recorded for parity with the App config and consumed by
	// the padding path in the client transport.
	XPaddingBytes string `json:"x_padding_bytes,omitempty"`
	// NoGRPCHeader disables the gRPC-style headers normally attached to the
	// XHTTP session requests.
	NoGRPCHeader bool `json:"no_grpc_header,omitempty"`
	// NoSSEHeader disables the SSE response header expectation on the
	// download stream.
	NoSSEHeader bool `json:"no_sse_header,omitempty"`
	// DownloadSettings carries an independent download-side transport
	// config (Xray downloadSettings, a full StreamConfig there; here the
	// minimal subset the download client actually uses: path and headers).
	// When present, stream-up opens its download stream through a separate
	// client built from it, and auto + REALITY + download-settings resolves
	// to stream-up. Absent, the download shares the main client as before.
	DownloadSettings *V2RayXHTTPDownloadSettings `json:"download_settings,omitempty"`
	// SCStreamUpServerSecs is the server-side stream-up keepalive padding
	// interval range (Xray default "20-80"). It is a server-only setting:
	// the Xray server sends xPaddingBytes of padding every N seconds to
	// keep an idle stream-up download alive; the client only records and
	// validates it. The keepalive itself is triggered by the Referer
	// padding this client already sends on every request.
	SCStreamUpServerSecs string `json:"sc_stream_up_server_secs,omitempty"`
}

// V2RayXHTTPDownloadSettings is the minimal download-side transport config
// for stream-up (see DownloadSettings above).
type V2RayXHTTPDownloadSettings struct {
	Path    string               `json:"path,omitempty"`
	Headers badoption.HTTPHeader `json:"headers,omitempty"`
}
