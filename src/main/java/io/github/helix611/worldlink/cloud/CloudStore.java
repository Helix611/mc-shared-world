package io.github.helix611.worldlink.cloud;

import java.io.IOException;
import java.nio.file.Path;

/** The few file operations the mod needs from a cloud. Files are found by name. */
public interface CloudStore {
	/** A file in the cloud; {@code md5} is the MD5 of its contents, in lower-case hex. */
	record Remote(String id, String md5) {
	}

	/** Returns the newest file with this name, or null. */
	Remote stat(String name) throws IOException, InterruptedException;

	/** Creates the file, or replaces its contents if one with this name exists. */
	void upload(String name, Path source) throws IOException, InterruptedException;

	/** Writes to a temporary file first, so a broken download never replaces {@code target}. */
	void download(String id, Path target) throws IOException, InterruptedException;

	void delete(String id) throws IOException, InterruptedException;

	default String find(String name) throws IOException, InterruptedException {
		Remote remote = stat(name);
		return remote == null ? null : remote.id();
	}
}
