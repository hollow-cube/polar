package net.hollowcube.polar;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.hollowcube.polar.PolarSection.LightContent;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.builder.arguments.minecraft.ArgumentBlockState;
import net.minestom.server.command.builder.exception.ArgumentSyntaxException;
import net.minestom.server.exception.ExceptionManager;
import net.minestom.server.instance.*;
import net.minestom.server.instance.block.Block;
import net.minestom.server.instance.block.BlockManager;
import net.minestom.server.instance.light.LightCompute;
import net.minestom.server.instance.palette.Palette;
import net.minestom.server.network.NetworkBuffer;
import net.minestom.server.utils.validate.Check;
import net.minestom.server.world.DimensionType;
import net.minestom.server.world.biome.Biome;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static net.minestom.server.instance.Chunk.CHUNK_SECTION_SIZE;

@SuppressWarnings("UnstableApiUsage")
public class PolarLoader implements ChunkLoader {
    static final Logger logger = LoggerFactory.getLogger(PolarLoader.class);
    private static final BlockManager BLOCK_MANAGER = MinecraftServer.getBlockManager();
    private static final ExceptionManager EXCEPTION_HANDLER = MinecraftServer.getExceptionManager();

    /**
     * Loads a polar world into an instance in a streaming manner.
     *
     * <p>This method significantly reduces the memory overhead of loading a world and should generally be preferrable.
     * It is still in an experimental state and could have issues. It also accesses some internal Minestom APIs and
     * as such only works with {@link InstanceContainer} and is more prone to issues across Minestom versions.</p>
     *
     * @param instance The instance to load the world data into, all chunks in the polar world will be replaced.
     * @param is       The input stream to read the polar world data from. The stream will be closed after reading.
     * @return A future that completes when the world has been fully loaded.
     */
    @ApiStatus.Experimental
    public static @NotNull CompletableFuture<Void> streamLoad(
        @NotNull InstanceContainer instance,
        @NotNull ReadableByteChannel is,
        long fileSize,
        @Nullable PolarDataConverter dataConverter,
        @Nullable PolarWorldAccess worldAccess,
        boolean loadLighting
    ) {
        final var loader = new StreamingPolarLoader(
            instance,
            Objects.requireNonNullElse(dataConverter, PolarDataConverter.NOOP),
            worldAccess,
            loadLighting
        );
        final var future = new CompletableFuture<Void>();
        Thread.startVirtualThread(() -> {
            try {
                loader.loadAllSequential(is, fileSize);
                future.complete(null);
            } catch (Throwable e) {
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    private final Map<String, Block> blockReadCache = new ConcurrentHashMap<>();
    private final Map<String, Integer> biomeReadCache = new ConcurrentHashMap<>();
    private final Map<Integer, String> biomeWriteCache = new ConcurrentHashMap<>();

    private final Path savePath;
    private final ReentrantReadWriteLock worldDataLock = new ReentrantReadWriteLock();
    private final PolarWorld worldData;

    private PolarWorldAccess worldAccess = PolarWorldAccess.DEFAULT;
    private boolean parallel = false;
    private boolean loadLighting = true;

    private int plainsBiomeId = 0; // Always 0 in minestom

    public PolarLoader(@NotNull Path path) throws IOException {
        this(
            path,
            Files.exists(path) ? PolarReader.read(Files.readAllBytes(path)) : new PolarWorld()
        );
    }

    public PolarLoader(@NotNull Path savePath, @NotNull PolarWorld worldData) {
        this.savePath = savePath;
        this.worldData = worldData;
    }

    public PolarLoader(@NotNull InputStream inputStream) throws IOException {
        try (inputStream) {
            this.worldData = PolarReader.read(inputStream.readAllBytes());
            this.savePath = null;
        }
    }

    public PolarLoader(@NotNull PolarWorld world) {
        this.worldData = world;
        this.savePath = null;
    }

    public @NotNull PolarWorld world() {
        return worldData;
    }

    @Contract("_ -> this")
    public @NotNull PolarLoader setWorldAccess(@NotNull PolarWorldAccess worldAccess) {
        this.worldAccess = worldAccess;

        this.plainsBiomeId = this.worldAccess.getBiomeId(Biome.PLAINS.name());
        if (this.plainsBiomeId == -1) {
            throw new IllegalStateException("Plains biome not found");
        }

        return this;
    }

    /**
     * Sets the loader to save and load in parallel.
     * <br/><br/>
     * The Polar loader on its own supports parallel load out of the box, but
     * a user implementation of {@link PolarWorldAccess} may not support parallel
     * operations, so care must be taken when enabling this option.
     *
     * @param parallel True to load and save chunks in parallel, false otherwise.
     * @return this
     */
    @Contract("_ -> this")
    public @NotNull PolarLoader setParallel(boolean parallel) {
        this.parallel = parallel;
        return this;
    }

    @Contract("_ -> this")
    public @NotNull PolarLoader setLoadLighting(boolean loadLighting) {
        this.loadLighting = loadLighting;
        return this;
    }

    // Loading

    @Override
    public boolean supportsParallelLoading() {
        return parallel;
    }

    @Override
    public void loadInstance(@NotNull Instance instance) {
        var userData = worldData.userData();
        if (userData.length > 0) {
            worldAccess.loadWorldData(instance, NetworkBuffer.wrap(userData, 0, userData.length));
        }
    }

    @Override
    public @Nullable Chunk loadChunk(@NotNull Instance instance, int chunkX, int chunkZ) {
        // Only need to lock for this tiny part, chunks are immutable.
        worldDataLock.readLock().lock();
        var chunkData = worldData.chunkAt(chunkX, chunkZ);
        worldDataLock.readLock().unlock();
        if (chunkData == null) return null;

        // We are making the assumption here that the chunk height is the same as this world.
        // Polar includes world height metadata in the prelude and assumes all chunks match
        // those values. We check that the dimension settings match in #loadInstance, so
        // here it can be ignored/assumed.

        // Load the chunk
        var chunk = instance.getChunkSupplier().createChunk(instance, chunkX, chunkZ);
        chunk.lockWriteLock();
        try {
            int sectionY = chunk.getMinSection();
            for (var sectionData : chunkData.sections()) {
                if (sectionData.isEmpty()) {
                    sectionY++;
                    continue;
                }

                var section = chunk.getSection(sectionY);
                loadSection(sectionData, section);
                sectionY++;
            }

            for (var blockEntity : chunkData.blockEntities()) {
                loadBlockEntity(chunk, blockEntity);
            }

            worldAccess.loadHeightmaps(chunk, chunkData.heightmaps());

            var userData = chunkData.userData();
            if (userData.length > 0) {
                worldAccess.loadChunkData(chunk, NetworkBuffer.wrap(userData, 0, userData.length));
            }
        } finally {
            chunk.unlockWriteLock();
        }

        return chunk;
    }

    static void loadBlocks(Palette palette, int[] blockPalette, int[] indices) {
        Check.stateCondition(
            !PaletteUtil.indicesInRange(indices, blockPalette.length),
            "Invalid block palette index. This is probably a corrupted world."
        );
        PaletteUtil.load(palette, Palette.BLOCK_PALETTE_MIN_BITS, blockPalette, indices);
    }

    private void loadSection(@NotNull PolarSection sectionData, @NotNull Section section) {
        // assumed that section is _not_ empty

        // Blocks
        var rawBlockPalette = sectionData.blockPalette();
        var blockPalette = new Block[rawBlockPalette.length];
        for (int i = 0; i < rawBlockPalette.length; i++) {
            blockPalette[i] = blockReadCache.computeIfAbsent(
                rawBlockPalette[i],
                PolarLoader::parseBlockState
            );
        }
        if (blockPalette.length == 1) {
            section.blockPalette().fill(blockPalette[0].stateId());
        } else {
            int[] stateIds = new int[blockPalette.length];
            for (int i = 0; i < blockPalette.length; i++) stateIds[i] = blockPalette[i].stateId();
            loadBlocks(section.blockPalette(), stateIds, sectionData.blockData());
        }

        // Biomes
        var rawBiomePalette = sectionData.biomePalette();
        var biomePalette = new int[rawBiomePalette.length];
        for (int i = 0; i < rawBiomePalette.length; i++) {
            biomePalette[i] = biomeReadCache.computeIfAbsent(rawBiomePalette[i], name -> {
                var biomeId = this.worldAccess.getBiomeId(name);
                if (biomeId == -1) {
                    logger.error("Failed to find biome: {}", name);
                    biomeId = plainsBiomeId;
                }
                return biomeId;
            });
        }
        if (biomePalette.length == 1) {
            section.biomePalette().fill(biomePalette[0]);
        } else {
            var paletteData = sectionData.biomeData();
            if (!PaletteUtil.indicesInRange(paletteData, biomePalette.length)) {
                logger.error(
                    "Invalid biome palette index. This is probably a corrupted world, "
                        + "but it has been loaded with plains instead. No data has been written."
                );
                int plainsIndex = biomePalette.length;
                biomePalette = Arrays.copyOf(biomePalette, plainsIndex + 1);
                biomePalette[plainsIndex] = plainsBiomeId;
                paletteData = paletteData.clone();
                for (int i = 0; i < paletteData.length; i++) {
                    if (paletteData[i] < 0 || paletteData[i] >= plainsIndex)
                        paletteData[i] = plainsIndex;
                }
            }
            PaletteUtil.load(
                section.biomePalette(),
                Palette.BIOME_PALETTE_MIN_BITS,
                biomePalette,
                paletteData
            );
        }

        // Light
        if (loadLighting && sectionData.blockLightContent() != LightContent.MISSING)
            UnsafeOps.unsafeUpdateBlockLightArray(
                section.blockLight(),
                getLightArray(sectionData.blockLightContent(), sectionData.blockLight())
            );
        if (loadLighting && sectionData.skyLightContent() != LightContent.MISSING)
            UnsafeOps.unsafeUpdateSkyLightArray(
                section.skyLight(),
                getLightArray(sectionData.skyLightContent(), sectionData.skyLight())
            );
    }

    private static @NotNull Block parseBlockState(@NotNull String state) {
        try {
            return ArgumentBlockState.staticParse(state);
        } catch (ArgumentSyntaxException e) {
            logger.error("Failed to parse block state: {} ({})", state, e.getMessage());
            return Block.AIR;
        }
    }

    static byte[] getLightArray(@NotNull LightContent content, byte @Nullable [] data) {
        return switch (content) {
            case MISSING -> null;
            case EMPTY -> LightCompute.EMPTY_CONTENT;
            case FULL -> LightCompute.CONTENT_FULLY_LIT;
            case PRESENT -> data;
        };
    }

    static @NotNull Block createBlockEntity(
        @NotNull Chunk chunk,
        @NotNull PolarChunk.BlockEntity blockEntity
    ) {
        // Fetch the block type, we can ignore Handler/NBT since we are about to replace it
        var block = chunk.getBlock(
            blockEntity.x(),
            blockEntity.y(),
            blockEntity.z(),
            Block.Getter.Condition.TYPE
        );
        if (blockEntity.id() != null)
            block = block.withHandler(BLOCK_MANAGER.getHandlerOrDummy(blockEntity.id()));
        if (blockEntity.data() != null) block = block.withNbt(blockEntity.data());
        return block;
    }

    static void loadBlockEntity(@NotNull Chunk chunk, @NotNull PolarChunk.BlockEntity blockEntity) {
        var block = createBlockEntity(chunk, blockEntity);
        chunk.setBlock(blockEntity.x(), blockEntity.y(), blockEntity.z(), block);
    }

    // Unloading/saving

    @Override
    public boolean supportsParallelSaving() {
        return parallel;
    }

    @Override
    public void saveInstance(@NotNull Instance instance) {
        worldData.userData(NetworkBuffer.makeArray(b -> worldAccess.saveWorldData(instance, b)));
        DimensionType dimensionType = MinecraftServer.getDimensionTypeRegistry().get(
            instance.getDimensionType()
        );

        byte minSection = (byte) (dimensionType.minY() / CHUNK_SECTION_SIZE);

        byte maxSection = (byte) (dimensionType.maxY() / CHUNK_SECTION_SIZE - 1);

        if (minSection == this.worldData.minSection()
            && this.worldData.maxSection() == maxSection) {
            saveChunks(instance.getChunks());
            return;
        }

        worldDataLock.writeLock().lock();

        worldData.setSectionCount(minSection, maxSection);

        worldDataLock.writeLock().unlock();

        saveChunks(instance.getChunks());
    }

    @Override
    public void unloadChunk(Chunk chunk) {
        updateChunkData(new Short2ObjectOpenHashMap<>(), chunk);
    }

    @Override
    public void saveChunks(@NotNull Collection<Chunk> chunks) {
        var blockCache = new Short2ObjectOpenHashMap<String>();

        // Update state of each chunk locally
        chunks.forEach(c -> updateChunkData(blockCache, c));

        // Write the file to disk
        if (savePath != null) {
            try {
                Files.write(
                    savePath,
                    PolarWriter.write(worldData),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
                );
            } catch (IOException e) {
                EXCEPTION_HANDLER.handleException(new RuntimeException("Failed to save world", e));
            }
        }
    }

    /// Dump the biome palette at once rather than as a per-cell visitor
    private int @Nullable [] saveBiomes(Palette biomes, List<String> namesOut) {
        int singleBiome = biomes.singleValue();
        if (singleBiome != -1) {
            namesOut.add(biomeWriteCache.computeIfAbsent(singleBiome, worldAccess::getBiomeName));
            return null;
        }

        int bitsPerEntry = biomes.bitsPerEntry();
        boolean direct = bitsPerEntry > Palette.BIOME_PALETTE_MAX_BITS;
        var data = new int[PolarSection.BIOME_PALETTE_SIZE];
        PaletteUtil.unpack(data, Objects.requireNonNull(biomes.indexedValues()), bitsPerEntry);

        var polarIndices = new Int2IntOpenHashMap();
        polarIndices.defaultReturnValue(-1);
        var nameIndices = new HashMap<String, Integer>();
        for (int i = 0; i < data.length; i++) {
            int entry = data[i];
            int polarIndex = polarIndices.get(entry);
            if (polarIndex == -1) {
                int biomeId = direct ? entry : biomes.paletteIndexToValue(entry);
                var name = biomeWriteCache.computeIfAbsent(biomeId, worldAccess::getBiomeName);
                polarIndex = nameIndices.computeIfAbsent(name, _ -> {
                    namesOut.add(name);
                    return namesOut.size() - 1;
                });
                polarIndices.put(entry, polarIndex);
            }
            data[i] = polarIndex;
        }
        return namesOut.size() > 1 ? data : null;
    }

    private void updateChunkData(
        @NotNull Short2ObjectMap<String> blockCache,
        @NotNull Chunk chunk
    ) {
        var dimension = chunk.getInstance().getCachedDimensionType();

        var blockEntities = new ArrayList<PolarChunk.BlockEntity>();
        var sections = new PolarSection[dimension.height() / CHUNK_SECTION_SIZE];
        assert sections.length == chunk.getSections().size() : "World height mismatch";

        var heightmaps = new int[PolarChunk.MAX_HEIGHTMAPS][];

        var userData = new byte[0];

        chunk.lockWriteLock();
        try {
            for (int i = 0; i < sections.length; i++) {
                int sectionY = i + chunk.getMinSection();
                var section = chunk.getSection(sectionY);
                //todo check if section is empty and skip

                var blockPalette = new ArrayList<String>();
                int[] blockData = null;
                if (section.blockPalette().count() == 0) {
                    // Short circuit empty palette
                    blockPalette.add("air");
                } else {
                    var localBlockData = new int[PolarSection.BLOCK_PALETTE_SIZE];

                    section.blockPalette().getAll((x, sectionLocalY, z, blockStateId) -> {
                        final int blockIndex = x + sectionLocalY * 16 * 16 + z * 16;

                        // Section palette
                        var namespace = blockCache.computeIfAbsent(
                            (short) blockStateId,
                            _ -> blockToString(Block.fromStateId(blockStateId))
                        );
                        int paletteId = blockPalette.indexOf(namespace);
                        if (paletteId == -1) {
                            paletteId = blockPalette.size();
                            blockPalette.add(namespace);
                        }
                        localBlockData[blockIndex] = paletteId;
                    });

                    blockData = localBlockData;

                    // Block entities
                    for (int sectionLocalY = 0; sectionLocalY
                        < CHUNK_SECTION_SIZE; sectionLocalY++) {
                        for (int z = 0; z < Chunk.CHUNK_SIZE_Z; z++) {
                            for (int x = 0; x < Chunk.CHUNK_SIZE_X; x++) {
                                int y = sectionLocalY + sectionY * CHUNK_SECTION_SIZE;
                                var block = chunk.getBlock(x, y, z, Block.Getter.Condition.CACHED);
                                if (block == null) continue;

                                var handlerId = block.handler() == null
                                    ? null
                                    : block.handler().getKey().asString();
                                if (handlerId != null || block.hasNbt()) {
                                    blockEntities.add(
                                        new PolarChunk.BlockEntity(x, y, z, handlerId, block.nbt())
                                    );
                                }
                            }
                        }
                    }
                }

                var biomePalette = new ArrayList<String>();
                int[] biomeData = saveBiomes(section.biomePalette(), biomePalette);

                byte[] blockLight = section.blockLight().array();
                byte[] skyLight = section.skyLight().array();

                sections[i] = new PolarSection(
                    blockPalette.toArray(new String[0]),
                    blockData,
                    biomePalette.toArray(new String[0]),
                    biomeData,
                    getLightContent(blockLight),
                    blockLight,
                    getLightContent(skyLight),
                    skyLight
                );
            }

            worldAccess.saveHeightmaps(chunk, heightmaps);

            userData = NetworkBuffer.makeArray(b -> worldAccess.saveChunkData(chunk, b));
        } finally {
            chunk.unlockWriteLock();
        }

        worldDataLock.writeLock().lock();
        worldData.updateChunkAt(
            chunk.getChunkX(),
            chunk.getChunkZ(),
            new PolarChunk(
                chunk.getChunkX(),
                chunk.getChunkZ(),
                sections,
                blockEntities,
                heightmaps,
                userData
            )
        );
        worldDataLock.writeLock().unlock();
    }

    private @NotNull LightContent getLightContent(byte @Nullable [] data) {
        if (data == null) return LightContent.MISSING;
        if (data.length == 0 || Arrays.equals(data, LightCompute.EMPTY_CONTENT))
            return LightContent.EMPTY;
        if (Arrays.equals(data, LightCompute.CONTENT_FULLY_LIT)) return LightContent.FULL;
        return LightContent.PRESENT;
    }

    @Override
    public void saveChunk(@NotNull Chunk chunk) {
        saveChunks(List.of(chunk));
    }

    private @NotNull String blockToString(@NotNull Block block) {
        var builder = new StringBuilder(block.name());
        if (block.properties().isEmpty()) return builder.toString();

        builder.append('[');
        for (var entry : block.properties().entrySet()) {
            builder.append(entry.getKey()).append('=').append(entry.getValue()).append(',');
        }
        builder.deleteCharAt(builder.length() - 1);
        builder.append(']');

        return builder.toString();
    }
}
