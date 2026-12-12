package io.github.helix611.worldlink.net;

/** Runs the network check from the command line, without Minecraft. */
public final class NetDiagMain {
	private NetDiagMain() {
	}

	public static void main(String[] args) {
		NetworkDiagnostics.runAsync().join().format().forEach(System.out::println);
	}
}
