package io.github.helix611.worldlink.net;

import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A direct link between one host and one guest. Both sides send punch packets to every address of the
 * other at the same time; that opens both NATs, and the first address that answers carries the game.
 * Inside the link, each Minecraft TCP connection becomes a {@link Stream}.
 */
final class Session {
	static final byte PUNCH = 1;
	static final byte PUNCH_ACK = 2;
	static final byte KEEPALIVE = 3;
	static final byte DATA = 16;
	static final byte ACK = 17;
	static final byte RESET = 18;

	private static final long PUNCH_EVERY = 100_000_000L;
	private static final long KEEPALIVE_EVERY = 2_000_000_000L;
	private static final long DEAD_AFTER = 30_000_000_000L;
	private static final long UPGRADE_WINDOW = 2_000_000_000L;
	private static final int MAX_PRIORITY = 4;

	enum Role { HOST, GUEST }

	final UdpEndpoint endpoint;
	final long id;
	final Role role;
	private final List<InetSocketAddress> remoteCandidates;
	/** Host only: the local port of the open Minecraft world. */
	private final int targetPort;

	private volatile InetSocketAddress peer;
	private volatile int peerPriority;
	private volatile long lastHeard = System.nanoTime();
	private volatile long punchUntil;
	private long lastPunch;
	private volatile long upgradeUntil;
	private long lastKeepalive;
	private volatile boolean closed;

	final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
	private final AtomicInteger nextStreamId = new AtomicInteger();
	/** Ids of closed streams, so a late packet does not open them again. */
	final Set<Integer> finishedStreams = ConcurrentHashMap.newKeySet();

	final CompletableFuture<InetSocketAddress> connected = new CompletableFuture<>();
	final CompletableFuture<String> closedFuture = new CompletableFuture<>();

	Session(UdpEndpoint endpoint, long id, Role role, List<InetSocketAddress> remoteCandidates, int targetPort) {
		this.endpoint = endpoint;
		this.id = id;
		this.role = role;
		this.remoteCandidates = List.copyOf(remoteCandidates);
		this.targetPort = targetPort;
	}

	void startPunching(long timeoutMs) {
		punchUntil = System.nanoTime() + timeoutMs * 1_000_000L;
	}

	InetSocketAddress peer() {
		return peer;
	}

	void tick(long now) {
		if (closed) {
			return;
		}
		if (peer == null) {
			if (punchUntil == 0) {
				return;
			}
			if (now - punchUntil > 0) {
				close("Не удалось установить прямое соединение");
				return;
			}
			if (now - lastPunch >= PUNCH_EVERY) {
				lastPunch = now;
				for (InetSocketAddress c : remoteCandidates) {
					endpoint.send(header(PUNCH, 0), c);
				}
			}
			return;
		}
		if (now - upgradeUntil < 0 && peerPriority < MAX_PRIORITY && now - lastPunch >= PUNCH_EVERY) {
			// keep knocking on better paths for a moment: the first answer is not always the best one
			lastPunch = now;
			for (InetSocketAddress c : remoteCandidates) {
				if (priority(c) > peerPriority) {
					endpoint.send(header(PUNCH, 0), c);
				}
			}
		}
		if (now - lastHeard > DEAD_AFTER) {
			close("Связь с другим игроком пропала");
			return;
		}
		if (now - lastKeepalive >= KEEPALIVE_EVERY) {
			lastKeepalive = now;
			send(header(KEEPALIVE, 0));
		}
		for (Stream s : streams.values()) {
			s.tick(now);
		}
	}

	void onPacket(byte type, ByteBuffer b, InetSocketAddress from) {
		if (closed) {
			return;
		}
		lastHeard = System.nanoTime();
		if (type != PUNCH && peer != null && priority(from) > peerPriority) {
			// the other side reaches us over a better path: answer over it too
			choosePath(from);
		}
		switch (type) {
			case PUNCH -> endpoint.send(header(PUNCH_ACK, 0), from);
			case PUNCH_ACK -> choosePath(from);
			case KEEPALIVE -> {
			}
			case DATA -> {
				usePathIfNone(from);
				int streamId = b.getShort() & 0xFFFF;
				int seq = b.getInt();
				byte[] payload = new byte[b.remaining()];
				b.get(payload);
				Stream s = streamFor(streamId);
				if (s != null) {
					s.onData(seq, payload);
				} else {
					sendReset(streamId);
				}
			}
			case ACK -> {
				int streamId = b.getShort() & 0xFFFF;
				Stream s = streams.get(streamId);
				if (s != null) {
					s.onAck(b.getInt(), b.getLong());
				}
			}
			case RESET -> {
				Stream s = streams.get(b.getShort() & 0xFFFF);
				if (s != null) {
					s.close();
				}
			}
			default -> {
			}
		}
	}

	/** Keeps the best path that has answered: same machine, then local network, then IPv6, then the internet. */
	private synchronized void choosePath(InetSocketAddress from) {
		int priority = priority(from);
		if (peer == null) {
			upgradeUntil = System.nanoTime() + UPGRADE_WINDOW;
		}
		if (peer == null || priority > peerPriority) {
			peer = from;
			peerPriority = priority;
		}
		connected.complete(peer);
	}

	private synchronized void usePathIfNone(InetSocketAddress from) {
		if (peer == null) {
			choosePath(from);
		}
	}

	static int priority(InetSocketAddress a) {
		if (a.getAddress().isLoopbackAddress()) {
			return 4;
		}
		if (a.getAddress().isSiteLocalAddress() || a.getAddress().isLinkLocalAddress()) {
			return 3;
		}
		return a.getAddress() instanceof Inet6Address ? 2 : 1;
	}

	private Stream streamFor(int streamId) {
		Stream s = streams.get(streamId);
		if (s != null || role != Role.HOST) {
			return s;
		}
		synchronized (this) {
			s = streams.get(streamId);
			if (s != null || finishedStreams.contains(streamId)) {
				return s;
			}
			CompletableFuture<Socket> tcp = CompletableFuture.supplyAsync(() -> {
				try {
					return new Socket("127.0.0.1", targetPort);
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
			}, r -> Thread.ofPlatform().daemon().name("worldlink-connect").start(r));
			s = new Stream(this, streamId, tcp);
			streams.put(streamId, s);
			s.start();
			return s;
		}
	}

	/** Guest only: carries one local Minecraft connection to the host. */
	void openStream(Socket tcp) {
		int streamId = nextStreamId.getAndIncrement() & 0xFFFF;
		Stream s = new Stream(this, streamId, CompletableFuture.completedFuture(tcp));
		streams.put(streamId, s);
		s.start();
	}

	ByteBuffer header(byte type, int extra) {
		ByteBuffer b = ByteBuffer.allocate(UdpEndpoint.HEADER + extra);
		b.put(UdpEndpoint.MAGIC).put(type).putLong(id);
		return b;
	}

	void send(ByteBuffer packet) {
		endpoint.send(packet, peer);
	}

	void sendData(int streamId, int seq, byte[] payload) {
		ByteBuffer b = header(DATA, 6 + payload.length);
		b.putShort((short) streamId).putInt(seq).put(payload);
		send(b);
	}

	void sendAck(int streamId, int cumulative, long received) {
		ByteBuffer b = header(ACK, 14);
		b.putShort((short) streamId).putInt(cumulative).putLong(received);
		send(b);
	}

	void sendReset(int streamId) {
		ByteBuffer b = header(RESET, 2);
		b.putShort((short) streamId);
		send(b);
	}

	boolean isClosed() {
		return closed;
	}

	void close(String reason) {
		if (closed) {
			return;
		}
		closed = true;
		for (Stream s : streams.values()) {
			s.close();
		}
		endpoint.sessions.remove(id, this);
		connected.completeExceptionally(new TimeoutException(reason));
		closedFuture.complete(reason);
	}
}
