package io.github.helix611.worldlink.net;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Finds the home router over UPnP and asks it to forward a port to this computer. */
public final class UpnpClient {
	private static final InetSocketAddress SSDP = new InetSocketAddress("239.255.255.250", 1900);
	private static final String[] SEARCH_TARGETS = {
			"urn:schemas-upnp-org:device:InternetGatewayDevice:1",
			"urn:schemas-upnp-org:device:InternetGatewayDevice:2",
	};
	private static final Pattern LOCATION = Pattern.compile("(?im)^location:\\s*(\\S+)\\s*$");

	/** A router service that can open ports: its control URL and service type. */
	public record Gateway(URI controlUrl, String serviceType, InetAddress localAddress) {
	}

	private static final HttpClient HTTP = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(2))
			.build();

	private UpnpClient() {
	}

	/** Returns the first router found on the local network that can open ports, or null. */
	public static Gateway discover(int timeoutMs) throws IOException {
		Set<String> locations = new LinkedHashSet<>();
		try (DatagramSocket socket = new DatagramSocket()) {
			socket.setSoTimeout(200);
			for (String st : SEARCH_TARGETS) {
				String msg = "M-SEARCH * HTTP/1.1\r\n"
						+ "HOST: 239.255.255.250:1900\r\n"
						+ "MAN: \"ssdp:discover\"\r\n"
						+ "MX: 2\r\n"
						+ "ST: " + st + "\r\n\r\n";
				byte[] bytes = msg.getBytes(StandardCharsets.US_ASCII);
				socket.send(new DatagramPacket(bytes, bytes.length, SSDP));
			}
			long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
			byte[] buf = new byte[2048];
			while (System.nanoTime() < deadline) {
				DatagramPacket in = new DatagramPacket(buf, buf.length);
				try {
					socket.receive(in);
				} catch (SocketTimeoutException e) {
					if (!locations.isEmpty()) {
						break;
					}
					continue;
				}
				Matcher m = LOCATION.matcher(new String(buf, 0, in.getLength(), StandardCharsets.US_ASCII));
				if (m.find()) {
					locations.add(m.group(1));
				}
			}
		}

		for (String location : locations) {
			try {
				Gateway g = readDescription(URI.create(location));
				if (g != null) {
					return g;
				}
			} catch (Exception ignored) {
				// try the next device
			}
		}
		return null;
	}

	private static Gateway readDescription(URI location) throws Exception {
		HttpResponse<byte[]> resp = HTTP.send(HttpRequest.newBuilder(location).timeout(Duration.ofSeconds(3)).GET().build(),
				HttpResponse.BodyHandlers.ofByteArray());
		DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
		f.setNamespaceAware(false);
		f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(resp.body()));

		URI base = location;
		NodeList urlBase = doc.getElementsByTagName("URLBase");
		if (urlBase.getLength() > 0 && !urlBase.item(0).getTextContent().isBlank()) {
			base = URI.create(urlBase.item(0).getTextContent().trim());
		}

		NodeList services = doc.getElementsByTagName("service");
		for (int i = 0; i < services.getLength(); i++) {
			Element s = (Element) services.item(i);
			String type = text(s, "serviceType");
			if (type.contains("WANIPConnection") || type.contains("WANPPPConnection")) {
				URI control = base.resolve(text(s, "controlURL"));
				return new Gateway(control, type, localAddressTowards(control));
			}
		}
		return null;
	}

	private static String text(Element parent, String tag) {
		NodeList n = parent.getElementsByTagName(tag);
		return n.getLength() == 0 ? "" : n.item(0).getTextContent().trim();
	}

	/** Our own LAN address that the router would forward to. */
	private static InetAddress localAddressTowards(URI router) throws IOException {
		try (DatagramSocket s = new DatagramSocket()) {
			s.connect(new InetSocketAddress(router.getHost(), Math.max(router.getPort(), 1)));
			return s.getLocalAddress();
		}
	}

	/** The router's own internet-side address. */
	public static String externalIp(Gateway g) throws IOException, InterruptedException {
		String body = soap(g, "GetExternalIPAddress", "");
		Matcher m = Pattern.compile("<NewExternalIPAddress>([^<]*)</NewExternalIPAddress>").matcher(body);
		return m.find() ? m.group(1).trim() : null;
	}

	/** Forwards {@code externalPort} on the router to this computer; throws if the router refuses. */
	public static void addPortMapping(Gateway g, String protocol, int externalPort, int internalPort, int leaseSeconds,
			String description) throws IOException, InterruptedException {
		soap(g, "AddPortMapping",
				"<NewRemoteHost></NewRemoteHost>"
						+ "<NewExternalPort>" + externalPort + "</NewExternalPort>"
						+ "<NewProtocol>" + protocol.toUpperCase(Locale.ROOT) + "</NewProtocol>"
						+ "<NewInternalPort>" + internalPort + "</NewInternalPort>"
						+ "<NewInternalClient>" + g.localAddress().getHostAddress() + "</NewInternalClient>"
						+ "<NewEnabled>1</NewEnabled>"
						+ "<NewPortMappingDescription>" + description + "</NewPortMappingDescription>"
						+ "<NewLeaseDuration>" + leaseSeconds + "</NewLeaseDuration>");
	}

	public static void deletePortMapping(Gateway g, String protocol, int externalPort)
			throws IOException, InterruptedException {
		soap(g, "DeletePortMapping",
				"<NewRemoteHost></NewRemoteHost>"
						+ "<NewExternalPort>" + externalPort + "</NewExternalPort>"
						+ "<NewProtocol>" + protocol.toUpperCase(Locale.ROOT) + "</NewProtocol>");
	}

	private static String soap(Gateway g, String action, String args) throws IOException, InterruptedException {
		String body = "<?xml version=\"1.0\"?>"
				+ "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
				+ "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
				+ "<s:Body><u:" + action + " xmlns:u=\"" + g.serviceType() + "\">" + args + "</u:" + action + ">"
				+ "</s:Body></s:Envelope>";
		HttpRequest req = HttpRequest.newBuilder(g.controlUrl())
				.timeout(Duration.ofSeconds(4))
				.header("Content-Type", "text/xml; charset=\"utf-8\"")
				.header("SOAPAction", "\"" + g.serviceType() + "#" + action + "\"")
				.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
				.build();
		HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
		if (resp.statusCode() != 200) {
			Matcher m = Pattern.compile("<errorDescription>([^<]*)</errorDescription>").matcher(resp.body());
			throw new IOException(action + " refused: HTTP " + resp.statusCode() + (m.find() ? " " + m.group(1) : ""));
		}
		return resp.body();
	}
}
