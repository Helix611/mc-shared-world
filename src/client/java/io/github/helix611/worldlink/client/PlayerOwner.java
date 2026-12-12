package io.github.helix611.worldlink.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

/**
 * A world remembers which player is its single-player owner, and the next host would get that player's inventory
 * and position. Forgetting it makes everyone load their own.
 */
final class PlayerOwner {
	private PlayerOwner() {
	}

	static void forget(Path world) throws IOException {
		Path file = world.resolve("level.dat");
		if (!Files.exists(file)) {
			return;
		}
		CompoundTag root = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
		CompoundTag data = root.getCompoundOrEmpty("Data");
		if (data.remove("singleplayer_uuid") != null) {
			NbtIo.writeCompressed(root, file);
		}
	}
}
