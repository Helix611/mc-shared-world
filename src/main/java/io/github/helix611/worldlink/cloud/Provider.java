package io.github.helix611.worldlink.cloud;

import java.util.Locale;
import java.util.Map;

/** A cloud the player can keep worlds in. Each one is signed in with a short code typed in any browser. */
public enum Provider {
	GOOGLE("Google Диск", "google-client.json",
			"https://oauth2.googleapis.com/device/code", "https://oauth2.googleapis.com/token",
			// Only the files the mod created itself.
			"https://www.googleapis.com/auth/drive.file"),
	YANDEX("Яндекс Диск", "yandex-client.json",
			"https://oauth.yandex.ru/device/code", "https://oauth.yandex.ru/token",
			// Only the folder Приложения/WorldLink.
			"cloud_api:disk.app_folder");

	public final String title;
	final String clientResource;
	final String deviceUrl;
	final String tokenUrl;
	final String scope;

	Provider(String title, String clientResource, String deviceUrl, String tokenUrl, String scope) {
		this.title = title;
		this.clientResource = clientResource;
		this.deviceUrl = deviceUrl;
		this.tokenUrl = tokenUrl;
		this.scope = scope;
	}

	/** Lower-case name used in commands and file names. */
	public String key() {
		return name().toLowerCase(Locale.ROOT);
	}

	public static Provider parse(String key) {
		return valueOf(key.trim().toUpperCase(Locale.ROOT));
	}

	/** The form that asks whether the player has entered the code yet. */
	Map<String, String> pollForm(String clientId, String clientSecret, String deviceCode) {
		return switch (this) {
			case GOOGLE -> Map.of("client_id", clientId, "client_secret", clientSecret,
					"device_code", deviceCode, "grant_type", "urn:ietf:params:oauth:grant-type:device_code");
			case YANDEX -> Map.of("client_id", clientId, "client_secret", clientSecret,
					"code", deviceCode, "grant_type", "device_code");
		};
	}

	public CloudStore store(CloudAuth auth) {
		return switch (this) {
			case GOOGLE -> new DriveClient(auth);
			case YANDEX -> new YandexDiskClient(auth);
		};
	}
}
