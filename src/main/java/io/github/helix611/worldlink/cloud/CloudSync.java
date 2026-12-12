package io.github.helix611.worldlink.cloud;

import io.github.helix611.worldlink.net.Room;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Keeps a world folder and its copy on Drive in step. The folder remembers which cloud copy it came from, so an
 * outdated world never overwrites a newer one.
 */
public final class CloudSync {
	/** Present in worlds saved to the cloud; holds the checksum of the last copy this folder was in step with. */
	private static final String MARKER = "worldlink-cloud.txt";

	public enum Upload { SAVED, CONFLICT }

	/** Name of the copy made by the last conflicting upload. */
	private String conflictName;

	public String conflictName() {
		return conflictName;
	}

	public enum Download { DOWNLOADED, UP_TO_DATE, NOT_IN_CLOUD }

	private final DriveClient drive;

	public CloudSync(DriveClient drive) {
		this.drive = drive;
	}

	public static boolean enabled(Path world) {
		return Files.exists(world.resolve(MARKER));
	}

	public static void enable(Path world) throws IOException {
		if (!enabled(world)) {
			Files.writeString(world.resolve(MARKER), "");
		}
	}

	/** Short public name of a world, which does not reveal its code. */
	public static String id(Room room) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256")
					.digest(("worldlink:file:" + room.code()).getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(hash, 0, 8);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Uploads an already packed world. On a conflict it is stored beside the newer copy, not over it. */
	public Upload upload(Path packed, Path world, Room room) throws IOException, InterruptedException {
		String name = "worldlink-" + id(room) + ".wlw";
		DriveClient.Remote remote = drive.stat(name);
		if (remote != null && !remote.md5().equals(Files.readString(world.resolve(MARKER)))) {
			conflictName = "worldlink-" + id(room) + "-conflict-" + System.currentTimeMillis() + ".wlw";
			drive.upload(conflictName, packed);
			return Upload.CONFLICT;
		}
		drive.upload(name, packed);
		Files.writeString(world.resolve(MARKER), drive.stat(name).md5());
		return Upload.SAVED;
	}

	/** Stores a packed world beside the main copy without touching it. */
	public Upload uploadCopy(Path packed, Room room) throws IOException, InterruptedException {
		conflictName = "worldlink-" + id(room) + "-conflict-" + System.currentTimeMillis() + ".wlw";
		drive.upload(conflictName, packed);
		return Upload.CONFLICT;
	}

	/** True if the cloud holds a copy this folder has not seen. */
	public boolean outdated(Path world, Room room) throws IOException, InterruptedException {
		DriveClient.Remote remote = drive.stat("worldlink-" + id(room) + ".wlw");
		return remote != null && !remote.md5().equals(Files.readString(world.resolve(MARKER)));
	}

	/** Brings the folder up to the cloud copy. The world must not be open. */
	public Download download(Path world, Path backup, Room room) throws IOException, InterruptedException {
		DriveClient.Remote remote = drive.stat("worldlink-" + id(room) + ".wlw");
		if (remote == null) {
			return Download.NOT_IN_CLOUD;
		}
		if (enabled(world) && remote.md5().equals(Files.readString(world.resolve(MARKER)))) {
			return Download.UP_TO_DATE;
		}
		Path packed = Files.createTempFile("worldlink", ".wlw");
		try {
			drive.download(remote.id(), packed);
			WorldPackage.unpack(packed, world, backup, room.worldKey());
		} finally {
			Files.deleteIfExists(packed);
		}
		Files.writeString(world.resolve(MARKER), remote.md5());
		return Download.DOWNLOADED;
	}
}
