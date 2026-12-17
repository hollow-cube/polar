package net.hollowcube.polar;

import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.world.DimensionType;
import net.minestom.server.world.biome.Biome;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.channels.Channels;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TestCustomBiomes {

    static {
        MinecraftServer.init();
    }

    @Test
    void testWriteRead() {
        var world = new PolarWorld();

        var wa = new PolarWorldAccess() {
            @Override
            public int getBiomeId(@NotNull String name) {
                return "test:biome".equals(name) ? 1000 : PolarWorldAccess.super.getBiomeId(name);
            }

            @Override
            public @NotNull String getBiomeName(int id) {
                return id == 1000 ? "test:biome" : PolarWorldAccess.super.getBiomeName(id);
            }
        };
        var loader = new PolarLoader(world).setWorldAccess(wa);
        var instance = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD, loader);
        var chunk = instance.loadChunk(0, 0).join();
        chunk.getSection(0).biomePalette().fill(1000);

        loader.saveChunk(chunk);

        var newInstance = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD, loader);
        var newChunk = loader.loadChunk(newInstance, 0, 0);

        assertEquals(1000, newChunk.getSection(0).biomePalette().get(2, 2, 2));
    }

    @Test
    void testPerBlockBiomesRoundTrip() {
        var registry = MinecraftServer.getBiomeRegistry();
        var biomes = new int[] {
            registry.getId(Biome.PLAINS),
            registry.getId(Biome.DESERT),
            registry.getId(Biome.FOREST),
        };

        var loader = new PolarLoader(new PolarWorld());
        var instance = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD, loader);
        var chunk = instance.loadChunk(0, 0).join();
        var jungle = registry.getId(Biome.JUNGLE);
        var palette = chunk.getSection(0).biomePalette();
        // Set one at a time so the palette stays indirect, setAll goes straight to direct mode.
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    palette.set(
                        x,
                        y,
                        z,
                        x == 0 && y == 0 && z == 0 ? jungle : biomes[(x + y + z) % 3]
                    );
                }
            }
        }
        // Jungle stays in the palette without being used anywhere, so it should not be saved.
        palette.set(0, 0, 0, biomes[0]);
        loader.saveChunk(chunk);

        var worldBytes = PolarWriter.write(loader.world());
        var savedSection = PolarReader.read(worldBytes).chunkAt(0, 0).sections()[4];
        assertEquals(PolarSection.BIOME_PALETTE_SIZE, savedSection.biomeData().length);
        assertEquals(3, savedSection.biomePalette().length);

        var loaded = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD);
        loaded.setChunkLoader(new PolarLoader(PolarReader.read(worldBytes)));
        var loadedSection = loaded.loadChunk(0, 0).join().getSection(0);

        var streamed = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD);
        PolarLoader
            .streamLoad(
                streamed,
                Channels.newChannel(new ByteArrayInputStream(worldBytes)),
                worldBytes.length,
                null,
                null,
                false
            )
            .join();
        var streamedSection = streamed.getChunk(0, 0).getSection(0);

        int plainsCount = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    var expected = biomes[(x + y + z) % 3];
                    if (expected == biomes[0]) plainsCount++;
                    assertEquals(expected, loadedSection.biomePalette().get(x, y, z));
                    assertEquals(expected, streamedSection.biomePalette().get(x, y, z));
                }
            }
        }
        assertEquals(plainsCount, loadedSection.biomePalette().count(biomes[0]));
        assertEquals(plainsCount, streamedSection.biomePalette().count(biomes[0]));
    }

}
