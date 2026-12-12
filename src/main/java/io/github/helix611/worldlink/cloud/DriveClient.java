package io.github.helix611.worldlink.cloud;

import com.google.gson.JsonArray;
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

/** The few Google Drive calls the mod needs. Files are found by name. */
public final class DriveClient {
	private static final String FILES = "https://www.googleapis.com/drive/v3/files";
	private static final String UPLOAD = "https://www.googleapis.com/upload/drive/v3/files";

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
	private final GoogleAuth auth;

	public DriveClient(GoogleAuth auth) {
		this.auth = auth;
	}

	/** A file on Drive; {@code md5} changes whenever its contents do. */
	public record Remote(String id, String md5) {
	}

	/** Returns the newest file with this name, or null. */
	public Remote stat(String name) throws IOException, InterruptedException {
		String query = "name='" + name.replace("\\", "\\\\").replace("'", "\\'") + "' and trashed=false";
		String url = FILES + "?orderBy=modifiedTime%20desc&fields=files(id,md5Checksum)&q=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
		HttpResponse<String> response = http.send(request(url).GET().build(), HttpResponse.BodyHandlers.ofString());
		check(response.statusCode(), response.body());
		JsonArray files = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonArray("files");
		if (files.isEmpty()) {
			return null;
		}
		JsonObject file = files.get(0).getAsJsonObject();
		return new Remote(file.get("id").getAsString(), file.get("md5Checksum").getAsString());
	}

	/** Returns the id of the newest file with this name, or null. */
	public String find(String name) throws IOException, InterruptedException {
		Remote remote = stat(name);
		return remote == null ? null : remote.id();
	}

	/** Creates the file, or replaces its contents if one with this name exists. Returns its id. */
	public String upload(String name, Path source) throws IOException, InterruptedException {
		String id = find(name);
		JsonObject metadata = new JsonObject();
		if (id == null) {
			metadata.addProperty("name", name);
		}
		String url = UPLOAD + (id == null ? "" : "/" + id) + "?uploadType=resumable";
		HttpRequest start = request(url)
				.header("Content-Type", "application/json; charset=UTF-8")
				.method(id == null ? "POST" : "PATCH", HttpRequest.BodyPublishers.ofString(metadata.toString()))
				.build();
		HttpResponse<String> started = http.send(start, HttpResponse.BodyHandlers.ofString());
		check(started.statusCode(), started.body());
		String session = started.headers().firstValue("Location")
				.orElseThrow(() -> new IOException("Google Drive gave no upload address"));

		HttpRequest put = HttpRequest.newBuilder(URI.create(session))
				.timeout(Duration.ofMinutes(30))
				.PUT(HttpRequest.BodyPublishers.ofFile(source))
				.build();
		HttpResponse<String> done = http.send(put, HttpResponse.BodyHandlers.ofString());
		check(done.statusCode(), done.body());
		return JsonParser.parseString(done.body()).getAsJsonObject().get("id").getAsString();
	}

	/** Writes to a temporary file first, so a broken download never replaces {@code target}. */
	public void download(String id, Path target) throws IOException, InterruptedException {
		Path part = target.resolveSibling(target.getFileName() + ".part");
		HttpResponse<Path> response = http.send(request(FILES + "/" + id + "?alt=media").timeout(Duration.ofMinutes(30)).GET().build(),
				HttpResponse.BodyHandlers.ofFile(part));
		if (response.statusCode() != 200) {
			String body = Files.readString(part);
			Files.delete(part);
			check(response.statusCode(), body);
		}
		Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
	}

	public void delete(String id) throws IOException, InterruptedException {
		HttpResponse<String> response = http.send(request(FILES + "/" + id).DELETE().build(), HttpResponse.BodyHandlers.ofString());
		check(response.statusCode(), response.body());
	}

	private HttpRequest.Builder request(String url) throws IOException, InterruptedException {
		return HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofSeconds(60))
				.header("Authorization", "Bearer " + auth.accessToken());
	}

	private static void check(int status, String body) throws IOException {
		if (status / 100 != 2) {
			throw new IOException("Google Drive answered " + status + ": " + body);
		}
	}
}
