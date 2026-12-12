package io.github.helix611.worldlink.cloud;

import io.github.helix611.worldlink.net.Room;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A note on Drive saying who has the world open, refreshed while they play. It is advisory: the protection against
 * losing a newer world is in {@link CloudSync}; this only warns before two people start playing apart.
 */
public final class CloudLock {
	public static final long REFRESH_SECONDS = 60;
	/** A note not refreshed for this long was left by a game that crashed. */
	private static final long STALE_MILLIS = 5 * 60_000;

	private final DriveClient drive;
	private final String name;
	private final String ownerId;
	private final String ownerName;

	public CloudLock(DriveClient drive, Room room, String ownerId, String ownerName) {
		this.drive = drive;
		this.name = "worldlink-" + CloudSync.id(room) + ".lock";
		this.ownerId = ownerId;
		this.ownerName = ownerName;
	}

	/** Returns the name of another player who has the world open, or null. */
	public String holder() throws IOException, InterruptedException {
		String id = drive.find(name);
		if (id == null) {
			return null;
		}
		Path file = Files.createTempFile("worldlink", ".lock");
		try {
			drive.download(id, file);
			String[] parts = Files.readString(file).split("\n", 3);
			boolean theirs = parts.length == 3 && !parts[0].equals(ownerId)
					&& System.currentTimeMillis() - Long.parseLong(parts[1]) < STALE_MILLIS;
			return theirs ? parts[2] : null;
		} finally {
			Files.deleteIfExists(file);
		}
	}

	/** Takes or refreshes the lock. Returns null on success, otherwise who has it. */
	public String acquire() throws IOException, InterruptedException {
		String other = holder();
		if (other != null) {
			return other;
		}
		Path file = Files.createTempFile("worldlink", ".lock");
		try {
			Files.writeString(file, ownerId + "\n" + System.currentTimeMillis() + "\n" + ownerName);
			drive.upload(name, file);
		} finally {
			Files.deleteIfExists(file);
		}
		return null;
	}

	/** Removes the lock if it is this player's. */
	public void release() throws IOException, InterruptedException {
		String id = drive.find(name);
		if (id != null && holder() == null) {
			drive.delete(id);
		}
	}
}
