package v2rayxhttp

import (
	"context"
	"errors"
	"sort"
	"sync"
	"testing"
	"time"
)

type recordedPacket struct {
	seq     int64
	payload string
}

type fakeSender struct {
	mu      sync.Mutex
	packets []recordedPacket
	// failSeq makes the sender return an error for that sequence number.
	failSeq int64
	failErr error
	// blockCh, when non-nil, blocks the sender until closed (used to test
	// backpressure / in-flight behaviour).
	blockCh chan struct{}
}

func (f *fakeSender) send(ctx context.Context, seq int64, payload []byte) error {
	if f.blockCh != nil {
		select {
		case <-f.blockCh:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if seq == f.failSeq && f.failErr != nil {
		return f.failErr
	}
	f.packets = append(f.packets, recordedPacket{seq, string(payload)})
	return nil
}

func (f *fakeSender) snapshot() []recordedPacket {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]recordedPacket, len(f.packets))
	copy(out, f.packets)
	return out
}

func TestPacketWriterOrderAndFlush(t *testing.T) {
	ctx := context.Background()
	sender := &fakeSender{failSeq: -1}
	// Small chunk size so each Write becomes its own packet; zero interval
	// so the flush timer fires quickly.
	w := newPacketWriter(sender.send, ctx, 4, time.Millisecond, 16)
	if _, err := w.Write([]byte("abcd")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	if _, err := w.Write([]byte("efgh")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	if _, err := w.Write([]byte("ijkl")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	got := sender.snapshot()
	if len(got) != 3 {
		t.Fatalf("packets = %v, want 3", got)
	}
	for i, p := range got {
		if p.seq != int64(i) {
			t.Fatalf("packet %d seq = %d, want %d", i, p.seq, i)
		}
	}
	if got[0].payload != "abcd" || got[1].payload != "efgh" || got[2].payload != "ijkl" {
		t.Fatalf("payloads = %v, want abcd/efgh/ijkl", got)
	}
}

func TestPacketWriterPartialBufferFlushesOnClose(t *testing.T) {
	ctx := context.Background()
	sender := &fakeSender{failSeq: -1}
	w := newPacketWriter(sender.send, ctx, 1024, time.Second, 16)
	if _, err := w.Write([]byte("partial")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	// Give the flusher a moment; a partial buffer must NOT be sent before
	// the flush timer or Close.
	time.Sleep(50 * time.Millisecond)
	if got := sender.snapshot(); len(got) != 0 {
		t.Fatalf("partial buffer sent early: %v", got)
	}
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	got := sender.snapshot()
	if len(got) != 1 || got[0].payload != "partial" || got[0].seq != 0 {
		t.Fatalf("packets = %v, want one partial packet seq 0", got)
	}
}

func TestPacketWriterFlushTimer(t *testing.T) {
	ctx := context.Background()
	sender := &fakeSender{failSeq: -1}
	w := newPacketWriter(sender.send, ctx, 1024, 20*time.Millisecond, 16)
	if _, err := w.Write([]byte("timer")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	deadline := time.Now().Add(2 * time.Second)
	for {
		if got := sender.snapshot(); len(got) == 1 {
			if got[0].payload != "timer" {
				t.Fatalf("payload = %q, want timer", got[0].payload)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("flush timer did not send the partial buffer")
		}
		time.Sleep(5 * time.Millisecond)
	}
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
}

func TestPacketWriterBackpressure(t *testing.T) {
	ctx := context.Background()
	// Block the sender so the flusher cannot drain; buffered + in-flight
	// bytes then fill the cap and the next Write must block.
	blockCh := make(chan struct{})
	sender := &fakeSender{failSeq: -1, blockCh: blockCh}
	// maxPost 4, maxBufferedPosts 3 -> byte cap 12, shared by the buffer
	// and the in-flight packets (3 posts in the system at most).
	w := newPacketWriter(sender.send, ctx, 4, time.Millisecond, 3)
	// The flusher dispatches "abcd" (and then "efgh") and blocks inside
	// send; "ijkl" accumulates in the buffer, bringing buffered +
	// in-flight to the 12-byte cap.
	if _, err := w.Write([]byte("abcd")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	time.Sleep(50 * time.Millisecond)
	if _, err := w.Write([]byte("efgh")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	if _, err := w.Write([]byte("ijkl")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	done := make(chan error, 1)
	go func() {
		_, err := w.Write([]byte("mnop"))
		done <- err
	}()
	select {
	case err := <-done:
		t.Fatalf("Write returned early (no backpressure), err=%v", err)
	case <-time.After(200 * time.Millisecond):
		// Still blocked: backpressure works.
	}
	// Release the sender; the flusher drains the backlog and the blocked
	// Write unblocks.
	close(blockCh)
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("unblocked Write err = %v, want nil", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Write did not unblock after the sender was released")
	}
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	got := sender.snapshot()
	if len(got) != 4 {
		t.Fatalf("packets = %v, want 4", got)
	}
	// Overlapping sends complete out of order; the delivery contract is
	// seq order, so sort before asserting payloads.
	sort.Slice(got, func(i, j int) bool { return got[i].seq < got[j].seq })
	for i, want := range []string{"abcd", "efgh", "ijkl", "mnop"} {
		if got[i].seq != int64(i) || got[i].payload != want {
			t.Fatalf("packet %d = %+v, want seq %d payload %q", i, got[i], i, want)
		}
	}
}

func TestPacketWriterSendErrorPropagates(t *testing.T) {
	ctx := context.Background()
	sender := &fakeSender{failSeq: 1, failErr: errors.New("boom")}
	w := newPacketWriter(sender.send, ctx, 4, time.Millisecond, 16)
	if _, err := w.Write([]byte("abcd")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	if _, err := w.Write([]byte("efgh")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	// The second packet fails; Close must surface the send error and no
	// further packets may be emitted.
	err := w.Close()
	if err == nil || err.Error() != "boom" {
		t.Fatalf("Close err = %v, want boom", err)
	}
	if _, err := w.Write([]byte("more")); err == nil {
		t.Fatal("Write after failure must return an error")
	}
	got := sender.snapshot()
	if len(got) != 1 || got[0].payload != "abcd" {
		t.Fatalf("packets = %v, want only the first packet", got)
	}
}

func TestPacketWriterContextCancel(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	sender := &fakeSender{failSeq: -1}
	w := newPacketWriter(sender.send, ctx, 4, time.Millisecond, 16)
	if _, err := w.Write([]byte("abcd")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	cancel()
	err := w.Close()
	if err == nil {
		t.Fatal("Close after cancel must return an error")
	}
}

// overlapSender blocks the first packet (seq 0) until release0 is closed,
// while recording the order in which senders are entered and the payloads
// delivered. It proves a later packet is dispatched before an earlier one
// completes, without any real network.
type overlapSender struct {
	mu        sync.Mutex
	entered   []int64
	packets   []recordedPacket
	enteredCh chan int64
	release0  chan struct{}
}

func (s *overlapSender) send(ctx context.Context, seq int64, payload []byte) error {
	s.mu.Lock()
	s.entered = append(s.entered, seq)
	s.packets = append(s.packets, recordedPacket{seq, string(payload)})
	s.mu.Unlock()
	s.enteredCh <- seq
	if seq == 0 {
		select {
		case <-s.release0:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	return nil
}

func TestPacketWriterOverlappingPosts(t *testing.T) {
	ctx := context.Background()
	sender := &overlapSender{
		enteredCh: make(chan int64, 16),
		release0:  make(chan struct{}),
	}
	w := newPacketWriter(sender.send, ctx, 4, time.Millisecond, 16)
	if _, err := w.Write([]byte("abcd")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	if _, err := w.Write([]byte("efgh")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	// Packet 1 must enter its sender while packet 0 is still blocked:
	// that is the overlap. Packet 0 can only return after release0 is
	// closed, which this test has not done yet.
	timeout := time.After(2 * time.Second)
	entered1 := false
	for !entered1 {
		select {
		case seq := <-sender.enteredCh:
			if seq == 1 {
				entered1 = true
			}
		case <-timeout:
			t.Fatal("packet 1 was not dispatched while packet 0 was still in flight (no overlap)")
		}
	}
	select {
	case <-sender.release0:
		t.Fatal("packet 0 was released prematurely")
	default:
	}
	close(sender.release0)
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	sender.mu.Lock()
	defer sender.mu.Unlock()
	// Sender entry order is not guaranteed: sendPacket signals start
	// before calling send, so packet 1's goroutine may enter first.
	// The overlap is already proven above (packet 1 entered while
	// packet 0 was blocked); here only both packets must have entered.
	entered := map[int64]bool{}
	for _, seq := range sender.entered {
		entered[seq] = true
	}
	if len(sender.entered) != 2 || !entered[0] || !entered[1] {
		t.Fatalf("sender entries = %v, want {0 1} in any order", sender.entered)
	}
	sort.Slice(sender.packets, func(i, j int) bool { return sender.packets[i].seq < sender.packets[j].seq })
	if len(sender.packets) != 2 || sender.packets[0].payload != "abcd" || sender.packets[1].payload != "efgh" {
		t.Fatalf("packets = %v, want abcd/efgh in seq order", sender.packets)
	}
}

func TestPacketWriterCloseWaitsForInflight(t *testing.T) {
	ctx := context.Background()
	sender := &overlapSender{
		enteredCh: make(chan int64, 16),
		release0:  make(chan struct{}),
	}
	w := newPacketWriter(sender.send, ctx, 4, time.Millisecond, 16)
	if _, err := w.Write([]byte("abcd")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	// Wait until packet 0 has entered its sender (and is blocked there).
	select {
	case <-sender.enteredCh:
	case <-time.After(2 * time.Second):
		t.Fatal("packet 0 was never dispatched")
	}
	closed := make(chan error, 1)
	go func() { closed <- w.Close() }()
	select {
	case err := <-closed:
		t.Fatalf("Close returned early while a packet was still in flight, err=%v", err)
	case <-time.After(200 * time.Millisecond):
		// Still waiting: Close must not return before the in-flight
		// packet finishes.
	}
	close(sender.release0)
	select {
	case err := <-closed:
		if err != nil {
			t.Fatalf("Close err = %v, want nil", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Close did not return after the in-flight packet completed")
	}
	sender.mu.Lock()
	defer sender.mu.Unlock()
	if len(sender.packets) != 1 || sender.packets[0].payload != "abcd" {
		t.Fatalf("packets = %v, want the single in-flight packet delivered", sender.packets)
	}
}
