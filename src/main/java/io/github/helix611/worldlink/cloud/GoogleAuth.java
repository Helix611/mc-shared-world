package io.github.helix611.worldlink.cloud;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * Google sign-in with the device flow: the player opens a page in any browser and types a short code.
 * Only the {@code drive.file} scope is asked for, so the mod sees only the files it created itself.
 */
public final class GoogleAuth {
	private static final String SCOPE = "https://www.googleapis.com/auth/drive.file";
	private static final String DEVICE_URL = "https://oauth2.googleapis.com/device/code";
	private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
	private final Path tokenFile;
	private final String clientId;
	private final String clientSecret;

	private String accessToken;
	private long accessExpiresAt;

	public GoogleAuth(Path tokenFile) throws IOException {
		this.tokenFile = tokenFile;
		try (InputStream in = GoogleAuth.class.getResourceAsStream("/google-client.json")) {
			if (in == null) {
				throw new IOException("This build has no google-client.json, so cloud saves are not available");
			}
			JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
			// The downloaded file wraps the values in one object ("installed" or "web").
			JsonObject client = root.has("client_id") ? root : root.entrySet().iterator().next().getValue().getAsJsonObject();
			clientId = client.get("client_id").getAsString();
			clientSecret = client.get("client_secret").getAsString();
		}
	}

	public boolean signedIn() {
		return Files.exists(tokenFile);
	}

	/** The long-lived access, to hand to a friend. */
	public String refreshToken() throws IOException {
		return Files.readString(tokenFile).trim();
	}

	/** Blocks until the player has entered the code. {@code showCode} gets the page address and the code. */
	public void signIn(BiConsumer<String, String> showCode) throws IOException, InterruptedException {
		JsonObject device = post(DEVICE_URL, Map.of("client_id", clientId, "scope", SCOPE));
		if (!device.has("device_code")) {
			throw new IOException("Google refused to start the sign-in: " + error(device));
		}
		showCode.accept(device.get("verification_url").getAsString(), device.get("user_code").getAsString());

		long interval = device.has("interval") ? device.get("interval").getAsLong() : 5;
		long deadline = System.currentTimeMillis() + device.get("expires_in").getAsLong() * 1000;
		while (System.currentTimeMillis() < deadline) {
			Thread.sleep(interval * 1000);
			JsonObject token = post(TOKEN_URL, Map.of(
					"client_id", clientId,
					"client_secret", clientSecret,
					"device_code", device.get("device_code").getAsString(),
					"grant_type", "urn:ietf:params:oauth:grant-type:device_code"));
			if (token.has("access_token")) {
				remember(token);
				Files.createDirectories(tokenFile.toAbsolutePath().getParent());
				Files.writeString(tokenFile, token.get("refresh_token").getAsString());
				return;
			}
			String reason = token.has("error") ? token.get("error").getAsString() : "";
			if (reason.equals("slow_down")) {
				interval += 5;
			} else if (!reason.equals("authorization_pending")) {
				throw new IOException("Sign-in failed: " + error(token));
			}
		}
		throw new IOException("Sign-in code expired");
	}

	/** A short-lived token for Drive requests, renewed when needed. */
	public synchronized String accessToken() throws IOException, InterruptedException {
		if (accessToken != null && System.currentTimeMillis() < accessExpiresAt) {
			return accessToken;
		}
		JsonObject token = post(TOKEN_URL, Map.of(
				"client_id", clientId,
				"client_secret", clientSecret,
				"refresh_token", Files.readString(tokenFile).trim(),
				"grant_type", "refresh_token"));
		if (!token.has("access_token")) {
			if (token.has("error") && token.get("error").getAsString().equals("invalid_grant")) {
				Files.deleteIfExists(tokenFile);
				throw new IOException("Google sign-in has expired, sign in again");
			}
			throw new IOException("Could not renew the sign-in: " + error(token));
		}
		remember(token);
		return accessToken;
	}

	private synchronized void remember(JsonObject token) {
		accessToken = token.get("access_token").getAsString();
		accessExpiresAt = System.currentTimeMillis() + (token.get("expires_in").getAsLong() - 60) * 1000;
	}

	private JsonObject post(String url, Map<String, String> form) throws IOException, InterruptedException {
		String body = form.entrySet().stream()
				.map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
				.collect(Collectors.joining("&"));
		HttpRequest request = HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofSeconds(30))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build();
		return JsonParser.parseString(http.send(request, HttpResponse.BodyHandlers.ofString()).body()).getAsJsonObject();
	}

	private static String error(JsonObject reply) {
		String code = reply.has("error") ? reply.get("error").getAsString()
				: reply.has("error_code") ? reply.get("error_code").getAsString() : "unknown error";
		return reply.has("error_description") ? code + " (" + reply.get("error_description").getAsString() + ")" : code;
	}
}
