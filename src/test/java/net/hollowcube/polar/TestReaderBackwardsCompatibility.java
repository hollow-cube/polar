package net.hollowcube.polar;

import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.world.DimensionType;
import net.minestom.server.world.biome.Biome;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.channels.Channels;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TestReaderBackwardsCompatibility {

    static {
        MinecraftServer.init();
    }

    @Test
    void testVersion1() {
        runTest(1);
    }

    @Test
    void testVersion2() {
        runTest(2);
    }

    @Test
    void testVersion3() {
        runTest(3);
    }

    @Test
    void testVersion4() {
        runTest(4);
    }

    @Test
    void testVersion5() {
        runTest(5);
    }

    @Test
    void testCellBiomesUpscaledToBlocks() throws Exception {
        // Written by version 7: section y=0 of chunk 0,0 has 4x4x4 cell biomes [plains, desert, forest][i % 3]
        var worldData = TestReaderBackwardsCompatibility.class
            .getResourceAsStream("/backward/7-biomes.polar")
            .readAllBytes();
        var biomes = new Object[] {Biome.PLAINS, Biome.DESERT, Biome.FOREST};

        var loaded = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD);
        loaded.setChunkLoader(new PolarLoader(PolarReader.read(worldData)));
        loaded.loadChunk(0, 0).join();

        var streamed = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD);
        PolarLoader
            .streamLoad(
                streamed,
                Channels.newChannel(new ByteArrayInputStream(worldData)),
                worldData.length,
                null,
                null,
                false
            )
            .join();

        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    var expected = biomes[((x >> 2) + (z >> 2) * 4 + (y >> 2) * 16) % 3];
                    assertEquals(expected, loaded.getBiome(x, y, z), x + "," + y + "," + z);
                    assertEquals(expected, streamed.getBiome(x, y, z), x + "," + y + "," + z);
                }
            }
        }
    }

    private static void runTest(int version) {
        var is = TestReaderBackwardsCompatibility.class.getResourceAsStream(
            "/backward/" + version + ".polar"
        );
        assertNotNull(is);

        var worldData = assertDoesNotThrow(is::readAllBytes);
        var world = assertDoesNotThrow(() -> PolarReader.read(worldData));
        assertNotNull(world);

        assertEquals(32 * 32, world.chunks().size());

        var chunk = world.chunkAt(5, 5);
        assertNotNull(chunk);
        assertEquals(0, chunk.blockEntities().size());

        var section = chunk.sections()[7];
        var expectedPalette = new String[] {
            "granite",
            "stone",
            "diorite",
            "gravel",
            "coal_ore",
            "copper_ore",
            "iron_ore",
            "dirt",
        };
        assertArrayEquals(expectedPalette, section.blockPalette());
    }

}
