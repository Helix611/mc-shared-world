package io.github.helix611.worldlink.net;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Minimal STUN client (RFC 5389): asks a public server how our UDP socket looks from the internet.
 * The server only reports the address; no game traffic ever goes through it.
 */
public final class StunClient {
	private static final int MAGIC_COOKIE = 0x2112A442;
	private static final short BINDING_REQUEST = 0x0001;
	private static final short BINDING_SUCCESS = 0x0101;
	private static final short ATTR_MAPPED_ADDRESS = 0x0001;
	private static final short ATTR_XOR_MAPPED_ADDRESS = 0x0020;
	private static final SecureRandom RANDOM = new SecureRandom();

	private StunClient() {
	}

	/**
	 * Sends a binding request from {@code socket} and returns our address as the server sees it.
	 * Retransmits a few times because UDP may drop packets.
	 */
	public static InetSocketAddress query(DatagramSocket socket, InetSocketAddress server, int attempts, int timeoutMs)
			throws IOException {
		byte[] txId = new byte[12];
		RANDOM.nextBytes(txId);
		ByteBuffer request = ByteBuffer.allocate(20);
		request.putShort(BINDING_REQUEST).putShort((short) 0).putInt(MAGIC_COOKIE).put(txId);
		DatagramPacket out = new DatagramPacket(request.array(), 20, server);

		byte[] buf = new byte[1024];
		int oldTimeout = socket.getSoTimeout();
		try {
			socket.setSoTimeout(timeoutMs);
			for (int i = 0; i < attempts; i++) {
				socket.send(out);
				long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
				while (System.nanoTime() < deadline) {
					DatagramPacket in = new DatagramPacket(buf, buf.length);
					try {
						socket.receive(in);
					} catch (SocketTimeoutException e) {
						break;
					}
					InetSocketAddress mapped = parse(buf, in.getLength(), txId);
					if (mapped != null) {
						return mapped;
					}
				}
			}
		} finally {
			socket.setSoTimeout(oldTimeout);
		}
		throw new SocketTimeoutException("No STUN reply from " + server);
	}

	/** A binding request whose answer nobody waits for. */
	static DatagramPacket request(InetSocketAddress server) {
		byte[] txId = new byte[12];
		RANDOM.nextBytes(txId);
		ByteBuffer b = ByteBuffer.allocate(20);
		b.putShort(BINDING_REQUEST).putShort((short) 0).putInt(MAGIC_COOKIE).put(txId);
		return new DatagramPacket(b.array(), 20, server);
	}

	static InetSocketAddress parse(byte[] data, int length, byte[] txId) {
		if (length < 20) {
			return null;
		}
		ByteBuffer b = ByteBuffer.wrap(data, 0, length);
		if (b.getShort() != BINDING_SUCCESS) {
			return null;
		}
		int bodyLength = b.getShort() & 0xFFFF;
		if (b.getInt() != MAGIC_COOKIE) {
			return null;
		}
		byte[] gotTx = new byte[12];
		b.get(gotTx);
		if (!Arrays.equals(gotTx, txId) || 20 + bodyLength > length) {
			return null;
		}

		InetSocketAddress plain = null;
		while (b.remaining() >= 4) {
			short type = b.getShort();
			int len = b.getShort() & 0xFFFF;
			if (len > b.remaining()) {
				return plain;
			}
			int start = b.position();
			if (type == ATTR_XOR_MAPPED_ADDRESS) {
				InetSocketAddress a = readAddress(b, len, true, txId);
				if (a != null) {
					return a;
				}
			} else if (type == ATTR_MAPPED_ADDRESS) {
				plain = readAddress(b, len, false, txId);
			}
			b.position(start + ((len + 3) & ~3));
		}
		return plain;
	}

	private static InetSocketAddress readAddress(ByteBuffer b, int len, boolean xor, byte[] txId) {
		if (len < 8) {
			return null;
		}
		b.get();
		int family = b.get();
		int port = b.getShort() & 0xFFFF;
		int addrLen = family == 0x01 ? 4 : family == 0x02 ? 16 : -1;
		if (addrLen < 0 || len < 4 + addrLen) {
			return null;
		}
		byte[] addr = new byte[addrLen];
		b.get(addr);
		if (xor) {
			port ^= MAGIC_COOKIE >>> 16;
			byte[] key = ByteBuffer.allocate(16).putInt(MAGIC_COOKIE).put(txId).array();
			for (int i = 0; i < addrLen; i++) {
				addr[i] ^= key[i];
			}
		}
		try {
			return new InetSocketAddress(InetAddress.getByAddress(addr), port);
		} catch (IOException e) {
			return null;
		}
	}
}
