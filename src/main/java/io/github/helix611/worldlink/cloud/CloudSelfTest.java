package io.github.helix611.worldlink.cloud;

import io.github.helix611.worldlink.net.Room;

import java.nio.file.Files;
import java.nio.file.Path;

/** Two made-up computers sharing one world through a real cloud: gradlew cloudTest --args=yandex */
public final class CloudSelfTest {
	public static void main(String[] args) throws Exception {
		Provider provider = args.length > 0 ? Provider.parse(args[0]) : Provider.GOOGLE;
		CloudAuth auth = StoreSelfTest.signedIn(provider);
		require(auth.signedIn(), "signed in");
		CloudStore drive = provider.store(auth);
		CloudSync sync = new CloudSync(drive);
		Room room = Room.create();
		Path dir = Files.createTempDirectory("worldlink-cloud");
		Path first = Files.createDirectories(dir.resolve("first/world"));
		Path second = dir.resolve("second/world");
		Files.createDirectories(second.getParent());
		try {
			require(sync.download(second, dir.resolve("b0"), room) == CloudSync.Download.NOT_IN_CLOUD, "nothing in the cloud yet");
			CloudSync.enable(first);
			save(sync, first, room, "one", CloudSync.Upload.SAVED);
			require(sync.download(second, dir.resolve("b1"), room) == CloudSync.Download.DOWNLOADED, "second computer gets the world");
			require(Files.readString(second.resolve("level.dat")).equals("one"), "contents match");
			require(sync.download(second, dir.resolve("b2"), room) == CloudSync.Download.UP_TO_DATE, "no repeat download");
			save(sync, second, room, "two", CloudSync.Upload.SAVED);
			save(sync, first, room, "stale", CloudSync.Upload.CONFLICT);
			require(sync.download(first, dir.resolve("b3"), room) == CloudSync.Download.DOWNLOADED, "first computer catches up");
			require(Files.readString(first.resolve("level.dat")).equals("two"), "newer world survived the stale upload");
			require(Files.readString(dir.resolve("b3/level.dat")).equals("stale"), "stale world kept as backup");
			CloudLock mine = new CloudLock(drive, room, "pc-1", "Alice");
			CloudLock theirs = new CloudLock(drive, room, "pc-2", "Bob");
			require(mine.acquire() == null, "first player takes the lock");
			require("Alice".equals(theirs.acquire()), "second player is told who has it");
			theirs.release();
			require("Alice".equals(theirs.holder()), "another player cannot release it");
			require(mine.acquire() == null, "owner refreshes it");
			mine.release();
			require(theirs.acquire() == null, "free after release");
			theirs.release();
			System.out.println("ALL PASSED (" + provider.title + ")");
		} finally {
			cleanUp(drive, "worldlink-" + CloudSync.id(room) + ".wlw");
			if (sync.conflictName() != null) {
				cleanUp(drive, sync.conflictName());
			}
		}
	}

	private static void save(CloudSync sync, Path world, Room room, String text, CloudSync.Upload expected) throws Exception {
		Files.writeString(world.resolve("level.dat"), text);
		Path packed = Files.createTempFile("worldlink", ".wlw");
		WorldPackage.pack(world, packed, room.worldKey());
		require(sync.upload(packed, world, room) == expected, "upload of '" + text + "' gives " + expected);
		Files.delete(packed);
	}

	private static void cleanUp(CloudStore drive, String name) throws Exception {
		for (String id; (id = drive.find(name)) != null; ) {
			drive.delete(id);
		}
	}

	private static void require(boolean ok, String what) {
		if (!ok) {
			throw new AssertionError("FAILED: " + what);
		}
		System.out.println("ok: " + what);
	}
}
