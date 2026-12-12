package io.github.helix611.worldlink.net;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * The codes players pass to each other: where to reach the host, and the guest's reply.
 * A code is a short list of addresses, packed and written in URL-safe Base64.
 */
public final class Codes {
	private static final byte VERSION = 1;
	private static final String HOST_PREFIX = "WLH-";
	private static final String GUEST_PREFIX = "WLG-";
	private static final int MAX_CANDIDATES = 16;

	/** A decoded guest reply: the session id it chose and the addresses it can be reached at. */
	public record GuestReply(long sessionId, List<InetSocketAddress> candidates) {
	}

	private Codes() {
	}

	public static String host(List<InetSocketAddress> candidates) {
		ByteBuffer b = ByteBuffer.allocate(2 + 1 + MAX_CANDIDATES * 19);
		b.put(VERSION).put((byte) 'H');
		putCandidates(b, candidates);
		return HOST_PREFIX + encode(b);
	}

	public static String guest(long sessionId, List<InetSocketAddress> candidates) {
		ByteBuffer b = ByteBuffer.allocate(2 + 8 + 1 + MAX_CANDIDATES * 19);
		b.put(VERSION).put((byte) 'G').putLong(sessionId);
		putCandidates(b, candidates);
		return GUEST_PREFIX + encode(b);
	}

	public static List<InetSocketAddress> parseHost(String code) {
		ByteBuffer b = decode(code, HOST_PREFIX, 'H');
		return readCandidates(b);
	}

	public static GuestReply parseGuest(String code) {
		ByteBuffer b = decode(code, GUEST_PREFIX, 'G');
		try {
			long id = b.getLong();
			return new GuestReply(id, readCandidates(b));
		} catch (BufferUnderflowException e) {
			throw new IllegalArgumentException("Код обрезан");
		}
	}

	private static void putCandidates(ByteBuffer b, List<InetSocketAddress> candidates) {
		int n = Math.min(candidates.size(), MAX_CANDIDATES);
		b.put((byte) n);
		for (int i = 0; i < n; i++) {
			InetSocketAddress c = candidates.get(i);
			byte[] addr = c.getAddress().getAddress();
			b.put((byte) addr.length).put(addr).putShort((short) c.getPort());
		}
	}

	private static List<InetSocketAddress> readCandidates(ByteBuffer b) {
		try {
			int n = b.get() & 0xFF;
			if (n == 0 || n > MAX_CANDIDATES) {
				throw new IllegalArgumentException("В коде нет адресов");
			}
			List<InetSocketAddress> out = new ArrayList<>(n);
			for (int i = 0; i < n; i++) {
				int len = b.get();
				if (len != 4 && len != 16) {
					throw new IllegalArgumentException("Испорченный адрес в коде");
				}
				byte[] addr = new byte[len];
				b.get(addr);
				int port = b.getShort() & 0xFFFF;
				out.add(new InetSocketAddress(InetAddress.getByAddress(addr), port));
			}
			return out;
		} catch (BufferUnderflowException e) {
			throw new IllegalArgumentException("Код обрезан");
		} catch (java.net.UnknownHostException e) {
			throw new IllegalArgumentException("Испорченный адрес в коде");
		}
	}

	private static String encode(ByteBuffer b) {
		byte[] bytes = new byte[b.position()];
		b.flip().get(bytes);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static ByteBuffer decode(String code, String prefix, char type) {
		String s = code == null ? "" : code.replaceAll("\\s", "");
		if (!s.startsWith(prefix)) {
			throw new IllegalArgumentException(prefix.equals(HOST_PREFIX)
					? "Это не код хоста: он начинается с " + HOST_PREFIX
					: "Это не ответный код друга: он начинается с " + GUEST_PREFIX);
		}
		byte[] bytes;
		try {
			bytes = Base64.getUrlDecoder().decode(s.substring(prefix.length()));
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("В коде лишние символы");
		}
		ByteBuffer b = ByteBuffer.wrap(bytes);
		if (bytes.length < 3 || b.get() != VERSION || b.get() != type) {
			throw new IllegalArgumentException("Код от другой версии мода");
		}
		return b;
	}
}
