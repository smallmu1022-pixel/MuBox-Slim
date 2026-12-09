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
// buffer; a flusher goroutine turns full chunks (or a flush timer expiry)
// into POST packets, one sequence number at a time.
//
// Dispatch is in seq order but sending overlaps (G3, Xray parity): each
// packet is handed to its own goroutine, so a slow POST no longer stalls
// the packets behind it. The server reassembles by session / seq, so
// completion order is irrelevant; dispatch order is kept by launching one
// goroutine at a time and waiting for its start acknowledgement before
// launching the next. In-flight packets are bounded by a semaphore
// (maxInFlight, one slot per buffered post, default 30) and share the byte
// backpressure budget with the buffer: Write blocks while buffered +
// in-flight bytes reach maxBufferedPosts * maxPost. A failed POST is
// retried instead of silently dropping the packet: the server reassembles
// by session / seq, so the client must neither reorder nor drop packets.
type packetWriter struct {
	// sender transmits one packet. It is Client.postPacket in production.
	sender func(ctx context.Context, seq int64, payload []byte) error
	ctx    context.Context

	maxPost     int
	interval    time.Duration
	maxBuffered int
	// maxInFlight caps concurrent POSTs (packet count). It mirrors
	// scMaxBufferedPosts — the server-side reorder-buffer depth — so the
	// client never has more packets in flight than the server can
	// reorder. No separate constant: the reorder buffer is the natural
	// bound, and reusing it keeps one number for the whole upload path.
	maxInFlight int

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

	// slots is the in-flight semaphore (one token per in-flight packet).
	slots chan struct{}
	// wg tracks in-flight send goroutines; run waits for it before
	// closing done, so Close never returns while a POST is still running.
	wg sync.WaitGroup
	// inflightBytes counts payload bytes dispatched but not yet sent
	// (finished or failed). It shares the backpressure budget with buf.
	inflightBytes int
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
		// Overlapping POSTs remove the old serial ceiling (one 1 MiB
		// POST per 30 ms interval, ~34 MB/s); the 1 MiB size still
		// caps per-request overhead and memory.
		maxPost = 1 << 20
	}
	if interval <= 0 {
		// mihomo default for sc-min-posts-interval-ms.
		interval = 30 * time.Millisecond
	}
	if maxBufferedPosts <= 0 {
		// Xray default for scMaxBufferedPosts: 30 (was 16 here). This is
		// the server-side reorder-buffer depth mirrored client-side as
		// the backpressure cap (maxBufferedPosts * maxPost bytes) and
		// as the in-flight packet cap (maxInFlight).
		maxBufferedPosts = 30
	}
	w := &packetWriter{
		sender:      sender,
		ctx:         ctx,
		maxPost:     maxPost,
		interval:    interval,
		maxBuffered: maxBufferedPosts * maxPost,
		maxInFlight: maxBufferedPosts,
		done:        make(chan struct{}),
	}
	w.slots = make(chan struct{}, w.maxInFlight)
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

// Write appends p to the upload buffer. When buffered + in-flight bytes
// reach the cap it blocks until a POST completes (backpressure). It returns
// an error if the writer failed or is closed.
func (w *packetWriter) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	for w.writeErr == nil && !w.closed && len(w.buf)+w.inflightBytes >= w.maxBuffered {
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

// Close flushes any buffered remainder, waits for the flusher and every
// in-flight packet to finish, and returns the first send error, if any. A
// cancelled context is reported even if the watcher had not recorded it
// yet (closes the race between cancel and Close).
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
// the writer is closed or failed with nothing left to send. Taking a chunk
// moves its bytes from the buffer to the in-flight charge atomically (same
// critical section), so a Write blocked on backpressure can never observe
// the bytes in neither bucket and over-admit.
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
		w.inflightBytes += chunkSize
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

// sendPacket transmits one packet in its own goroutine, retrying transient
// failures (sendWithRetry, 3 attempts — stricter than Xray, which drops
// the whole connection on a packet error). The start acknowledgement is
// sent before the sender call so the flusher can launch the next packet
// in seq order. On final failure it fails the writer (first error wins);
// packets already in flight finish on their own and their errors are
// ignored once the writer has failed. The deferred cleanup releases the
// in-flight slot and byte charge and wakes Write waiters blocked on
// backpressure.
func (w *packetWriter) sendPacket(seqNo int64, payload []byte, started chan struct{}) {
	close(started)
	defer func() {
		w.mu.Lock()
		w.inflightBytes -= len(payload)
		w.cond.Broadcast()
		w.mu.Unlock()
		<-w.slots
		w.wg.Done()
	}()
	if err := w.sendWithRetry(seqNo, payload); err != nil {
		w.fail(err)
	}
}

// run is the flusher goroutine. It takes chunks in seq order, enforces the
// minimum interval between POST initiations, and hands each packet to its
// own goroutine, so POSTs overlap like Xray's (dialer.go: one goroutine
// per packet, only WroteRequest awaited).
//
// Dispatch order is seq order: packets are launched one at a time and the
// flusher waits for each goroutine's start acknowledgement before taking
// the next packet, so a later packet cannot be initiated before an
// earlier one. Strictly, the acknowledgement is sent just before the
// sender call, so initiation order rests on launch order plus that
// handshake — with an opaque synchronous sender there is no hook (such
// as WroteRequest) to prove the request left before the next launch.
// The server reorders by seq, so even a scheduling inversion could not
// corrupt the stream.
//
// run only returns after every in-flight packet has finished (wg.Wait),
// so Close — which waits on done — never returns while a POST is still
// running, and no packet is dropped on flush.
func (w *packetWriter) run() {
	defer func() {
		w.wg.Wait()
		close(w.done)
	}()
	for {
		// Backpressure: wait for a free in-flight slot before taking
		// the next packet, so a full flight stalls the flusher
		// instead of growing an unbounded dispatch queue. The wait
		// also ends on context cancellation (the watcher fails the
		// writer too, but the select keeps this from stalling Close
		// if the failing goroutine's slot release is not enough —
		// e.g. the failure came from the watcher itself).
		select {
		case w.slots <- struct{}{}:
		case <-w.ctx.Done():
			w.fail(w.ctx.Err())
			return
		}
		chunk, seqNo, ok := w.nextChunk()
		if !ok {
			<-w.slots
			return
		}
		// Minimum interval between POST initiations (Xray
		// scMinPostsIntervalMs). The slot is held across the wait:
		// at most one interval of head-of-line delay per packet,
		// and the bytes stay charged so backpressure is exact.
		if !w.lastPost.IsZero() && w.interval > 0 {
			if wait := time.Until(w.lastPost.Add(w.interval)); wait > 0 {
				select {
				case <-time.After(wait):
				case <-w.ctx.Done():
					w.mu.Lock()
					w.inflightBytes -= len(chunk)
					w.cond.Broadcast()
					w.mu.Unlock()
					<-w.slots
					w.fail(w.ctx.Err())
					return
				}
			}
		}
		// A packet may have failed while this one was being prepared:
		// launch nothing new after the first failure (the same "no
		// further packets" rule the serial flusher had).
		w.mu.Lock()
		failed := w.writeErr != nil
		if !failed {
			w.lastPost = time.Now()
		} else {
			w.inflightBytes -= len(chunk)
			w.cond.Broadcast()
		}
		w.mu.Unlock()
		if failed {
			<-w.slots
			return
		}
		started := make(chan struct{})
		w.wg.Add(1)
		go w.sendPacket(seqNo, chunk, started)
		select {
		case <-started:
		case <-w.ctx.Done():
			// The goroutine always acknowledges as its first step,
			// so this only fires if it has not been scheduled yet;
			// it will still acknowledge (close needs no receiver)
			// and its sender will fail fast on the cancelled ctx.
		}
	}
}
