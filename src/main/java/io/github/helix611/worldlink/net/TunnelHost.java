package io.github.helix611.worldlink.net;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/** The host's side: lets in guests who know the world code, or whose reply codes it accepted by hand. */
public final class TunnelHost implements AutoCloseable {
	private static final long PUNCH_TIMEOUT_MS = 60_000;

	private final UdpEndpoint endpoint;
	private final int targetPort;
	private final String code;
	private final Set<Long> answered = ConcurrentHashMap.newKeySet();
	private volatile Signal signal;

	private TunnelHost(UdpEndpoint endpoint, int targetPort, String code) {
		this.endpoint = endpoint;
		this.targetPort = targetPort;
		this.code = code;
	}

	/** Opens the UDP socket and learns its addresses; takes a second or two. */
	public static TunnelHost start(int targetPort) throws IOException {
		UdpEndpoint ep = new UdpEndpoint();
		List<InetSocketAddress> candidates = ep.gatherCandidates();
		if (candidates.isEmpty()) {
			ep.close();
			throw new IOException("Не нашлось ни одного сетевого адреса");
		}
		ep.start();
		return new TunnelHost(ep, targetPort, Codes.host(candidates));
	}

	/**
	 * Waits at the world's meeting point for friends. {@code onGuest} gets each friend's name and the link
	 * being set up with them.
	 */
	public void openRoom(Room room, BiConsumer<String, CompletableFuture<InetSocketAddress>> onGuest) throws IOException {
		signal = Signal.open(room.joinTopic(), (topic, data) -> {
			String message = room.open(topic, data);
			if (message == null) {
				return;
			}
			String[] parts = message.split("\n", 2);
			long id = Codes.parseGuest(parts[0]).sessionId();
			// the same request arrives once per broker and is repeated until answered
			boolean first = answered.add(id);
			CompletableFuture<InetSocketAddress> link = first ? accept(parts[0]) : null;
			Signal s = signal;
			if (s != null) {
				String reply = room.answerTopic(id);
				s.publish(reply, room.seal(reply, code));
			}
			if (first) {
				onGuest.accept(parts.length > 1 ? cleanName(parts[1]) : "?", link);
			}
		});
		if (endpoint.isClosed()) {
			signal.close();
		}
	}

	private static String cleanName(String name) {
		String s = name.replaceAll("[^A-Za-z0-9_]", "");
		return s.isEmpty() ? "?" : s.substring(0, Math.min(s.length(), 16));
	}

	/** The one-time code for the manual exchange. */
	public String code() {
		return code;
	}

	/**
	 * Starts punching towards the guest who sent {@code guestCode}.
	 * Completes with the address the link uses, or fails if no direct path was found.
	 */
	public CompletableFuture<InetSocketAddress> accept(String guestCode) {
		Codes.GuestReply reply = Codes.parseGuest(guestCode);
		Session s = new Session(endpoint, reply.sessionId(), Session.Role.HOST, reply.candidates(), targetPort);
		Session old = endpoint.sessions.get(s.id);
		if (old != null) {
			old.close("replaced");
		}
		endpoint.add(s);
		s.startPunching(PUNCH_TIMEOUT_MS);
		return s.connected;
	}

	public int guestCount() {
		return (int) endpoint.sessions.values().stream().filter(s -> s.peer() != null).count();
	}

	/** For debugging: the state of every stream. */
	String debugState() {
		StringBuilder sb = new StringBuilder();
		for (Session s : endpoint.sessions.values()) {
			for (Stream st : s.streams.values()) {
				sb.append("  host ").append(st.debugState()).append('\n');
			}
		}
		return sb.toString();
	}

	/** For tests only. */
	void setDropRate(double rate) {
		endpoint.dropRate = rate;
	}

	@Override
	public void close() {
		Signal s = signal;
		if (s != null) {
			s.close();
		}
		endpoint.close();
	}
}
