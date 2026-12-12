package io.github.helix611.worldlink.net;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One Minecraft TCP connection carried over UDP. Bytes are cut into numbered segments; the other side
 * acknowledges them, and lost ones are sent again, so the game sees an ordinary reliable connection.
 * The send window grows while everything arrives and halves on loss, so a slow link is not flooded.
 */
final class Stream {
	static final int MSS = 1100;
	private static final int MAX_WINDOW = 2048;
	private static final int RECEIVE_WINDOW = 4096;
	private static final int MAX_SENDS = 60;
	private static final long MIN_RTO = 30_000_000L;
	private static final long MAX_RTO = 2_000_000_000L;
	/** A zero-length segment means the sender finished writing. */
	private static final byte[] END = new byte[0];

	private static final class Segment {
		final int seq;
		final byte[] data;
		long lastSent;
		int sends;

		Segment(int seq, byte[] data) {
			this.seq = seq;
			this.data = data;
		}
	}

	private final Session session;
	final int id;
	private final CompletableFuture<Socket> tcpFuture;
	private volatile Socket tcp;
	private volatile boolean closed;

	private final Object sendLock = new Object();
	private int nextSeq;
	private final TreeMap<Integer, Segment> inflight = new TreeMap<>();
	private double window = 16;
	private double slowStartLimit = MAX_WINDOW;
	private long lastWindowCut;
	private long smoothedRtt = -1;
	private long rttVariance;
	private long rto = 300_000_000L;
	private boolean endSent;
	private boolean endAcked;

	private final Object receiveLock = new Object();
	private int expected;
	private final TreeMap<Integer, byte[]> outOfOrder = new TreeMap<>();
	private final LinkedBlockingQueue<byte[]> toTcp = new LinkedBlockingQueue<>();
	private volatile boolean endWritten;

	Stream(Session session, int id, CompletableFuture<Socket> tcpFuture) {
		this.session = session;
		this.id = id;
		this.tcpFuture = tcpFuture;
	}

	void start() {
		Thread.ofPlatform().daemon().name("worldlink-stream-out-" + id).start(this::pumpTcpToPeer);
		Thread.ofPlatform().daemon().name("worldlink-stream-in-" + id).start(this::pumpPeerToTcp);
	}

	private Socket awaitTcp() throws Exception {
		Socket s = tcpFuture.get(10, TimeUnit.SECONDS);
		tcp = s;
		if (closed) {
			s.close();
			throw new IllegalStateException("closed");
		}
		return s;
	}

	private void pumpTcpToPeer() {
		try {
			Socket s = awaitTcp();
			s.setTcpNoDelay(true);
			InputStream in = s.getInputStream();
			byte[] buf = new byte[MSS];
			int n;
			while ((n = in.read(buf)) > 0) {
				queue(Arrays.copyOf(buf, n));
			}
			queue(END);
		} catch (Exception e) {
			reset();
		}
	}

	private void pumpPeerToTcp() {
		try {
			Socket s = awaitTcp();
			OutputStream out = s.getOutputStream();
			while (true) {
				byte[] d = toTcp.take();
				if (d == END) {
					if (!closed) {
						s.shutdownOutput();
						endWritten = true;
						finishIfDone();
					}
					return;
				}
				out.write(d);
			}
		} catch (Exception e) {
			reset();
		}
	}

	/** Waits for room in the send window, then sends the segment. */
	private void queue(byte[] data) throws InterruptedException {
		Segment seg;
		synchronized (sendLock) {
			while (!closed && inflight.size() >= (int) window) {
				sendLock.wait();
			}
			if (closed) {
				throw new InterruptedException("closed");
			}
			seg = new Segment(nextSeq++, data);
			seg.lastSent = System.nanoTime();
			seg.sends = 1;
			inflight.put(seg.seq, seg);
			if (data.length == 0) {
				endSent = true;
			}
		}
		session.sendData(id, seg.seq, data);
	}

	/**
	 * Everything below {@code cumulative} arrived, plus each {@code cumulative + 1 + i} whose bit i is set.
	 */
	void onAck(int cumulative, long received) {
		long now = System.nanoTime();
		synchronized (sendLock) {
			int acked = 0;
			Iterator<Map.Entry<Integer, Segment>> it = inflight.headMap(cumulative).entrySet().iterator();
			while (it.hasNext()) {
				sampleRtt(it.next().getValue(), now);
				it.remove();
				acked++;
			}
			for (int i = 0; i < 64 && received != 0; i++) {
				if ((received >>> i & 1) != 0) {
					Segment s = inflight.remove(cumulative + 1 + i);
					if (s != null) {
						sampleRtt(s, now);
						acked++;
					}
				}
			}
			for (int i = 0; i < acked; i++) {
				window += window < slowStartLimit ? 1 : 1 / window;
			}
			window = Math.min(window, MAX_WINDOW);
			if (endSent && inflight.isEmpty()) {
				endAcked = true;
			}
			sendLock.notifyAll();
		}
		finishIfDone();
	}

	private void sampleRtt(Segment s, long now) {
		if (s.sends != 1) {
			return;
		}
		long rtt = now - s.lastSent;
		if (smoothedRtt < 0) {
			smoothedRtt = rtt;
			rttVariance = rtt / 2;
		} else {
			rttVariance = (3 * rttVariance + Math.abs(smoothedRtt - rtt)) / 4;
			smoothedRtt = (7 * smoothedRtt + rtt) / 8;
		}
		rto = Math.clamp(smoothedRtt + 4 * rttVariance, MIN_RTO, MAX_RTO);
	}

	/** Sends again whatever has waited too long for an acknowledgement. */
	void tick(long now) {
		List<Segment> resend = new ArrayList<>();
		boolean giveUp = false;
		synchronized (sendLock) {
			int budget = Math.max(4, (int) window);
			for (Segment s : inflight.values()) {
				long timeout = Math.min(rto << Math.min(s.sends - 1, 4), MAX_RTO);
				if (now - s.lastSent > timeout) {
					if (s.sends >= MAX_SENDS) {
						giveUp = true;
						break;
					}
					s.lastSent = now;
					s.sends++;
					resend.add(s);
					if (--budget == 0) {
						break;
					}
				}
			}
			if (!resend.isEmpty() && now - lastWindowCut > Math.max(smoothedRtt, MIN_RTO)) {
				slowStartLimit = Math.max(window / 2, 4);
				window = slowStartLimit;
				lastWindowCut = now;
			}
		}
		if (giveUp) {
			reset();
			return;
		}
		for (Segment s : resend) {
			session.sendData(id, s.seq, s.data);
		}
	}

	void onData(int seq, byte[] payload) {
		int cumulative;
		long received = 0;
		synchronized (receiveLock) {
			if (seq - expected >= 0 && seq - expected < RECEIVE_WINDOW) {
				if (seq == expected) {
					deliver(payload);
					expected++;
					byte[] next;
					while ((next = outOfOrder.remove(expected)) != null) {
						deliver(next);
						expected++;
					}
				} else {
					outOfOrder.putIfAbsent(seq, payload);
				}
			}
			cumulative = expected;
			for (int key : outOfOrder.subMap(expected + 1, expected + 65).keySet()) {
				received |= 1L << (key - expected - 1);
			}
		}
		session.sendAck(id, cumulative, received);
	}

	private void deliver(byte[] payload) {
		toTcp.add(payload.length == 0 ? END : payload);
	}

	private void finishIfDone() {
		boolean done;
		synchronized (sendLock) {
			done = endAcked && endWritten;
		}
		if (done) {
			close();
		}
	}

	private void reset() {
		if (!closed) {
			session.sendReset(id);
			close();
		}
	}

	/** One line of internal state, for debugging. */
	String debugState() {
		synchronized (sendLock) {
			synchronized (receiveLock) {
				return String.format("stream %d: next=%d inflight=%d window=%.0f rto=%dms srtt=%dms | expected=%d ooo=%d toTcp=%d endSent=%b endAcked=%b endWritten=%b",
						id, nextSeq, inflight.size(), window, rto / 1_000_000, smoothedRtt / 1_000_000, expected,
						outOfOrder.size(), toTcp.size(), endSent, endAcked, endWritten);
			}
		}
	}

	void close() {
		if (closed) {
			return;
		}
		closed = true;
		synchronized (sendLock) {
			sendLock.notifyAll();
		}
		toTcp.add(END);
		Socket s = tcp;
		if (s != null) {
			try {
				s.close();
			} catch (Exception ignored) {
				// already closed
			}
		}
		tcpFuture.thenAccept(sock -> {
			try {
				sock.close();
			} catch (Exception ignored) {
				// already closed
			}
		});
		session.finishedStreams.add(id);
		session.streams.remove(id, this);
	}
}
