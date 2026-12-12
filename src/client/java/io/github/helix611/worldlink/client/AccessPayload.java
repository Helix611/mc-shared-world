package io.github.helix611.worldlink.client;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** The owner hands a friend the access to the cloud copy, inside the game's own (encrypted) connection. */
record AccessPayload(String roomCode, String provider, String refreshToken) implements CustomPacketPayload {
	// "access2": the first version had no cloud name and must not be read as this one.
	static final Type<AccessPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("worldlink", "access2"));
	static final StreamCodec<RegistryFriendlyByteBuf, AccessPayload> CODEC = CustomPacketPayload.codec(
			(payload, buf) -> {
				buf.writeUtf(payload.roomCode);
				buf.writeUtf(payload.provider);
				buf.writeUtf(payload.refreshToken, 2048);
			},
			buf -> new AccessPayload(buf.readUtf(), buf.readUtf(), buf.readUtf(2048)));

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}

	/** Keeps the token out of logs. */
	@Override
	public String toString() {
		return "AccessPayload";
	}
}
