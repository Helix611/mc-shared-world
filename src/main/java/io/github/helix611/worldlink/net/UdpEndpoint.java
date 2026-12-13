package io.github.helix611.worldlink.net;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * One UDP socket shared by all sessions of a host or guest. The same socket is used to learn the public
 * address over STUN, so the address in the code is exactly the one the NAT opened.
 */
public final class UdpEndpoint implements AutoCloseable {
	static final byte MAGIC = 'W';
	static final int HEADER = 10;

	private static final String[][] STUN_SERVERS = {
			{"stun.l.google.com", "19302"},
			{"stun.cloudflare.com", "3478"},
			{"stun.nextcloud.com", "3478"},
	};

	private final DatagramSocket socket;
	final Map<Long, Session> sessions = new ConcurrentHashMap<>();
	private volatile boolean closed;
	/** The STUN server that told us our public address; pinged so the NAT keeps that mapping. */
	private volatile InetSocketAddress keepAliveServer;
	/** For tests only: share of outgoing packets to drop on purpose. */
	volatile double dropRate;

	public UdpEndpoint() throws SocketException {
		socket = openSocket();
		socket.setReceiveBufferSize(4 << 20);
		socket.setSendBufferSize(4 << 20);
	}

	/**
	 * Picks a port below 50000. Windows hands out 49152-65535 by itself, and DPI bypass tools such as zapret
	 * rewrite UDP on 50000-65535 (the Discord voice range), which breaks hole punching.
	 */
	private static DatagramSocket openSocket() throws SocketException {
		for (int i = 0; i < 20; i++) {
			int port = java.util.concurrent.ThreadLocalRandom.current().nextInt(20000, 49000);
			try {
				return new DatagramSocket(port);
			} catch (SocketException busy) {
				// taken, try another one
			}
		}
		return new DatagramSocket(0);
	}

	/**
	 * Addresses where peers might reach this socket: local network ones and the public ones seen by STUN.
	 * Call before {@link #start()}, while nobody else reads the socket.
	 */
	public List<InetSocketAddress> gatherCandidates() {
		int port = socket.getLocalPort();
		Set<InetSocketAddress> out = new LinkedHashSet<>();
		InetSocketAddress v4 = stun(Inet4Address.class);
		if (v4 != null) {
			out.add(v4);
		}
		InetSocketAddress v6 = stun(Inet6Address.class);
		if (v6 != null) {
			out.add(v6);
		}
		List<InetAddress> lan = new ArrayList<>();
		List<InetAddress> v6Local = new ArrayList<>();
		NetworkDiagnostics.localAddresses(lan, v6Local);
		for (InetAddress a : lan) {
			out.add(new InetSocketAddress(a, port));
		}
		for (InetAddress a : v6Local) {
			out.add(new InetSocketAddress(a, port));
		}
		return new ArrayList<>(out);
	}

	private InetSocketAddress stun(Class<? extends InetAddress> family) {
		for (String[] s : STUN_SERVERS) {
			try {
				for (InetAddress ip : InetAddress.getAllByName(s[0])) {
					if (family.isInstance(ip)) {
						InetSocketAddress server = new InetSocketAddress(ip, Integer.parseInt(s[1]));
						InetSocketAddress mapped = StunClient.query(socket, server, 2, 500);
						if (family.isInstance(mapped.getAddress())) {
							if (family == Inet4Address.class) {
								keepAliveServer = server;
							}
							return mapped;
						}
					}
				}
			} catch (Exception e) {
				// try the next server
			}
		}
		return null;
	}

	public void start() {
		Thread.ofPlatform().daemon().name("worldlink-udp-recv").start(this::receiveLoop);
		Thread.ofPlatform().daemon().name("worldlink-udp-tick").start(this::tickLoop);
	}

	void add(Session s) {
		sessions.put(s.id, s);
	}

	void send(ByteBuffer packet, InetSocketAddress to) {
		if (closed || to == null) {
			return;
		}
		if (dropRate > 0 && ThreadLocalRandom.current().nextDouble() < dropRate) {
			return;
		}
		try {
			socket.send(new DatagramPacket(packet.array(), packet.position(), to));
		} catch (IOException e) {
			// an unreachable candidate address; the others may still work
		}
	}

	private void receiveLoop() {
		byte[] buf = new byte[2048];
		while (!closed) {
			DatagramPacket p = new DatagramPacket(buf, buf.length);
			try {
				socket.receive(p);
			} catch (IOException e) {
				if (closed) {
					return;
				}
				continue;
			}
			if (p.getLength() < HEADER || buf[0] != MAGIC) {
				continue;
			}
			ByteBuffer b = ByteBuffer.wrap(buf, 0, p.getLength());
			b.position(1);
			byte type = b.get();
			Session s = sessions.get(b.getLong());
			if (s != null) {
				try {
					s.onPacket(type, b, (InetSocketAddress) p.getSocketAddress());
				} catch (RuntimeException e) {
					// a malformed packet must not stop the loop
				}
			}
		}
	}

	private void tickLoop() {
		long lastKeepAlive = System.nanoTime();
		while (!closed) {
			long now = System.nanoTime();
			if (keepAliveServer != null && now - lastKeepAlive > 15_000_000_000L) {
				lastKeepAlive = now;
				try {
					socket.send(StunClient.request(keepAliveServer));
				} catch (IOException e) {
					// try again next time
				}
			}
			for (Session s : sessions.values()) {
				s.tick(now);
			}
			try {
				Thread.sleep(10);
			} catch (InterruptedException e) {
				return;
			}
		}
	}

	public boolean isClosed() {
		return closed;
	}

	@Override
	public void close() {
		closed = true;
		for (Session s : sessions.values()) {
			s.close("closed");
		}
		socket.close();
	}
}
