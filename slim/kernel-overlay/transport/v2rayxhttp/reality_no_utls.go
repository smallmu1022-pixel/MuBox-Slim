//go:build !with_utls

package v2rayxhttp

import (
	"github.com/sagernet/sing-box/common/tls"
)

// isRealityConfig reports whether the TLS config is a REALITY client config.
// Without the with_utls tag there is no REALITY client implementation, so it
// is always false.
func isRealityConfig(config tls.Config) bool {
	return false
}
