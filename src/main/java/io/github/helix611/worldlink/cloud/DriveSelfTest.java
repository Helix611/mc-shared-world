package io.github.helix611.worldlink.cloud;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/** Signs in if needed, then uploads, replaces, downloads and deletes a test file: gradlew driveTest */
public final class DriveSelfTest {
	public static void main(String[] args) throws Exception {
		GoogleAuth auth = new GoogleAuth(Path.of(System.getProperty("user.home"), ".worldlink", "google-token"));
		if (!auth.signedIn()) {
			auth.signIn((url, code) -> {
				System.out.println("SIGN IN: open " + url + " and enter the code " + code);
				System.out.flush();
			});
		}
		System.out.println("signed in");

		DriveClient drive = new DriveClient(auth);
		String name = "worldlink-selftest.bin";
		Path source = Files.createTempFile("worldlink", ".up");
		Path target = Files.createTempFile("worldlink", ".down");
		byte[] data = new byte[3_000_000];
		try {
			new Random(1).nextBytes(data);
			Files.write(source, data);
			String first = drive.upload(name, source);
			new Random(2).nextBytes(data);
			Files.write(source, data);
			String second = drive.upload(name, source);
			require(first.equals(second), "second upload replaced the same file");
			require(second.equals(drive.find(name)), "file is found by name");
			drive.download(second, target);
			require(Arrays.equals(data, Files.readAllBytes(target)), "downloaded bytes match");
			drive.delete(second);
			require(drive.find(name) == null, "file is gone after delete");
			System.out.println("ALL PASSED");
		} finally {
			Files.deleteIfExists(source);
			Files.deleteIfExists(target);
		}
	}

	private static void require(boolean ok, String what) {
		if (!ok) {
			throw new AssertionError("FAILED: " + what);
		}
		System.out.println("ok: " + what);
	}
}
