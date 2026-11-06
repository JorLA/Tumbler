package org.jla.tumbler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.Serial;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Tumbler")
class TumblerTest {

    private static long[] take(Tumbler tumbler, int count) {
        return LongStream.generate(tumbler::nextLong).limit(count).toArray();
    }

    @Nested
    @DisplayName("Seeded mode")
    class SeededMode {

        @ParameterizedTest(name = "seed {0}")
        @ValueSource(longs = {0, 1, -1, 42, Long.MIN_VALUE, Long.MAX_VALUE})
        @DisplayName("replays the same sequence for the same seed, across ratchets")
        void replaysSameSequence(long seed) {
            int count = Tumbler.RATCHET_INTERVAL * Tumbler.BLOCK_WORDS * 3;
            assertArrayEquals(take(Tumbler.seeded(seed), count), take(Tumbler.seeded(seed), count));
        }

        @Test
        @DisplayName("matches the reference output, so the algorithm cannot change unnoticed")
        void matchesKnownAnswer() {
            assertArrayEquals(new long[]{KNOWN_0, KNOWN_1, KNOWN_2, KNOWN_3}, take(Tumbler.seeded(0), 4));
        }

        @Test
        @DisplayName("gives distinct sequences for consecutive seeds")
        void distinctForConsecutiveSeeds() {
            long distinctFirstValues = LongStream.range(0, 10_000)
                    .map(seed -> Tumbler.seeded(seed).nextLong())
                    .distinct()
                    .count();
            assertEquals(10_000, distinctFirstValues);
        }
    }

    @Nested
    @DisplayName("Block boundaries")
    class BlockBoundaries {

        private static final Tumbler.Variant FIXED_KEY =
                new Tumbler.Variant(Tumbler.ROUNDS, false, Tumbler.FeedForward.ADD);

        @Test
        @DisplayName("ratchets the key right after every 16th block")
        void ratchetsAfterInterval() {
            Tumbler ratcheting = Tumbler.seeded(5);
            Tumbler fixedKey = Tumbler.seeded(5, FIXED_KEY);
            int wordsBeforeRatchet = Tumbler.RATCHET_INTERVAL * Tumbler.BLOCK_WORDS;

            assertArrayEquals(take(fixedKey, wordsBeforeRatchet), take(ratcheting, wordsBeforeRatchet));
            assertNotEquals(fixedKey.nextLong(), ratcheting.nextLong());
        }

        @Test
        @DisplayName("keeps ratcheting when the counter wraps from Long.MAX_VALUE to Long.MIN_VALUE")
        void ratchetsAcrossCounterWrap() {
            // Two blocks before the wrap, then the counter becomes MIN_VALUE, a multiple of 16.
            long[] key = {1, 2, 3, 4};
            Tumbler ratcheting = Tumbler.withState(key, Long.MAX_VALUE - 1, Tumbler.Variant.PRODUCTION);
            Tumbler fixedKey = Tumbler.withState(key, Long.MAX_VALUE - 1, FIXED_KEY);
            int wordsBeforeWrap = 2 * Tumbler.BLOCK_WORDS;

            assertArrayEquals(take(fixedKey, wordsBeforeWrap), take(ratcheting, wordsBeforeWrap));
            assertNotEquals(fixedKey.nextLong(), ratcheting.nextLong());
        }
    }

    @Nested
    @DisplayName("Experiment variants")
    class ExperimentVariants {

        @Test
        @DisplayName("XOR feed-forward with zero rounds cancels the input out")
        void xorWithoutRoundsGivesZero() {
            Tumbler.Variant variant = new Tumbler.Variant(0, false, Tumbler.FeedForward.XOR);
            assertArrayEquals(new long[8], take(Tumbler.withState(new long[]{1, 2, 3, 4}, 0, variant), 8));
        }

        @ParameterizedTest(name = "{0} rounds")
        @ValueSource(ints = {3, 16})
        @DisplayName("ADD and XOR feed-forward give the same lowest bit, since bit 0 of an addition has no carry")
        void addAndXorShareLowestBit(int rounds) {
            long[] key = {1, 2, 3, 4};
            Tumbler add = Tumbler.withState(key, 0, new Tumbler.Variant(rounds, false, Tumbler.FeedForward.ADD));
            Tumbler xor = Tumbler.withState(key, 0, new Tumbler.Variant(rounds, false, Tumbler.FeedForward.XOR));

            for (int i = 0; i < 10_000; i++) {
                long a = add.nextLong();
                long x = xor.nextLong();
                assertEquals(a & 1, x & 1);
                if (i == 0) {
                    assertNotEquals(a, x);
                }
            }
        }

        @ParameterizedTest(name = "{0} words")
        @ValueSource(ints = {3, 5})
        @DisplayName("rejects a key that is not 4 words")
        void rejectsWrongKeyLength(int words) {
            assertThrows(IllegalArgumentException.class,
                    () -> Tumbler.withState(new long[words], 0, Tumbler.Variant.PRODUCTION));
        }
    }

    @Nested
    @DisplayName("Entropy mode")
    class EntropyMode {

        @Test
        @DisplayName("gives a different sequence on every instance")
        void differsPerInstance() {
            assertFalse(Arrays.equals(take(Tumbler.fromEntropy(), 8), take(Tumbler.fromEntropy(), 8)));
        }

        @Test
        @DisplayName("draws all its unpredictability from the entropy source")
        void dependsOnlyOnEntropy() {
            assertArrayEquals(
                    take(Tumbler.fromEntropy(new ScriptedEntropy(7)), 64),
                    take(Tumbler.fromEntropy(new ScriptedEntropy(7)), 64)
            );
        }

        @Test
        @DisplayName("absorbs fresh entropy exactly at the reseed interval")
        void reseedsAtInterval() {
            Tumbler constant = Tumbler.fromEntropy(new ScriptedEntropy(0));
            Tumbler changing = Tumbler.fromEntropy(new ScriptedEntropy(0, 1));
            int wordsBeforeReseed = Tumbler.RESEED_INTERVAL * Tumbler.BLOCK_WORDS;

            assertArrayEquals(take(constant, wordsBeforeReseed), take(changing, wordsBeforeReseed));
            assertNotEquals(constant.nextLong(), changing.nextLong());
        }
    }

    @Nested
    @DisplayName("Diffusion")
    class Diffusion {

        @Test
        @DisplayName("each input bit of the permutation flips each output bit with probability close to 1/2")
        void permutationAvalanche() {
            Random inputs = new Random(2026);
            int samples = 1_000;
            int[][] flips = new int[256][256];
            for (int s = 0; s < samples; s++) {
                long[] base = inputs.longs(Tumbler.BLOCK_WORDS).toArray();
                long[] reference = base.clone();
                Tumbler.tumble(reference, Tumbler.ROUNDS);
                for (int inBit = 0; inBit < 256; inBit++) {
                    long[] flipped = base.clone();
                    flipped[inBit / 64] ^= 1L << inBit;
                    Tumbler.tumble(flipped, Tumbler.ROUNDS);
                    for (int word = 0; word < Tumbler.BLOCK_WORDS; word++) {
                        for (long diff = flipped[word] ^ reference[word]; diff != 0; diff &= diff - 1) {
                            flips[inBit][word * 64 + Long.numberOfTrailingZeros(diff)]++;
                        }
                    }
                }
            }
            double worstBias = Arrays.stream(flips)
                    .flatMapToInt(Arrays::stream)
                    .mapToDouble(count -> Math.abs(count / (double) samples - 0.5))
                    .max()
                    .orElseThrow();
            assertTrue(worstBias < 0.1, "worst bias " + worstBias);
        }

        @Test
        @DisplayName("flipping one seed bit changes half of the output bits on average")
        void seedAvalanche() {
            Random seeds = new Random(1);
            long changedBits = 0;
            int trials = 0;
            for (int s = 0; s < 200; s++) {
                long seed = seeds.nextLong();
                long reference = Tumbler.seeded(seed).nextLong();
                for (int bit = 0; bit < 64; bit++, trials++) {
                    changedBits += Long.bitCount(reference ^ Tumbler.seeded(seed ^ (1L << bit)).nextLong());
                }
            }
            double average = changedBits / (double) trials;
            assertTrue(Math.abs(average - 32) < 0.5, "average changed bits " + average);
        }

        @ParameterizedTest(name = "rounds {0}")
        @ValueSource(ints = {-1, Tumbler.ROUNDS + 1})
        @DisplayName("rejects round counts it has no round constants for")
        void rejectsInvalidRounds(int rounds) {
            assertThrows(IllegalArgumentException.class, () -> Tumbler.tumble(new long[Tumbler.BLOCK_WORDS], rounds));
            assertThrows(IllegalArgumentException.class,
                    () -> new Tumbler.Variant(rounds, true, Tumbler.FeedForward.ADD));
        }
    }

    @Nested
    @DisplayName("Statistical quality")
    class StatisticalQuality {

        @ParameterizedTest(name = "seed {0}")
        @ValueSource(longs = {1, 2, 3})
        @DisplayName("byte frequencies pass a chi-square test")
        void uniformBytes(long seed) {
            byte[] bytes = new byte[1 << 20];
            Tumbler.seeded(seed).nextBytes(bytes);
            long[] counts = new long[256];
            for (byte value : bytes) {
                counts[value & 0xFF]++;
            }
            double expected = bytes.length / 256.0;
            double chiSquare = Arrays.stream(counts).mapToDouble(o -> (o - expected) * (o - expected) / expected).sum();
            // With 255 degrees of freedom, expect about 255 +/- 23. Too low is as suspicious as too high.
            assertTrue(chiSquare > 180 && chiSquare < 340, "chi-square " + chiSquare);
        }

        @ParameterizedTest(name = "seed {0}")
        @ValueSource(longs = {1, 2, 3})
        @DisplayName("every bit position is set half of the time")
        void balancedBits(long seed) {
            int samples = 100_000;
            int[] ones = new int[64];
            Tumbler tumbler = Tumbler.seeded(seed);
            for (int s = 0; s < samples; s++) {
                long value = tumbler.nextLong();
                for (int bit = 0; bit < 64; bit++) {
                    ones[bit] += (int) (value >>> bit) & 1;
                }
            }
            assertTrue(Arrays.stream(ones).allMatch(count -> Math.abs(count - samples / 2) < 800), Arrays.toString(ones));
        }

        @ParameterizedTest(name = "bound {0}")
        @ValueSource(ints = {1, 2, 7, 1_000, Integer.MAX_VALUE})
        @DisplayName("bounded integers stay within bounds")
        void boundedIntegers(int bound) {
            assertTrue(Tumbler.seeded(bound).ints(10_000, 0, bound).allMatch(value -> value >= 0 && value < bound));
        }
    }

    /** Fake entropy source: the n-th request is filled with {@code fills[n]}, the last value repeating afterwards. */
    private static final class ScriptedEntropy extends SecureRandom {
        @Serial
        private static final long serialVersionUID = 1L;
        private final int[] fills;
        private int calls;

        ScriptedEntropy(int... fills) {
            this.fills = fills;
        }

        @Override
        public void nextBytes(byte[] bytes) {
            Arrays.fill(bytes, (byte) fills[Math.min(calls++, fills.length - 1)]);
        }
    }

    private static final long KNOWN_0 = 0x7671FB8C37D9BEBFL;
    private static final long KNOWN_1 = 0x1F7AB80B8396B8ADL;
    private static final long KNOWN_2 = 0x709698F4A49578A5L;
    private static final long KNOWN_3 = 0xCEA625FC6245813EL;
}
