package io.github.helix611.worldlink.net;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The guest's side: connects to the host from a code and offers a local port. Minecraft connects to that
 * port as to an ordinary server, and every byte goes straight to the host.
 */
public final class TunnelGuest implements AutoCloseable {
	/** Long enough for the friend to copy the reply code and send it back by hand. */
	private static final long PUNCH_TIMEOUT_MS = 5 * 60_000;
	private static final long ROOM_PUNCH_TIMEOUT_MS = 30_000;

	private final UdpEndpoint endpoint;
	private final Session session;
	private final ServerSocket local;
	private final String replyCode;

	private TunnelGuest(UdpEndpoint endpoint, Session session, ServerSocket local, String replyCode) {
		this.endpoint = endpoint;
		this.session = session;
		this.local = local;
		this.replyCode = replyCode;
	}

	/** Reads the host's code, opens the socket and starts knocking. Takes a second or two. */
	public static TunnelGuest start(String hostCode) throws IOException {
		List<InetSocketAddress> hostCandidates = Codes.parseHost(hostCode);
		UdpEndpoint ep = new UdpEndpoint();
		ServerSocket local = null;
		try {
			List<InetSocketAddress> mine = ep.gatherCandidates();
			long id = new SecureRandom().nextLong();
			Session s = new Session(ep, id, Session.Role.GUEST, hostCandidates, 0);
			ep.add(s);
			ep.start();
			s.startPunching(PUNCH_TIMEOUT_MS);
			local = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
			return serve(ep, s, local, Codes.guest(id, mine));
		} catch (IOException | RuntimeException e) {
			if (local != null) {
				local.close();
			}
			ep.close();
			throw e;
		}
	}

	/**
	 * Joins by the world's permanent code: leaves our addresses at the meeting point, waits for the host to
	 * answer with theirs, then connects directly.
	 */
	public static TunnelGuest join(Room room, String playerName) throws IOException {
		UdpEndpoint ep = new UdpEndpoint();
		ServerSocket local = null;
		try {
			List<InetSocketAddress> mine = ep.gatherCandidates();
			long id = new SecureRandom().nextLong();
			String reply = Codes.guest(id, mine);
			List<InetSocketAddress> hostCandidates = askHost(room, id, reply + "\n" + playerName);
			Session s = new Session(ep, id, Session.Role.GUEST, hostCandidates, 0);
			ep.add(s);
			ep.start();
			s.startPunching(ROOM_PUNCH_TIMEOUT_MS);
			local = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
			return serve(ep, s, local, reply);
		} catch (IOException | RuntimeException e) {
			if (local != null) {
				local.close();
			}
			ep.close();
			throw e;
		}
	}

	private static List<InetSocketAddress> askHost(Room room, long id, String request) throws IOException {
		CompletableFuture<String> answer = new CompletableFuture<>();
		String answerTopic = room.answerTopic(id);
		try (Signal signal = Signal.open(answerTopic, (topic, data) -> {
			String message = room.open(topic, data);
			if (message != null) {
				answer.complete(message);
			}
		})) {
			String joinTopic = room.joinTopic();
			for (int attempt = 0; attempt < 10; attempt++) {
				signal.publish(joinTopic, room.seal(joinTopic, request));
				try {
					return Codes.parseHost(answer.get(1200, TimeUnit.MILLISECONDS));
				} catch (TimeoutException e) {
					// ask again
				} catch (InterruptedException | ExecutionException e) {
					throw new IOException(e);
				}
			}
		}
		throw new IOException("Хост не отвечает. Проверь, что друг в мире и написал /worldlink host");
	}

	private static TunnelGuest serve(UdpEndpoint ep, Session s, ServerSocket local, String replyCode) {
		TunnelGuest g = new TunnelGuest(ep, s, local, replyCode);
		Thread.ofPlatform().daemon().name("worldlink-guest-accept").start(g::acceptLoop);
		s.closedFuture.thenRun(g::close);
		return g;
	}

	private void acceptLoop() {
		while (!local.isClosed()) {
			try {
				Socket s = local.accept();
				s.setTcpNoDelay(true);
				session.openStream(s);
			} catch (IOException e) {
				return;
			}
		}
	}

	/** The code the friend sends back to the host. */
	public String replyCode() {
		return replyCode;
	}

	/** Completes when the host answers directly, or fails if it never does. */
	public CompletableFuture<InetSocketAddress> connected() {
		return session.connected;
	}

	/** Completes with the reason when the link is gone. */
	public CompletableFuture<String> closed() {
		return session.closedFuture;
	}

	/** The port on 127.0.0.1 that Minecraft should connect to. */
	public int localPort() {
		return local.getLocalPort();
	}

	/** For debugging: the state of every stream. */
	String debugState() {
		StringBuilder sb = new StringBuilder();
		for (Stream st : session.streams.values()) {
			sb.append("  guest ").append(st.debugState()).append('\n');
		}
		return sb.toString();
	}

	/** For tests only. */
	void setDropRate(double rate) {
		endpoint.dropRate = rate;
	}

	@Override
	public void close() {
		try {
			local.close();
		} catch (IOException ignored) {
			// already closed
		}
		session.close("closed");
		endpoint.close();
	}
}
