package io.github.helix611.worldlink.net;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * The noticeboard where players find each other: a minimal MQTT 3.1.1 client connected to several public
 * brokers at once, so one of them being down does not matter. Only short encrypted notes go through here,
 * never game traffic. A dropped connection is opened again until {@link #close()}.
 */
final class Signal implements AutoCloseable {
	private static final String[] BROKERS = {"broker.hivemq.com", "broker.emqx.io"};
	private static final int TLS_PORT = 8883;
	private static final int KEEP_ALIVE_SECONDS = 30;
	private static final int MAX_PACKET = 16 * 1024;

	private final String topic;
	private final BiConsumer<String, byte[]> onMessage;
	private final List<Link> links = new CopyOnWriteArrayList<>();
	private final CountDownLatch ready = new CountDownLatch(1);
	private volatile boolean closed;

	private Signal(String topic, BiConsumer<String, byte[]> onMessage) {
		this.topic = topic;
		this.onMessage = onMessage;
	}

	/** Subscribes to {@code topic} and returns once at least one broker confirmed it. */
	static Signal open(String topic, BiConsumer<String, byte[]> onMessage) throws IOException {
		Signal s = new Signal(topic, onMessage);
		for (String host : BROKERS) {
			Link link = s.new Link(host);
			s.links.add(link);
			Thread.ofPlatform().daemon().name("worldlink-signal-" + host).start(link::run);
		}
		Thread.ofPlatform().daemon().name("worldlink-signal-ping").start(s::pingLoop);
		try {
			if (!s.ready.await(8, TimeUnit.SECONDS)) {
				s.close();
				throw new IOException("Не открывается ни один сервер встречи. Используйте обмен кодами: /worldlink code");
			}
		} catch (InterruptedException e) {
			s.close();
			throw new IOException("interrupted", e);
		}
		return s;
	}

	void publish(String topicName, byte[] payload) {
		for (Link link : links) {
			link.publish(topicName, payload);
		}
	}

	private void pingLoop() {
		while (!closed) {
			try {
				Thread.sleep(KEEP_ALIVE_SECONDS * 500L);
			} catch (InterruptedException e) {
				return;
			}
			for (Link link : links) {
				link.send(0xC0, new byte[0]);
			}
		}
	}

	@Override
	public void close() {
		closed = true;
		for (Link link : links) {
			link.drop();
		}
	}

	/** The connection to one broker. */
	private final class Link {
		private final String host;
		private volatile Socket socket;
		private OutputStream out;
		private volatile boolean subscribed;

		Link(String host) {
			this.host = host;
		}

		void run() {
			long pause = 1000;
			while (!closed) {
				try {
					session();
				} catch (IOException | RuntimeException e) {
					// reconnect below
				}
				if (subscribed) {
					pause = 1000;
				}
				drop();
				try {
					Thread.sleep(pause);
				} catch (InterruptedException e) {
					return;
				}
				pause = Math.min(pause * 2, 30_000);
			}
		}

		private void session() throws IOException {
			Socket plain = new Socket();
			socket = plain;
			plain.connect(new InetSocketAddress(host, TLS_PORT), 5000);
			SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
					.createSocket(plain, host, TLS_PORT, true);
			SSLParameters params = tls.getSSLParameters();
			params.setEndpointIdentificationAlgorithm("HTTPS");
			tls.setSSLParameters(params);
			socket = tls;
			tls.setSoTimeout(KEEP_ALIVE_SECONDS * 2000);
			tls.startHandshake();
			DataInputStream in = new DataInputStream(tls.getInputStream());
			synchronized (this) {
				out = tls.getOutputStream();
			}
			if (closed) {
				return;
			}

			ByteArrayOutputStream connect = new ByteArrayOutputStream();
			writeString(connect, "MQTT");
			connect.write(4); // protocol 3.1.1
			connect.write(2); // clean session
			connect.write(0);
			connect.write(KEEP_ALIVE_SECONDS);
			writeString(connect, "wl" + Long.toHexString(new SecureRandom().nextLong()));
			send(0x10, connect.toByteArray());

			while (!closed) {
				int header = in.readUnsignedByte();
				int length = 0;
				for (int shift = 0; ; shift += 7) {
					int b = in.readUnsignedByte();
					length |= (b & 0x7F) << shift;
					if ((b & 0x80) == 0) {
						break;
					}
					if (shift >= 21) {
						throw new IOException("bad length");
					}
				}
				if (length > MAX_PACKET) {
					throw new IOException("packet too large");
				}
				byte[] body = new byte[length];
				in.readFully(body);
				switch (header >> 4) {
					case 2 -> { // CONNACK
						if (body.length < 2 || body[1] != 0) {
							throw new IOException("refused");
						}
						ByteArrayOutputStream sub = new ByteArrayOutputStream();
						sub.write(0);
						sub.write(1); // packet id
						writeString(sub, topic);
						sub.write(0); // QoS 0
						send(0x82, sub.toByteArray());
					}
					case 9 -> { // SUBACK
						subscribed = true;
						ready.countDown();
					}
					case 3 -> receive(header, body);
					default -> {
					}
				}
			}
		}

		private void receive(int header, byte[] body) {
			if (body.length < 2) {
				return;
			}
			int topicLength = (body[0] & 0xFF) << 8 | body[1] & 0xFF;
			int start = 2 + topicLength + ((header & 0x06) != 0 ? 2 : 0);
			if (start > body.length) {
				return;
			}
			String name = new String(body, 2, topicLength, StandardCharsets.UTF_8);
			byte[] payload = java.util.Arrays.copyOfRange(body, start, body.length);
			try {
				onMessage.accept(name, payload);
			} catch (RuntimeException e) {
				// a bad message must not drop the connection
			}
		}

		void publish(String topicName, byte[] payload) {
			if (!subscribed) {
				return;
			}
			ByteArrayOutputStream body = new ByteArrayOutputStream();
			writeString(body, topicName);
			body.writeBytes(payload);
			send(0x30, body.toByteArray());
		}

		synchronized void send(int header, byte[] body) {
			if (out == null) {
				return;
			}
			ByteArrayOutputStream packet = new ByteArrayOutputStream();
			packet.write(header);
			int length = body.length;
			do {
				int b = length % 128;
				length /= 128;
				packet.write(length > 0 ? b | 0x80 : b);
			} while (length > 0);
			packet.writeBytes(body);
			try {
				out.write(packet.toByteArray());
				out.flush();
			} catch (IOException e) {
				drop();
			}
		}

		void drop() {
			subscribed = false;
			Socket s = socket;
			if (s != null) {
				try {
					s.close();
				} catch (IOException ignored) {
					// already closed
				}
			}
		}

		private void writeString(ByteArrayOutputStream to, String s) {
			byte[] b = s.getBytes(StandardCharsets.UTF_8);
			to.write(b.length >> 8);
			to.write(b.length & 0xFF);
			to.writeBytes(b);
		}
	}
}
