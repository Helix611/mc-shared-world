package io.github.helix611.worldlink.net;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Checks, all at once, which ways of connecting directly to this computer can work on the current network:
 * same LAN, IPv6, a port opened through UPnP, and UDP hole punching.
 */
public final class NetworkDiagnostics {
	/** Public STUN servers from different operators, so their addresses differ. */
	private static final String[][] STUN_SERVERS = {
			{"stun.l.google.com", "19302"},
			{"stun.cloudflare.com", "3478"},
			{"stun.nextcloud.com", "3478"},
	};

	public enum Mapping {
		/** The computer has a public address of its own. */
		NO_NAT,
		/** Same public port for every peer: hole punching usually works. */
		ENDPOINT_INDEPENDENT,
		/** A different public port for every peer (symmetric NAT): hole punching rarely works. */
		ENDPOINT_DEPENDENT,
		UNKNOWN
	}

	public enum Upnp { NOT_FOUND, REFUSED, WORKS }

	public record Report(
			List<InetAddress> lanAddresses,
			List<InetAddress> globalIpv6,
			InetSocketAddress publicV4,
			Mapping mapping,
			boolean portPreserved,
			InetSocketAddress publicV6,
			Upnp upnp,
			String routerExternalIp,
			boolean cgnat,
			List<String> problems) {

		/** Human-readable lines for chat or the console. */
		public List<String> format() {
			List<String> out = new ArrayList<>();
			out.add("== Проверка сети WorldLink ==");
			out.add("Локальные адреса: " + (lanAddresses.isEmpty() ? "нет" : join(lanAddresses)));
			out.add("Внешний IPv4: " + (publicV4 == null ? "не удалось узнать" : publicV4.getAddress().getHostAddress()));
			out.add("Тип NAT: " + switch (mapping) {
				case NO_NAT -> "нет NAT, публичный адрес";
				case ENDPOINT_INDEPENDENT -> "мягкий (один внешний порт для всех)" + (portPreserved ? ", порт сохраняется" : "");
				case ENDPOINT_DEPENDENT -> "строгий/симметричный (свой порт на каждого)";
				case UNKNOWN -> "не удалось определить";
			});
			out.add("IPv6: " + (publicV6 != null ? "работает (" + publicV6.getAddress().getHostAddress() + ")"
					: globalIpv6.isEmpty() ? "нет" : "адрес есть, но в интернет не выходит"));
			out.add("UPnP на роутере: " + switch (upnp) {
				case WORKS -> "работает" + (routerExternalIp != null ? ", внешний IP роутера " + routerExternalIp : "");
				case REFUSED -> "роутер найден, но открыть порт не дал";
				case NOT_FOUND -> "не найден или выключен";
			});
			if (cgnat) {
				out.add("Провайдер держит тебя за общим NAT (CGNAT): открытие порта на роутере не поможет.");
			}

			out.add("-- Как к тебе смогут подключиться --");
			out.add("[+] Друг в той же сети: напрямую по локалке");
			if (publicV6 != null) {
				out.add("[+] Друзья с IPv6: напрямую (если не мешает файрвол)");
			}
			if (mapping == Mapping.NO_NAT) {
				out.add("[+] Все: у тебя публичный адрес (если не мешает файрвол)");
			}
			if (upnp == Upnp.WORKS && !cgnat) {
				out.add("[+] Все: порт откроется через UPnP");
			}
			switch (mapping) {
				case ENDPOINT_INDEPENDENT -> out.add("[+] Пробивка NAT: скорее всего сработает");
				case ENDPOINT_DEPENDENT -> out.add("[~] Пробивка NAT: только с друзьями, у которых мягкий NAT");
				case UNKNOWN -> out.add("[?] Пробивка NAT: не удалось проверить");
				case NO_NAT -> {
				}
			}
			out.add("Итог: " + verdict());
			for (String p : problems) {
				out.add("(!) " + p);
			}
			return out;
		}

		private String verdict() {
			if (mapping == Mapping.NO_NAT || (upnp == Upnp.WORKS && !cgnat)) {
				return "ты хороший хост, подключиться смогут все.";
			}
			if (mapping == Mapping.ENDPOINT_INDEPENDENT) {
				return "прямое подключение сработает почти со всеми.";
			}
			if (publicV6 != null) {
				return "напрямую подключатся друзья с IPv6 и мягким NAT; хостом лучше быть другу с хорошей сетью.";
			}
			return "сеть сложная, хостом лучше быть другу с хорошей сетью.";
		}

		private static String join(List<InetAddress> addrs) {
			return String.join(", ", addrs.stream().map(InetAddress::getHostAddress).toList());
		}
	}

	private NetworkDiagnostics() {
	}

	/** Runs every check in parallel; finishes in a few seconds. */
	public static CompletableFuture<Report> runAsync() {
		ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
		List<String> problems = Collections.synchronizedList(new ArrayList<>());

		CompletableFuture<List<InetSocketAddress[]>> v4 = CompletableFuture.supplyAsync(() -> stunV4(problems), exec);
		CompletableFuture<InetSocketAddress> v6 = CompletableFuture.supplyAsync(() -> stunV6(problems), exec);
		CompletableFuture<Object[]> upnp = CompletableFuture.supplyAsync(() -> checkUpnp(problems), exec);

		return CompletableFuture.allOf(v4, v6, upnp).thenApply(ignored -> {
			List<InetAddress> lan = new ArrayList<>();
			List<InetAddress> ipv6 = new ArrayList<>();
			localAddresses(lan, ipv6);

			List<InetSocketAddress[]> answers = v4.join();
			InetSocketAddress publicV4 = answers.isEmpty() ? null : answers.get(0)[1];
			Mapping mapping = classify(answers, lan);
			boolean portPreserved = !answers.isEmpty() && answers.get(0)[0].getPort() == answers.get(0)[1].getPort();

			Object[] u = upnp.join();
			Upnp upnpStatus = (Upnp) u[0];
			String routerIp = (String) u[1];
			boolean cgnat = routerIp != null && (isPrivateOrShared(routerIp)
					|| (publicV4 != null && !routerIp.equals(publicV4.getAddress().getHostAddress())));

			exec.shutdown();
			return new Report(lan, ipv6, publicV4, mapping, portPreserved, v6.join(), upnpStatus, routerIp, cgnat,
					List.copyOf(problems));
		});
	}

	/** Asks several STUN servers from one socket. Each entry is {local address, public address}. */
	private static List<InetSocketAddress[]> stunV4(List<String> problems) {
		List<InetSocketAddress[]> answers = new ArrayList<>();
		try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress(0))) {
			InetSocketAddress local = new InetSocketAddress(socket.getLocalPort());
			for (String[] s : STUN_SERVERS) {
				try {
					InetAddress ip = firstOf(InetAddress.getAllByName(s[0]), Inet4Address.class);
					if (ip == null) {
						continue;
					}
					InetSocketAddress mapped = StunClient.query(socket, new InetSocketAddress(ip, Integer.parseInt(s[1])), 3, 700);
					answers.add(new InetSocketAddress[] {local, mapped});
				} catch (Exception e) {
					// one silent server is fine as long as others answer
				}
			}
		} catch (SocketException e) {
			problems.add("Не удалось открыть UDP-сокет: " + e.getMessage());
		}
		if (answers.isEmpty()) {
			problems.add("Ни один STUN-сервер не ответил: UDP наружу, похоже, закрыт.");
		}
		return answers;
	}

	private static InetSocketAddress stunV6(List<String> problems) {
		try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress("::", 0))) {
			for (String[] s : STUN_SERVERS) {
				try {
					InetAddress ip = firstOf(InetAddress.getAllByName(s[0]), Inet6Address.class);
					if (ip != null) {
						return StunClient.query(socket, new InetSocketAddress(ip, Integer.parseInt(s[1])), 2, 700);
					}
				} catch (Exception e) {
					// no IPv6 route to this server
				}
			}
		} catch (SocketException e) {
			// IPv6 is not available at all
		}
		return null;
	}

	/** Finds the router and tries to open and close a test port. Returns {status, router external IP}. */
	private static Object[] checkUpnp(List<String> problems) {
		try {
			UpnpClient.Gateway g = UpnpClient.discover(3000);
			if (g == null) {
				return new Object[] {Upnp.NOT_FOUND, null};
			}
			String ip = null;
			try {
				ip = UpnpClient.externalIp(g);
			} catch (Exception e) {
				// some routers do not report it
			}
			int port = ThreadLocalRandom.current().nextInt(40000, 60000);
			try {
				try {
					UpnpClient.addPortMapping(g, "UDP", port, port, 60, "WorldLink test");
				} catch (Exception e) {
					// some routers only accept permanent mappings
					UpnpClient.addPortMapping(g, "UDP", port, port, 0, "WorldLink test");
				}
			} catch (Exception e) {
				problems.add("UPnP: " + e.getMessage());
				return new Object[] {Upnp.REFUSED, ip};
			}
			try {
				UpnpClient.deletePortMapping(g, "UDP", port);
			} catch (Exception e) {
				problems.add("UPnP: тестовый порт " + port + " не удалось закрыть, роутер уберёт его сам через минуту.");
			}
			return new Object[] {Upnp.WORKS, ip};
		} catch (Exception e) {
			return new Object[] {Upnp.NOT_FOUND, null};
		}
	}

	static Mapping classify(List<InetSocketAddress[]> answers, List<InetAddress> lan) {
		if (answers.isEmpty()) {
			return Mapping.UNKNOWN;
		}
		InetSocketAddress first = answers.get(0)[1];
		if (lan.contains(first.getAddress())) {
			return Mapping.NO_NAT;
		}
		if (answers.size() < 2) {
			return Mapping.UNKNOWN;
		}
		for (InetSocketAddress[] a : answers) {
			if (!a[1].equals(first)) {
				return Mapping.ENDPOINT_DEPENDENT;
			}
		}
		return Mapping.ENDPOINT_INDEPENDENT;
	}

	private static void localAddresses(List<InetAddress> v4, List<InetAddress> v6Global) {
		try {
			for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
				if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) {
					continue;
				}
				for (InetAddress a : Collections.list(ni.getInetAddresses())) {
					if (a instanceof Inet4Address && !a.isLinkLocalAddress()) {
						v4.add(a);
					} else if (a instanceof Inet6Address && isNativeGlobalV6(a.getAddress())) {
						v6Global.add(a);
					}
				}
			}
		} catch (SocketException ignored) {
			// leave the lists as they are
		}
	}

	/** Global unicast (2000::/3), leaving out Teredo (2001::/32) and 6to4 (2002::/16) tunnels. */
	static boolean isNativeGlobalV6(byte[] a) {
		if ((a[0] & 0xE0) != 0x20) {
			return false;
		}
		boolean teredo = a[0] == 0x20 && a[1] == 0x01 && a[2] == 0 && a[3] == 0;
		boolean sixToFour = a[0] == 0x20 && a[1] == 0x02;
		return !teredo && !sixToFour;
	}

	/** RFC 1918 private ranges and 100.64.0.0/10, the range providers use for shared NAT. */
	static boolean isPrivateOrShared(String ip) {
		try {
			InetAddress a = InetAddress.getByName(ip);
			if (!(a instanceof Inet4Address)) {
				return false;
			}
			byte[] b = a.getAddress();
			int x = b[0] & 0xFF;
			int y = b[1] & 0xFF;
			return a.isSiteLocalAddress() || (x == 100 && y >= 64 && y <= 127);
		} catch (Exception e) {
			return false;
		}
	}

	private static <T extends InetAddress> InetAddress firstOf(InetAddress[] all, Class<T> type) {
		for (InetAddress a : all) {
			if (type.isInstance(a)) {
				return a;
			}
		}
		return null;
	}
}
