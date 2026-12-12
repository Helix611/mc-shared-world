package io.github.helix611.worldlink.net;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Runs host and guest in one process with an echo server standing in for Minecraft, and checks that
 * data comes back intact, with and without packet loss. Run with: gradlew tunnelTest
 */
public final class TunnelSelfTest {
	private TunnelSelfTest() {
	}

	public static void main(String[] args) throws Exception {
		try (ServerSocket echo = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
			Thread.ofPlatform().daemon().start(() -> echoLoop(echo));
			boolean ok = run(echo.getLocalPort(), 0.0, 20 << 20, 2)
					& run(echo.getLocalPort(), 0.05, 8 << 20, 2)
					& runRoom(echo.getLocalPort());
			System.out.println(ok ? "ALL PASSED" : "FAILED");
			System.exit(ok ? 0 : 1);
		}
	}

	private static boolean run(int echoPort, double loss, int bytes, int connections) throws Exception {
		System.out.printf("-- loss %.0f%%, %d connections x %d MB --%n", loss * 100, connections, bytes >> 20);
		try (TunnelHost host = TunnelHost.start(echoPort)) {
			System.out.println("host code:  " + host.code());
			try (TunnelGuest guest = TunnelGuest.start(host.code())) {
				System.out.println("guest code: " + guest.replyCode());
				host.setDropRate(loss);
				guest.setDropRate(loss);
				var hostSide = host.accept(guest.replyCode());
				System.out.println("path: guest->" + guest.connected().get(15, TimeUnit.SECONDS)
						+ "  host->" + hostSide.get(15, TimeUnit.SECONDS));

				long start = System.nanoTime();
				CompletableFuture<?>[] all = new CompletableFuture<?>[connections];
				for (int i = 0; i < connections; i++) {
					int seed = i;
					all[i] = CompletableFuture.supplyAsync(() -> roundTrip(guest.localPort(), bytes, seed),
							r -> Thread.ofPlatform().daemon().start(r));
				}
				Thread monitor = Thread.ofPlatform().daemon().start(() -> {
					try {
						while (true) {
							Thread.sleep(3000);
							System.out.print(guest.debugState() + host.debugState());
						}
					} catch (InterruptedException e) {
						// test finished
					}
				});
				boolean ok = true;
				try {
					for (CompletableFuture<?> f : all) {
						ok &= (Boolean) f.get(120, TimeUnit.SECONDS);
					}
				} finally {
					monitor.interrupt();
				}
				double secs = (System.nanoTime() - start) / 1e9;
				System.out.printf("%s in %.1f s, %.1f MB/s each way%n", ok ? "OK" : "DATA MISMATCH", secs,
						connections * (bytes / 1048576.0) / secs);
				return ok;
			}
		} catch (Exception e) {
			System.out.println("ERROR: " + e);
			return false;
		}
	}

	/** The whole path by world code, through the real meeting servers. */
	private static boolean runRoom(int echoPort) {
		System.out.println("-- join by world code --");
		Room room = Room.create();
		try (TunnelHost host = TunnelHost.start(echoPort)) {
			CompletableFuture<String> seen = new CompletableFuture<>();
			host.openRoom(room, (name, link) -> seen.complete(name));
			long start = System.nanoTime();
			try (TunnelGuest guest = TunnelGuest.join(Room.parse(room.code().toLowerCase()), "Tester_1")) {
				guest.connected().get(15, TimeUnit.SECONDS);
				System.out.printf("connected in %.1f s, host saw %s%n", (System.nanoTime() - start) / 1e9,
						seen.get(5, TimeUnit.SECONDS));
				boolean ok = roundTrip(guest.localPort(), 1 << 20, 7);
				System.out.println(ok ? "OK" : "DATA MISMATCH");
				return ok;
			}
		} catch (Exception e) {
			System.out.println("ERROR: " + e);
			return false;
		}
	}

	/** Sends random bytes through the tunnel and checks that the echo matches. */
	private static boolean roundTrip(int port, int bytes, int seed) {
		try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
			byte[] data = new byte[bytes];
			new Random(seed).nextBytes(data);
			MessageDigest sent = MessageDigest.getInstance("SHA-256");
			sent.update(data);
			Thread writer = Thread.ofPlatform().daemon().start(() -> {
				try {
					OutputStream out = s.getOutputStream();
					for (int off = 0; off < bytes; off += 16384) {
						out.write(data, off, Math.min(16384, bytes - off));
					}
					s.shutdownOutput();
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
			});
			MessageDigest got = MessageDigest.getInstance("SHA-256");
			InputStream in = s.getInputStream();
			byte[] buf = new byte[65536];
			int n;
			long total = 0;
			while ((n = in.read(buf)) > 0) {
				got.update(buf, 0, n);
				total += n;
			}
			writer.join();
			return total == bytes && Arrays.equals(sent.digest(), got.digest());
		} catch (Exception e) {
			System.out.println("connection error: " + e);
			return false;
		}
	}

	private static void echoLoop(ServerSocket server) {
		while (!server.isClosed()) {
			try {
				Socket s = server.accept();
				Thread.ofPlatform().daemon().start(() -> {
					try (s) {
						s.getInputStream().transferTo(s.getOutputStream());
						s.shutdownOutput();
					} catch (Exception ignored) {
						// test connection ended
					}
				});
			} catch (Exception e) {
				return;
			}
		}
	}
}
