package io.github.helix611.worldlink.cloud;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * A world folder as one encrypted file: a zip cut into chunks, each sealed with AES-GCM. The chunk number is in
 * the IV and the "last chunk" mark is authenticated, so chunks cannot be reordered or cut off unnoticed.
 */
public final class WorldPackage {
	private static final byte[] MAGIC = {'W', 'L', 'W', '1'};
	private static final int CHUNK = 1 << 20;
	private static final int TAG = 16;

	private WorldPackage() {
	}

	/** The world must not be open in the game while it is packed. */
	public static void pack(Path world, Path target, SecretKey key) throws IOException {
		try (OutputStream out = new Sealer(Files.newOutputStream(target), key);
				ZipOutputStream zip = new ZipOutputStream(out)) {
			Files.walkFileTree(world, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
					// The game's lock file belongs to this computer.
					if (!file.getFileName().toString().equals("session.lock")) {
						zip.putNextEntry(new ZipEntry(world.relativize(file).toString().replace('\\', '/')));
						Files.copy(file, zip);
						zip.closeEntry();
					}
					return FileVisitResult.CONTINUE;
				}
			});
		}
	}

	/**
	 * Replaces {@code world} with the packaged one. The old folder is moved to {@code backup} (which must not exist),
	 * and nothing is touched unless the whole package decrypts.
	 */
	public static void unpack(Path source, Path world, Path backup, SecretKey key) throws IOException {
		Path fresh = world.resolveSibling(world.getFileName() + ".worldlink-new");
		deleteTree(fresh);
		Files.createDirectories(fresh);
		try {
			try (InputStream in = new Opener(Files.newInputStream(source), key)) {
				ZipInputStream zip = new ZipInputStream(in);
				for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
					Path file = fresh.resolve(entry.getName()).normalize();
					if (!file.startsWith(fresh)) {
						throw new IOException("Bad file name in the world package: " + entry.getName());
					}
					Files.createDirectories(file.getParent());
					Files.copy(zip, file);
				}
				// The zip reader stops before its own end; read on so that a cut-off package is noticed.
				in.transferTo(OutputStream.nullOutputStream());
			}
			boolean hadWorld = Files.exists(world);
			if (hadWorld) {
				Files.createDirectories(backup.toAbsolutePath().getParent());
				Files.move(world, backup);
			}
			try {
				Files.move(fresh, world, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException e) {
				if (hadWorld) {
					Files.move(backup, world);
				}
				throw e;
			}
		} finally {
			deleteTree(fresh);
		}
	}

	private static void deleteTree(Path root) throws IOException {
		if (!Files.exists(root)) {
			return;
		}
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				Files.delete(file);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
				Files.delete(dir);
				return FileVisitResult.CONTINUE;
			}
		});
	}

	private static byte[] crypt(int mode, SecretKey key, byte[] prefix, int index, boolean last, byte[] data, int length)
			throws IOException {
		try {
			Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
			c.init(mode, key, new GCMParameterSpec(TAG * 8, ByteBuffer.allocate(12).put(prefix).putInt(index).array()));
			c.updateAAD(new byte[] {(byte) (last ? 1 : 0)});
			return c.doFinal(data, 0, length);
		} catch (GeneralSecurityException e) {
			throw new IOException("Wrong world code or damaged world package", e);
		}
	}

	private static final class Sealer extends OutputStream {
		private final DataOutputStream out;
		private final SecretKey key;
		private final byte[] prefix = new byte[8];
		private final byte[] buffer = new byte[CHUNK];
		private int filled;
		private int index;
		private boolean closed;

		Sealer(OutputStream target, SecretKey key) throws IOException {
			this.out = new DataOutputStream(target);
			this.key = key;
			new SecureRandom().nextBytes(prefix);
			out.write(MAGIC);
			out.write(prefix);
		}

		@Override
		public void write(int b) throws IOException {
			write(new byte[] {(byte) b}, 0, 1);
		}

		@Override
		public void write(byte[] data, int offset, int length) throws IOException {
			while (length > 0) {
				if (filled == CHUNK) {
					flushChunk(false);
				}
				int n = Math.min(length, CHUNK - filled);
				System.arraycopy(data, offset, buffer, filled, n);
				filled += n;
				offset += n;
				length -= n;
			}
		}

		private void flushChunk(boolean last) throws IOException {
			byte[] sealed = crypt(Cipher.ENCRYPT_MODE, key, prefix, index++, last, buffer, filled);
			out.writeBoolean(last);
			out.writeInt(sealed.length);
			out.write(sealed);
			filled = 0;
		}

		@Override
		public void close() throws IOException {
			if (!closed) {
				closed = true;
				try (out) {
					flushChunk(true);
				}
			}
		}
	}

	private static final class Opener extends InputStream {
		private final DataInputStream in;
		private final SecretKey key;
		private final byte[] prefix = new byte[8];
		private byte[] chunk = new byte[0];
		private int position;
		private int index;
		private boolean last;

		Opener(InputStream source, SecretKey key) throws IOException {
			this.in = new DataInputStream(source);
			this.key = key;
			byte[] magic = in.readNBytes(MAGIC.length);
			if (!Arrays.equals(magic, MAGIC)) {
				in.close();
				throw new IOException("This is not a world package");
			}
			in.readFully(prefix);
		}

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
		}

		@Override
		public int read(byte[] data, int offset, int length) throws IOException {
			if (length == 0) {
				return 0;
			}
			while (position == chunk.length) {
				if (last) {
					return -1;
				}
				last = in.readBoolean();
				int size = in.readInt();
				if (size < TAG || size > CHUNK + TAG) {
					throw new IOException("Damaged world package");
				}
				byte[] sealed = in.readNBytes(size);
				if (sealed.length != size) {
					throw new EOFException("The world package is cut off");
				}
				chunk = crypt(Cipher.DECRYPT_MODE, key, prefix, index++, last, sealed, size);
				position = 0;
			}
			int n = Math.min(length, chunk.length - position);
			System.arraycopy(chunk, position, data, offset, n);
			position += n;
			return n;
		}

		@Override
		public void close() throws IOException {
			in.close();
		}
	}
}
