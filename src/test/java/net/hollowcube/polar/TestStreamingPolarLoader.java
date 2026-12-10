package net.hollowcube.polar;

import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.block.Block;
import net.minestom.server.world.DimensionType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.channels.Channels;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
