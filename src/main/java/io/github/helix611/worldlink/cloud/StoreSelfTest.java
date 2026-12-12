package io.github.helix611.worldlink.cloud;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/** Signs in if needed, then uploads, replaces, downloads and deletes a test file: gradlew storeTest --args=yandex */
public final class StoreSelfTest {
	public static void main(String[] args) throws Exception {
		Provider provider = args.length > 0 ? Provider.parse(args[0]) : Provider.GOOGLE;
		CloudAuth auth = signedIn(provider);
		CloudStore store = provider.store(auth);
		String name = "worldlink-selftest.bin";
		Path source = Files.createTempFile("worldlink", ".up");
		Path target = Files.createTempFile("worldlink", ".down");
		byte[] data = new byte[3_000_000];
		try {
			new Random(1).nextBytes(data);
			Files.write(source, data);
			store.upload(name, source);
			String first = store.find(name);
			new Random(2).nextBytes(data);
			Files.write(source, data);
			store.upload(name, source);
			CloudStore.Remote second = store.stat(name);
			require(first.equals(second.id()), "second upload replaced the same file");
			require(second.md5().length() == 32, "cloud reports an MD5");
			store.download(second.id(), target);
			require(Arrays.equals(data, Files.readAllBytes(target)), "downloaded bytes match");
			store.delete(second.id());
			require(store.find(name) == null, "file is gone after delete");
			System.out.println("ALL PASSED (" + provider.title + ")");
		} finally {
			Files.deleteIfExists(source);
			Files.deleteIfExists(target);
		}
	}

	/** The player's own sign-in for this cloud, made in the console if missing. */
	static CloudAuth signedIn(Provider provider) throws Exception {
		CloudAuth auth = new CloudAuth(provider, Path.of(System.getProperty("user.home"), ".worldlink", provider.key() + "-token"));
		if (!auth.signedIn()) {
			auth.signIn((url, code) -> {
				System.out.println("SIGN IN: open " + url + " and enter the code " + code);
				System.out.flush();
			});
		}
		System.out.println("signed in to " + provider.title);
		return auth;
	}

	static void require(boolean ok, String what) {
		if (!ok) {
			throw new AssertionError("FAILED: " + what);
		}
		System.out.println("ok: " + what);
	}
}
