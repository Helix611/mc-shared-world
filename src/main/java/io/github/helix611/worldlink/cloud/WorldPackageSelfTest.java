package io.github.helix611.worldlink.cloud;

import io.github.helix611.worldlink.net.Room;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/** Packs a made-up world and unpacks it again, including damaged packages: gradlew worldTest */
public final class WorldPackageSelfTest {
	public static void main(String[] args) throws Exception {
		Path dir = Files.createTempDirectory("worldlink-test");
		Path world = Files.createDirectories(dir.resolve("world"));
		Files.createDirectories(world.resolve("region"));
		byte[] region = new byte[5_000_000];
		new Random(1).nextBytes(region);
		Files.write(world.resolve("region/r.0.0.mca"), region);
		Files.writeString(world.resolve("level.dat"), "version one");
		Files.writeString(world.resolve("session.lock"), "lock");

		Room room = Room.create();
		Path packed = dir.resolve("world.wlw");
		WorldPackage.pack(world, packed, room.worldKey());
		Files.writeString(world.resolve("level.dat"), "local changes");

		Path backup = dir.resolve("backups/first");
		mustFail(() -> WorldPackage.unpack(packed, world, backup, Room.create().worldKey()), "another world's code is refused");
		byte[] bytes = Files.readAllBytes(packed);
		Path broken = dir.resolve("broken.wlw");
		Files.write(broken, Arrays.copyOf(bytes, bytes.length - 100));
		mustFail(() -> WorldPackage.unpack(broken, world, backup, room.worldKey()), "a cut-off package is refused");
		bytes[bytes.length / 2] ^= 1;
		Files.write(broken, bytes);
		mustFail(() -> WorldPackage.unpack(broken, world, backup, room.worldKey()), "a changed package is refused");
		require(Files.readString(world.resolve("level.dat")).equals("local changes"), "failures left the world alone");

		WorldPackage.unpack(packed, world, backup, Room.parse(room.code()).worldKey());
		require(Files.readString(world.resolve("level.dat")).equals("version one"), "world restored");
		require(Arrays.equals(region, Files.readAllBytes(world.resolve("region/r.0.0.mca"))), "region file matches");
		require(!Files.exists(world.resolve("session.lock")), "lock file was not packed");
		require(Files.readString(backup.resolve("level.dat")).equals("local changes"), "previous world kept as backup");
		System.out.println("ALL PASSED (temporary files in " + dir + ")");
	}

	private interface Action {
		void run() throws IOException;
	}

	private static void mustFail(Action action, String what) {
		try {
			action.run();
		} catch (IOException expected) {
			require(true, what);
			return;
		}
		require(false, what);
	}

	private static void require(boolean ok, String what) {
		if (!ok) {
			throw new AssertionError("FAILED: " + what);
		}
		System.out.println("ok: " + what);
	}
}
