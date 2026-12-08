package v2rayxhttp

import (
	"crypto/rand"
	"math"
	"math/big"
	"strconv"
	"strings"
	"time"
)

// Browser fingerprint generation, mirroring Xray's common/utils/browser.go
// (XTLS/Xray-core). The previous builds hardcoded Chrome 144, then Chrome
// 158: a fixed string both ages and is trivially fingerprintable. Xray
// instead derives the Chrome major version from the calendar and greases
// the Sec-CH-UA brands, so the headers always look like a real,
// slightly-behind Chrome install. The monthly manual version-bump reminder
// is unnecessary once this lands: the version now tracks the calendar.

// chromeMajorVersion derives the current Chrome major version from the
// date, exactly like Xray's ChromeVersion: Chrome 144 shipped 2026-01-13,
// one major about every 35 days, minus a random lag (real users trail the
// newest release, so the result deliberately lags the latest stable by a
// few versions). The random lag uses crypto/rand.
func chromeMajorVersion() int {
	const startVersion = 144
	start := time.Date(2026, time.January, 13, 0, 0, 0, 0, time.UTC).Unix() / 86400
	now := time.Now().Unix() / 86400
	lag := randomSquaredLag(105)
	diff := int(now-start-35) - lag
	version := startVersion + diff/35
	if version < 144 {
		return 144
	}
	if version > 300 {
		return 300
	}
	return version
}

// randomSquaredLag returns floor(rand^2 * max), with rand uniform in
// [0,1): small lags are far more likely than large ones, matching Xray's
// distribution. It never fails: on a crypto/rand error it returns 0.
func randomSquaredLag(max int64) int {
	n, err := rand.Int(rand.Reader, big.NewInt(1<<53))
	if err != nil {
		return 0
	}
	f := float64(n.Int64()) / float64(1<<53)
	return int(math.Floor(f * f * float64(max)))
}

// GREASE tables copied from Xray's browser.go: the separator characters and
// versions for the "Not?A Brand" entry, and the brand-order shuffle tables.
var clientHintGreaseNA = []string{" ", "(", ":", "-", ".", "/", ")", ";", "=", "?", "_"}
var clientHintVersionNA = []string{"8", "99", "24"}
var clientHintShuffle3 = [][3]int{{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}}

// greasedInvalidBrand builds one "Not?A Brand" entry: "Not" + a random
// separator + "A Brand", with a random version from {8, 99, 24}.
func greasedInvalidBrand(seed int) string {
	sep := clientHintGreaseNA[seed%len(clientHintGreaseNA)]
	ver := clientHintVersionNA[(seed/len(clientHintGreaseNA))%len(clientHintVersionNA)]
	return `"Not` + sep + `A Brand";v="` + ver + `"`
}

// greasedSecCHUA builds the Sec-CH-UA value for the "chrome" fork:
// Chromium + Google Chrome at the computed major version plus one GREASE
// brand, in a shuffled order (Xray's getGreasedChUa).
func greasedSecCHUA(majorVersion, seed int) string {
	brands := []string{
		greasedInvalidBrand(seed),
		`"Chromium";v="` + strconv.Itoa(majorVersion) + `"`,
		`"Google Chrome";v="` + strconv.Itoa(majorVersion) + `"`,
	}
	order := clientHintShuffle3[seed%len(clientHintShuffle3)]
	shuffled := make([]string, len(brands))
	for i, idx := range order {
		shuffled[i] = brands[idx]
	}
	return strings.Join(shuffled, ", ")
}

// chromeUserAgent builds the Chrome UA for the computed major version
// (Xray's ChromeUA, ".0.0.0" build suffix).
func chromeUserAgent(majorVersion int) string {
	return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + strconv.Itoa(majorVersion) + ".0.0.0 Safari/537.36"
}

// randomSeed draws a non-negative seed from crypto/rand; 0 on error.
func randomSeed() int {
	n, err := rand.Int(rand.Reader, big.NewInt(1<<31-1))
	if err != nil {
		return 0
	}
	return int(n.Int64())
}

// browserHeaders returns the per-Client browser identity, computed once
// (dynamic Chrome version + GREASE, mirroring Xray). Clients built by
// tests without NewClient get it lazily on first use, so direct struct
// literals keep working.
func (c *Client) browserHeaders() (string, string) {
	c.browserOnce.Do(func() {
		major := chromeMajorVersion()
		c.browserUA = chromeUserAgent(major)
		c.browserUACH = greasedSecCHUA(major, randomSeed())
	})
	return c.browserUA, c.browserUACH
}
