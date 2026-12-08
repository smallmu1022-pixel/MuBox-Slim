package v2rayxhttp

import (
	"errors"
	"io"
	"os"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

func TestConnReadDeadlineClosesConn(t *testing.T) {
	// A download pipe that never yields data: Read blocks until the
	// deadline fires.
	pr, pw := io.Pipe()
	defer pw.Close()
	conn := newXHTTPConn(M.Socksaddr{}, pr, nil, nil)
	if err := conn.SetReadDeadline(time.Now().Add(50 * time.Millisecond)); err != nil {
		t.Fatalf("SetReadDeadline: %v", err)
	}
	done := make(chan error, 1)
	go func() {
		_, err := conn.Read(make([]byte, 16))
		done <- err
	}()
	select {
	case err := <-done:
		if !errors.Is(err, os.ErrDeadlineExceeded) {
			t.Fatalf("Read err = %v, want os.ErrDeadlineExceeded", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Read did not unblock after the deadline")
	}
	// A second Read after the deadline must also report the timeout.
	if _, err := conn.Read(make([]byte, 16)); !errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatalf("second Read err = %v, want os.ErrDeadlineExceeded", err)
	}
}

func TestConnZeroDeadlineCancels(t *testing.T) {
	pr, pw := io.Pipe()
	defer pw.Close()
	conn := newXHTTPConn(M.Socksaddr{}, pr, nil, nil)
	if err := conn.SetReadDeadline(time.Now().Add(30 * time.Millisecond)); err != nil {
		t.Fatalf("SetReadDeadline: %v", err)
	}
	// Cancel before it fires.
	if err := conn.SetReadDeadline(time.Time{}); err != nil {
		t.Fatalf("cancel deadline: %v", err)
	}
	// Feed one byte after the original deadline would have fired; Read
	// must deliver it instead of timing out.
	go func() {
		time.Sleep(80 * time.Millisecond)
		_, _ = pw.Write([]byte("x"))
	}()
	conn2 := conn
	buf := make([]byte, 1)
	done := make(chan error, 1)
	go func() {
		_, err := conn2.Read(buf)
		done <- err
	}()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Read err = %v, want nil after cancel", err)
		}
		if buf[0] != 'x' {
			t.Fatalf("Read byte = %q, want x", buf[0])
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Read did not complete after the deadline was cancelled")
	}
	_ = conn.Close()
}

func TestConnFailPropagatesError(t *testing.T) {
	pr, pw := io.Pipe()
	defer pw.Close()
	conn := newXHTTPConn(M.Socksaddr{}, pr, nil, nil)
	cause := errors.New("upload failed")
	conn.fail(cause)
	if _, err := conn.Read(make([]byte, 16)); !errors.Is(err, cause) {
		t.Fatalf("Read err = %v, want %v", err, cause)
	}
	if _, err := conn.Write([]byte("x")); !errors.Is(err, cause) {
		t.Fatalf("Write err = %v, want %v", err, cause)
	}
}

func TestConnWriteDeadlineClosesConn(t *testing.T) {
	// An upload pipe with no reader: Write blocks until the deadline fires.
	pr, pw := io.Pipe()
	defer pr.Close()
	conn := newXHTTPConn(M.Socksaddr{}, nil, pw, nil)
	if err := conn.SetWriteDeadline(time.Now().Add(50 * time.Millisecond)); err != nil {
		t.Fatalf("SetWriteDeadline: %v", err)
	}
	done := make(chan error, 1)
	go func() {
		_, err := conn.Write([]byte("hello"))
		done <- err
	}()
	select {
	case err := <-done:
		if !errors.Is(err, os.ErrDeadlineExceeded) {
			t.Fatalf("Write err = %v, want os.ErrDeadlineExceeded", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Write did not unblock after the deadline")
	}
}

func TestConnSetDeadlineSetsBoth(t *testing.T) {
	pr, pw := io.Pipe()
	defer pw.Close()
	conn := newXHTTPConn(M.Socksaddr{}, pr, nil, nil)
	if err := conn.SetDeadline(time.Now().Add(50 * time.Millisecond)); err != nil {
		t.Fatalf("SetDeadline: %v", err)
	}
	done := make(chan error, 1)
	go func() {
		_, err := conn.Read(make([]byte, 16))
		done <- err
	}()
	select {
	case err := <-done:
		if !errors.Is(err, os.ErrDeadlineExceeded) {
			t.Fatalf("Read err = %v, want os.ErrDeadlineExceeded", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Read did not unblock after SetDeadline")
	}
}
