package io.github.helix611.worldlink.cloud;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

/** Yandex Disk, limited to the app's own folder (Приложения/WorldLink). A file's id is its path. */
public final class YandexDiskClient implements CloudStore {
	private static final String RESOURCES = "https://cloud-api.yandex.net/v1/disk/resources";

	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(15))
			.followRedirects(HttpClient.Redirect.NORMAL)
			// The upload servers stalled on a second upload over HTTP/2.
			.version(HttpClient.Version.HTTP_1_1)
			.build();
	private final CloudAuth auth;

	public YandexDiskClient(CloudAuth auth) {
		this.auth = auth;
	}

	private static String path(String name) {
		return URLEncoder.encode("app:/" + name, StandardCharsets.UTF_8);
	}

	@Override
	public Remote stat(String name) throws IOException, InterruptedException {
		HttpResponse<String> response = http.send(request(RESOURCES + "?fields=md5&path=" + path(name)).GET().build(),
				HttpResponse.BodyHandlers.ofString());
		if (response.statusCode() == 404) {
			return null;
		}
		check(response.statusCode(), response.body());
		return new Remote("app:/" + name, JsonParser.parseString(response.body()).getAsJsonObject().get("md5").getAsString());
	}

	@Override
	public void upload(String name, Path source) throws IOException, InterruptedException {
		String href = link(RESOURCES + "/upload?overwrite=true&path=" + path(name));
		// The upload address is already authorised and must not get the token.
		HttpRequest put = HttpRequest.newBuilder(URI.create(href))
				.timeout(Duration.ofMinutes(30))
				.PUT(HttpRequest.BodyPublishers.ofFile(source))
				.build();
		HttpResponse<String> done = http.send(put, HttpResponse.BodyHandlers.ofString());
		check(done.statusCode(), done.body());
	}

	@Override
	public void download(String id, Path target) throws IOException, InterruptedException {
		String href = link(RESOURCES + "/download?path=" + URLEncoder.encode(id, StandardCharsets.UTF_8));
		Path part = target.resolveSibling(target.getFileName() + ".part");
		HttpResponse<Path> response = http.send(HttpRequest.newBuilder(URI.create(href)).timeout(Duration.ofMinutes(30)).GET().build(),
				HttpResponse.BodyHandlers.ofFile(part));
		if (response.statusCode() != 200) {
			String body = Files.readString(part);
			Files.delete(part);
			check(response.statusCode(), body);
		}
		Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
	}

	@Override
	public void delete(String id) throws IOException, InterruptedException {
		String url = RESOURCES + "?permanently=true&path=" + URLEncoder.encode(id, StandardCharsets.UTF_8);
		HttpResponse<String> response = http.send(request(url).DELETE().build(), HttpResponse.BodyHandlers.ofString());
		check(response.statusCode(), response.body());
	}

	/** Upload and download first ask for a one-off address. */
	private String link(String url) throws IOException, InterruptedException {
		HttpResponse<String> response = http.send(request(url).GET().build(), HttpResponse.BodyHandlers.ofString());
		check(response.statusCode(), response.body());
		JsonObject reply = JsonParser.parseString(response.body()).getAsJsonObject();
		return reply.get("href").getAsString();
	}

	private HttpRequest.Builder request(String url) throws IOException, InterruptedException {
		return HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofSeconds(60))
				.header("Authorization", "OAuth " + auth.accessToken());
	}

	private static void check(int status, String body) throws IOException {
		if (status / 100 != 2) {
			throw new IOException("Yandex Disk answered " + status + ": " + body);
		}
	}
}
