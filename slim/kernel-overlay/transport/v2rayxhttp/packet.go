// XHTTP transport overlay, part of MuBox-Slim.
// If you reuse this code, attribution to MuBox-Slim is required.
// https://github.com/smallmu1022-pixel/MuBox-Slim
// Design references Xray's XHTTP implementation (Apache-2.0).

package v2rayxhttp

import (
	"context"
	"io"
	"sync"
	"time"
)

// packetWriter is the packet-up upload side. Outbound writes accumulate in a
// buffer; a single flusher goroutine turns full chunks (or a flush timer
// expiry) into ordered POST packets, one sequence number at a time.
//
// This replaces the previous "one goroutine per chunk, semaphore held while
// sleeping" model. Writes are serialized through a mutex / condition
// variable, backpressure blocks Write when the buffer exceeds
// maxBufferedPosts * maxPost bytes, and a failed POST is retried instead of
// silently dropping the packet: the server reassembles by session / seq, so
// the client must neither reorder nor drop packets.
type packetWriter struct {
	// sender transmits one packet. It is Client.postPacket in production.
	sender func(ctx context.Context, seq int64, payload []byte) error
	ctx    context.Context

	maxPost     int
	interval    time.Duration
	maxBuffered int

	mu       sync.Mutex
	cond     *sync.Cond
	buf      []byte
	seq      int64
	closed   bool
	writeErr error
	flushDue bool
	timer    *time.Timer
	lastPost time.Time
	done     chan struct{}
}

func newPacketWriter(
	sender func(ctx context.Context, seq int64, payload []byte) error,
	ctx context.Context,
	maxPost int,
	interval time.Duration,
	maxBufferedPosts int,
) *packetWriter {
	if maxPost <= 0 {
		// Xray default for scMaxEachPostBytes: 1 MiB (was 64 KiB here).
		// With the serial flusher and the 30 ms minimum interval the
		// upload ceiling rises from ~2.1 MB/s to ~34 MB/s.
		maxPost = 1 << 20
	}
	if interval <= 0 {
		// mihomo default for sc-min-posts-interval-ms.
		interval = 30 * time.Millisecond
	}
	if maxBufferedPosts <= 0 {
		// Xray default for scMaxBufferedPosts: 30 (was 16 here). This is
		// the server-side reorder-buffer depth mirrored client-side as
		// the backpressure cap (maxBufferedPosts * maxPost bytes).
		maxBufferedPosts = 30
	}
	w := &packetWriter{
		sender:      sender,
		ctx:         ctx,
		maxPost:     maxPost,
		interval:    interval,
		maxBuffered: maxBufferedPosts * maxPost,
		done:        make(chan struct{}),
	}
	w.cond = sync.NewCond(&w.mu)
	go w.run()
	// Watch the context: cancellation fails the writer so a flusher idle
	// in nextChunk (and any Writer blocked on backpressure) unblocks with
	// the real cause instead of leaking the goroutine.
	go func() {
		select {
		case <-ctx.Done():
			w.fail(ctx.Err())
		case <-w.done:
		}
	}()
	return w
}

// Write appends p to the upload buffer. When the buffer is at the cap it
// blocks until the flusher drains space (backpressure). It returns an error
// if the writer failed or is closed.
func (w *packetWriter) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	for w.writeErr == nil && !w.closed && len(w.buf) >= w.maxBuffered {
		w.cond.Wait()
	}
	if w.writeErr != nil {
		return 0, w.writeErr
	}
	if w.closed {
		return 0, io.ErrClosedPipe
	}
	w.buf = append(w.buf, p...)
	if len(w.buf) >= w.maxPost {
		w.cond.Broadcast()
	} else if w.timer == nil {
		w.startFlushTimerLocked()
	} else {
		w.cond.Broadcast()
	}
	return len(p), nil
}

// Close flushes any buffered remainder, waits for the flusher to finish, and
// returns the first send error, if any. A cancelled context is reported even
// if the watcher had not recorded it yet (closes the race between cancel
// and Close).
func (w *packetWriter) Close() error {
	w.mu.Lock()
	if w.closed {
		w.mu.Unlock()
		return nil
	}
	w.closed = true
	if w.timer != nil {
		w.timer.Stop()
		w.timer = nil
	}
	w.flushDue = true
	w.cond.Broadcast()
	w.mu.Unlock()
	<-w.done
	w.mu.Lock()
	err := w.writeErr
	w.mu.Unlock()
	if err == nil {
		err = w.ctx.Err()
	}
	return err
}

// fail records the first error and wakes all waiters. Used when the context
// is cancelled.
func (w *packetWriter) fail(err error) {
	if err == nil {
		return
	}
	w.mu.Lock()
	if w.writeErr == nil {
		w.writeErr = err
	}
	w.cond.Broadcast()
	w.mu.Unlock()
}

// startFlushTimerLocked arms a timer that marks the buffer due for flush.
// The caller must hold w.mu.
func (w *packetWriter) startFlushTimerLocked() {
	if w.timer != nil {
		return
	}
	w.timer = time.AfterFunc(w.interval, func() {
		w.mu.Lock()
		w.timer = nil
		w.flushDue = true
		w.cond.Broadcast()
		w.mu.Unlock()
	})
}

// nextChunk blocks until a chunk is ready to send. It returns ok=false when
// the writer is closed or failed with nothing left to send.
func (w *packetWriter) nextChunk() ([]byte, int64, bool) {
	w.mu.Lock()
	defer w.mu.Unlock()
	for {
		if w.writeErr != nil {
			return nil, 0, false
		}
		if len(w.buf) == 0 {
			if w.closed {
				return nil, 0, false
			}
			w.cond.Wait()
			continue
		}
		chunkSize := len(w.buf)
		if chunkSize > w.maxPost {
			chunkSize = w.maxPost
		}
		if chunkSize < w.maxPost && !w.flushDue && !w.closed {
			// Partial buffer: wait for more data or the flush timer.
			w.cond.Wait()
			continue
		}
		chunk := make([]byte, chunkSize)
		copy(chunk, w.buf[:chunkSize])
		w.buf = append(w.buf[:0], w.buf[chunkSize:]...)
		w.flushDue = false
		seqNo := w.seq
		w.seq++
		return chunk, seqNo, true
	}
}

// sendWithRetry transmits one packet, retrying transient failures instead of
// dropping the sequence number. It gives up after three attempts or when the
// context is cancelled.
func (w *packetWriter) sendWithRetry(seqNo int64, payload []byte) error {
	const maxAttempts = 3
	var err error
	for attempt := 1; attempt <= maxAttempts; attempt++ {
		err = w.sender(w.ctx, seqNo, payload)
		if err == nil {
			return nil
		}
		if w.ctx.Err() != nil {
			return w.ctx.Err()
		}
		if attempt < maxAttempts {
			select {
			case <-time.After(time.Duration(attempt) * 100 * time.Millisecond):
			case <-w.ctx.Done():
				return w.ctx.Err()
			}
		}
	}
	return err
}

// run is the single flusher goroutine. It sends packets strictly in seq
// order, enforcing the minimum interval between POSTs.
//
// Xray overlaps packet POSTs (it reads/splits and sends concurrently), but
// this writer stays serial on purpose: overlapping senders would need
// in-flight accounting to keep backpressure, Close/flush and the 3-retry
// path correct, and there is no local Go toolchain to test the rewrite
// against — CI only compiles. The size raise above (64 KiB -> 1 MiB per
// POST) already lifts the serial ceiling to ~34 MB/s, far above the
// throughputs this client has ever needed.
func (w *packetWriter) run() {
	defer close(w.done)
	for {
		chunk, seqNo, ok := w.nextChunk()
		if !ok {
			return
		}
		if !w.lastPost.IsZero() && w.interval > 0 {
			if wait := time.Until(w.lastPost.Add(w.interval)); wait > 0 {
				select {
				case <-time.After(wait):
				case <-w.ctx.Done():
					w.fail(w.ctx.Err())
					return
				}
			}
		}
		if err := w.sendWithRetry(seqNo, chunk); err != nil {
			w.fail(err)
			return
		}
		w.mu.Lock()
		w.lastPost = time.Now()
		if len(w.buf) > 0 && w.timer == nil {
			w.startFlushTimerLocked()
		}
		w.cond.Broadcast()
		w.mu.Unlock()
	}
}
