package io.github.helix611.worldlink.net;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** The host's side: hands out its code and lets in guests whose reply codes it accepted. */
public final class TunnelHost implements AutoCloseable {
	private static final long PUNCH_TIMEOUT_MS = 60_000;

	private final UdpEndpoint endpoint;
	private final int targetPort;
	private final String code;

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

	/** The code to send to friends. */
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
		endpoint.close();
	}
}
