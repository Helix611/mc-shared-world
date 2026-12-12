package io.github.helix611.worldlink.cloud;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

/** Lists what the mod keeps in the signed-in Yandex Disk app folder: gradlew cloudList */
public final class CloudList {
	public static void main(String[] args) throws Exception {
		CloudAuth auth = new CloudAuth(Provider.YANDEX, Path.of(System.getProperty("user.home"), ".worldlink", "yandex-token"));
		HttpRequest request = HttpRequest.newBuilder(URI.create(
						"https://cloud-api.yandex.net/v1/disk/resources?path=app:/&limit=100&fields=path,_embedded.items.name,_embedded.items.size,_embedded.items.modified"))
				.header("Authorization", "OAuth " + auth.accessToken())
				.build();
		HttpResponse<String> response = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
				.send(request, HttpResponse.BodyHandlers.ofString());
		if (response.statusCode() != 200) {
			System.out.println("Yandex Disk answered " + response.statusCode() + ": " + response.body());
			return;
		}
		JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
		System.out.println("FOLDER " + root.get("path").getAsString());
		for (JsonElement item : root.getAsJsonObject("_embedded").getAsJsonArray("items")) {
			JsonObject file = item.getAsJsonObject();
			System.out.println("FILE " + file.get("name").getAsString() + "  " + file.get("size").getAsLong() + " bytes  " + file.get("modified").getAsString());
		}
	}
}
