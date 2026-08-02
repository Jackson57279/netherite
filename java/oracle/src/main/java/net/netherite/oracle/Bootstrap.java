package net.netherite.oracle;

import net.fabricmc.api.ClientModInitializer;

/**
 * Client entrypoint. P1 wires the launch profile reader (successor to QLaunch),
 * Control (port 25575), Recorder, RegistryDump, GoldenHarness. P0 only proves
 * the toolchain: Loom resolves 1.21.11, genSources decompiles, runClient starts.
 */
public class Bootstrap implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        System.out.println("[netherite-oracle] loaded");
    }
}
