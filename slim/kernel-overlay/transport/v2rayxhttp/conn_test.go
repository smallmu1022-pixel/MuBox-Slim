// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim

package v2rayxhttp

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"testing"
)

func TestIsTransportReadError(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want bool
	}{
		{"nil", nil, false},
		{"eof", io.EOF, false},
		{"deadline", os.ErrDeadlineExceeded, false},
		{"wrapped deadline", fmt.Errorf("read: %w", os.ErrDeadlineExceeded), false},
		{"context canceled", context.Canceled, false},
		{"context deadline", context.DeadlineExceeded, false},
		{"net closed", net.ErrClosed, false},
		{"closed pipe", io.ErrClosedPipe, false},
		{"unexpected eof", io.ErrUnexpectedEOF, true},
		{"body closed", errors.New("http2: response body closed"), true},
		{"reset", errors.New("connection reset by peer"), true},
	}
	for _, tc := range cases {
		if got := isTransportReadError(tc.err); got != tc.want {
			t.Errorf("%s: isTransportReadError(%v) = %v, want %v", tc.name, tc.err, got, tc.want)
		}
	}
}
