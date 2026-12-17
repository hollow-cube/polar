package net.hollowcube.polar;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minestom.server.instance.palette.Palette;
import net.minestom.server.utils.validate.Check;

import java.util.Arrays;

final class PaletteUtil {
    private PaletteUtil() {}

    public static int bitsToRepresent(int n) {
        Check.argCondition(n < 1, "n must be greater than 0");
        return Integer.SIZE - Integer.numberOfLeadingZeros(n);
    }

    static boolean indicesInRange(int[] indices, int paletteSize) {
        for (int index : indices) {
            if (index < 0 || index >= paletteSize) return false;
        }
        return true;
    }

    /**
     * Bulk loads the palette rather than setting each block one at a time (which is much faster than calling #set 4096 times).
     * <p>
     * Duplicate values are merged first as {@link Palette#load}'s count and replace would only see one of them.
     */
    static void load(Palette palette, int minBitsPerEntry, int[] values, int[] indices) {
        Check.argCondition(
            indices.length != palette.maxSize(),
            "Expected " + palette.maxSize() + " palette indices, got " + indices.length
        );
        var uniqueIndices = new Int2IntOpenHashMap(values.length);
        uniqueIndices.defaultReturnValue(-1);

        int[] unique = new int[values.length];
        int[] remap = new int[values.length];
        int size = 0;
        // Dedupe the palette and record where each original entry ends up
        for (int i = 0; i < values.length; i++) {
            int existing = uniqueIndices.putIfAbsent(values[i], size);
            if (existing == -1) {
                unique[size] = values[i];
                remap[i] = size++;
            } else {
                remap[i] = existing;
            }
        }

        // Only one distinct value so just fill the palette with it
        if (size == 1) {
            palette.fill(unique[0]);
            return;
        }

        // Duplicates are now removed. Shrink the palette and point indices at the deduped entries
        if (size < values.length) {
            values = Arrays.copyOf(unique, size);
            int[] remapped = new int[indices.length];
            for (int i = 0; i < indices.length; i++) remapped[i] = remap[indices[i]];
            indices = remapped;
        }
        int bitsPerEntry = Math.max(minBitsPerEntry, bitsToRepresent(values.length - 1));
        palette.load(values, pack(indices, bitsPerEntry));
    }

    public static long[] pack(int[] ints, int bitsPerEntry) {
        int intsPerLong = (int) Math.floor(64d / bitsPerEntry);
        long[] longs = new long[(int) Math.ceil(ints.length / (double) intsPerLong)];

        long mask = (1L << bitsPerEntry) - 1L;
        for (int i = 0; i < longs.length; i++) {
            for (int intIndex = 0; intIndex < intsPerLong; intIndex++) {
                int bitIndex = intIndex * bitsPerEntry;
                int intActualIndex = intIndex + i * intsPerLong;
                if (intActualIndex < ints.length) {
                    longs[i] |= (ints[intActualIndex] & mask) << bitIndex;
                }
            }
        }

        return longs;
    }

    public static void unpack(int[] out, long[] in, int bitsPerEntry) {
        assert in.length != 0 : "unpack input array is zero";

        var intsPerLong = Math.floor(64d / bitsPerEntry);
        var intsPerLongCeil = (int) Math.ceil(intsPerLong);

        long mask = (1L << bitsPerEntry) - 1L;
        for (int i = 0; i < out.length; i++) {
            int longIndex = i / intsPerLongCeil;
            int subIndex = i % intsPerLongCeil;

            out[i] = (int) ((in[longIndex] >>> (bitsPerEntry * subIndex)) & mask);
        }
    }
}
