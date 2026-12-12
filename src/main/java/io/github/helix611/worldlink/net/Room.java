package io.github.helix611.worldlink.net;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * A world's permanent code. Everything is derived from it: the topic where players meet and the key that
 * encrypts what they leave there, so the public server sees neither the code nor anyone's address.
 */
public final class Room {
	private static final String PREFIX = "WL";
	/** No 0/O or 1/I, so a code can be read aloud. */
	private static final String ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
	private static final int LENGTH = 20;
	private static final SecureRandom RANDOM = new SecureRandom();

	private final String code;
	private final String topic;
	private final SecretKeySpec key;

	private final SecretKeySpec worldKey;

	/** Encrypts the world's copy in the cloud. Not the same key as the one for messages. */
	public SecretKeySpec worldKey() {
		return worldKey;
	}

	private Room(String body) {
		worldKey = new SecretKeySpec(hash("world:" + body), "AES");
		StringBuilder pretty = new StringBuilder(PREFIX);
		for (int i = 0; i < LENGTH; i += 5) {
			pretty.append('-').append(body, i, i + 5);
		}
		code = pretty.toString();
		topic = "worldlink/1/" + HexFormat.of().formatHex(hash("topic:" + body), 0, 16);
		key = new SecretKeySpec(hash("key:" + body), "AES");
	}

	public static Room create() {
		StringBuilder body = new StringBuilder(LENGTH);
		for (int i = 0; i < LENGTH; i++) {
			body.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
		}
		return new Room(body.toString());
	}

	/** Accepts the code with any spacing, dashes or letter case. */
	public static Room parse(String text) {
		String s = text == null ? "" : text.toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
		if (!s.startsWith(PREFIX) || s.length() != PREFIX.length() + LENGTH) {
			throw new IllegalArgumentException("Это не код мира: он выглядит как WL-XXXXX-XXXXX-XXXXX-XXXXX");
		}
		String body = s.substring(PREFIX.length());
		for (int i = 0; i < body.length(); i++) {
			if (ALPHABET.indexOf(body.charAt(i)) < 0) {
				throw new IllegalArgumentException("В коде мира не бывает символа " + body.charAt(i));
			}
		}
		return new Room(body);
	}

	public String code() {
		return code;
	}

	String joinTopic() {
		return topic + "/join";
	}

	String answerTopic(long sessionId) {
		return topic + "/answer/" + Long.toHexString(sessionId);
	}

	/** Encrypts a message and binds it to the topic it is sent on. */
	byte[] seal(String topicName, String message) {
		try {
			byte[] iv = new byte[12];
			RANDOM.nextBytes(iv);
			byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv, topicName).doFinal(message.getBytes(StandardCharsets.UTF_8));
			return ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array();
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Returns the message, or null if it was not written by someone who knows the code. */
	String open(String topicName, byte[] data) {
		if (data.length < 12 + 16) {
			return null;
		}
		try {
			Cipher c = cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(data, 12), topicName);
			return new String(c.doFinal(data, 12, data.length - 12), StandardCharsets.UTF_8);
		} catch (GeneralSecurityException e) {
			return null;
		}
	}

	private Cipher cipher(int mode, byte[] iv, String topicName) throws GeneralSecurityException {
		Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
		c.init(mode, key, new GCMParameterSpec(128, iv));
		c.updateAAD(topicName.getBytes(StandardCharsets.UTF_8));
		return c;
	}

	private static byte[] hash(String s) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(("worldlink:" + s).getBytes(StandardCharsets.UTF_8));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
