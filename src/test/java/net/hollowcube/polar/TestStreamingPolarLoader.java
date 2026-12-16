package net.hollowcube.polar;

import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.block.Block;
import net.minestom.server.world.DimensionType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.channels.Channels;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestStreamingPolarLoader {

    static {
        MinecraftServer.init();
    }

    @Test
    void testLoadsSameBlocks() {
        var world = new PolarWorld();
        var loader = new PolarLoader(world);
        var source = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD, loader);
        source.loadChunk(0, 0).join();
        var blocks = List.of(
                Block.AIR,
                Block.STONE,
                Block.DIRT,
                Block.OAK_LOG,
                Block.GLASS,
                Block.COBBLESTONE
        );
        var random = new Random(1);
        for (int y = 0; y < 32; y++) {
            // The second section has more block types than the smallest palette holds
            var choices = y < 16 ? blocks.subList(0, 3) : blocks;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    source.setBlock(x, y, z, choices.get(random.nextInt(choices.size())));
                }
            }
        }
        loader.saveChunk(source.getChunk(0, 0));
        var bytes = PolarWriter.write(world);

        var instance = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD);
        PolarLoader
                .streamLoad(
                        instance,
                        Channels.newChannel(new ByteArrayInputStream(bytes)),
                        bytes.length,
                        null,
                        null,
                        true
                )
                .join();

        for (int y = 0; y < 32; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(source.getBlock(x, y, z), instance.getBlock(x, y, z));
                }
            }
        }
    }

    @Test
    void testDuplicatePaletteEntriesAreMerged() {
        // Section 0 is air/stone/dirt, section 1 is air/glass
        var blocks = List.of(Block.AIR, Block.STONE, Block.DIRT);
        var world = savedWorld((x, y, z) -> {
            if (y < 16) return blocks.get((x + y + z) % 3);
            return (x + z) % 2 == 0 ? Block.AIR : Block.GLASS;
        });
        // Rename entries so each palette ends up with duplicates
        // sections()[4] and [5] correlate to chunk sections 0 and 1
        replacePaletteEntry(world.chunkAt(0, 0).sections()[4], "minecraft:dirt", "stone");
        replacePaletteEntry(world.chunkAt(0, 0).sections()[5], "minecraft:glass", "air");
        var worldBytes = PolarWriter.write(world);

        var loaded = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD);
        loaded.setChunkLoader(new PolarLoader(PolarReader.read(worldBytes)));
        var streamed = streamLoad(worldBytes);

        for (var chunk : List.of(loaded.loadChunk(0, 0).join(), streamed.getChunk(0, 0))) {
            // Dirt became stone, so each block is either air or stone
            var stoneAndDirt = chunk.getSection(0).blockPalette();
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        var expected = (x + y + z) % 3 == 0 ? Block.AIR : Block.STONE;
                        assertEquals(expected.stateId(), stoneAndDirt.get(x, y, z));
                    }
                }
            }
            // Counts would be off if the duplicate entries weren't merged
            int air = airCount();
            assertEquals(4096 - air, stoneAndDirt.count());
            assertEquals(4096 - air, stoneAndDirt.count(Block.STONE.stateId()));
            assertEquals(air, stoneAndDirt.count(Block.AIR.stateId()));

            // Glass became air so the palette collapses to a single value
            var allAir = chunk.getSection(1).blockPalette();
            assertEquals(0, allAir.count());
            assertEquals(4096, allAir.count(Block.AIR.stateId()));
        }
    }

    @Test
    void testOutOfRangeBlockIndexFailsToLoad() {
        var blocks = List.of(Block.AIR, Block.STONE, Block.DIRT);
        var world = savedWorld((x, y, z) -> y < 16 ? blocks.get((x + y + z) % 3) : Block.AIR);
        var section = world.chunkAt(0, 0).sections()[4];
        assertEquals(3, section.blockPalette().length);
        // Index 3 is past the end of the 3-entry palette, but still fits in the 2 bits written per index
        section.blockData()[0] = 3;
        var worldBytes = PolarWriter.write(world);

        // Both loaders should reject it rather than load a broken palette
        var instance = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD);
        var loader = new PolarLoader(PolarReader.read(worldBytes));
        assertThrows(IllegalStateException.class, () -> loader.loadChunk(instance, 0, 0));

        var failure = assertThrows(CompletionException.class, () -> streamLoad(worldBytes));
        assertInstanceOf(IllegalStateException.class, failure.getCause());
    }

    private interface BlockAt {
        Block get(int x, int y, int z);
    }

    private static int airCount() {
        int air = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if ((x + y + z) % 3 == 0) air++;
                }
            }
        }
        return air;
    }

    // Builds chunk (0, 0) from blockAt for y 0-31 then writes and reads it.
    private static PolarWorld savedWorld(BlockAt blockAt) {
        var loader = new PolarLoader(new PolarWorld());
        var source = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD, loader);
        source.loadChunk(0, 0).join();
        for (int y = 0; y < 32; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    source.setBlock(x, y, z, blockAt.get(x, y, z));
                }
            }
        }
        loader.saveChunk(source.getChunk(0, 0));
        return PolarReader.read(PolarWriter.write(loader.world()));
    }

    private static void replacePaletteEntry(PolarSection section, String from, String to) {
        var palette = section.blockPalette();
        int index = Arrays.asList(palette).indexOf(from);
        assertTrue(index >= 0, "missing " + from + " in " + Arrays.toString(palette));
        palette[index] = to;
    }

    private static InstanceContainer streamLoad(byte[] worldBytes) {
        var instance = new InstanceContainer(UUID.randomUUID(), DimensionType.OVERWORLD);
        PolarLoader
                .streamLoad(
                        instance,
                        Channels.newChannel(new ByteArrayInputStream(worldBytes)),
                        worldBytes.length,
                        null,
                        null,
                        true
                ).join();
        return instance;
    }
}
