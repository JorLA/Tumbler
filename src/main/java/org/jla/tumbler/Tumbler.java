package org.jla.tumbler;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;
import java.util.random.RandomGenerator;
import java.util.stream.LongStream;

/**
 * Tumbler: an experimental, non-cryptographic random generator.
 */
public final class Tumbler implements RandomGenerator {

    static final int ROUNDS = 16;
    static final int BLOCK_WORDS = 4;
    static final int RATCHET_INTERVAL = 16;      // blocks, 512 bytes
    static final int RESEED_INTERVAL = 1 << 16;  // blocks, 2 MiB

    // Multiples of 2^64 / golden ratio, a well-known constant: they just make each round different.
    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
    private static final long[] ROUND_CONSTANTS = LongStream.rangeClosed(1, ROUNDS).map(i -> i * GOLDEN_GAMMA).toArray();

    // One tag per use of compress(), to keep seeding, output and ratchet apart.
    private static final long SEED_DOMAIN = tag("TMB-SEED");
    private static final long OUTPUT_DOMAIN = tag("TMB-OUT.");
    private static final long RATCHET_DOMAIN = tag("TMB-RTCH");

    /** How the permutation output is combined with its input. Production uses ADD. */
    enum FeedForward { ADD, XOR, NONE }

    /** Generator settings. Only PRODUCTION is public; the others are weakened on purpose, for experiments. */
    record Variant(int rounds, boolean ratcheting, FeedForward feedForward) {
        static final Variant PRODUCTION = new Variant(ROUNDS, true, FeedForward.ADD);

        Variant {
            validateRounds(rounds);
            Objects.requireNonNull(feedForward, "feedForward");
        }
    }

    private final long[] key = new long[BLOCK_WORDS];
    private final long[] block = new long[BLOCK_WORDS];
    private final SecureRandom entropy;
    private final Variant variant;
    private long blocks;
    private int index = BLOCK_WORDS;

    private Tumbler(SecureRandom entropy, Variant variant) {
        this.entropy = entropy;
        this.variant = Objects.requireNonNull(variant, "variant");
    }

    /** Reproducible: the same seed always gives the same sequence. */
    public static Tumbler seeded(long seed) {
        return seeded(seed, Variant.PRODUCTION);
    }

    static Tumbler seeded(long seed, Variant variant) {
        Tumbler tumbler = new Tumbler(null, variant);
        tumbler.key[0] = seed;
        tumbler.compress(tumbler.key, 0, SEED_DOMAIN, tumbler.key);
        return tumbler;
    }

    /** Not reproducible: the key comes from {@link SecureRandom}. */
    public static Tumbler fromEntropy() {
        return fromEntropy(new SecureRandom());
    }

    static Tumbler fromEntropy(SecureRandom entropy) {
        Tumbler tumbler = new Tumbler(Objects.requireNonNull(entropy, "entropy"), Variant.PRODUCTION);
        tumbler.absorbEntropy();
        tumbler.ratchet();
        return tumbler;
    }

    /** For tests and experiments: starts from a given key and counter, so variants can be compared from the same state. */
    static Tumbler withState(long[] key, long block, Variant variant) {
        Objects.requireNonNull(key, "key");
        if (key.length != BLOCK_WORDS) {
            throw new IllegalArgumentException("key must have " + BLOCK_WORDS + " words");
        }
        Tumbler tumbler = new Tumbler(null, variant);
        System.arraycopy(key, 0, tumbler.key, 0, BLOCK_WORDS);
        tumbler.blocks = block;
        return tumbler;
    }

    @Override
    public synchronized long nextLong() {
        if (index == BLOCK_WORDS) {
            refill();
        }
        return block[index++];
    }

    private void refill() {
        compress(key, blocks++, OUTPUT_DOMAIN, block);
        index = 0;
        // In Java modulo also gives 0 for negative multiples, so this keeps working when the counter wraps.
        if (variant.ratcheting() && blocks % RATCHET_INTERVAL == 0) {
            if (entropy != null && blocks % RESEED_INTERVAL == 0) {
                absorbEntropy();
            }
            ratchet();
        }
    }

    private void ratchet() {
        compress(key, blocks, RATCHET_DOMAIN, key);
    }

    private void absorbEntropy() {
        byte[] fresh = new byte[BLOCK_WORDS * Long.BYTES];
        entropy.nextBytes(fresh);
        ByteBuffer words = ByteBuffer.wrap(fresh);
        for (int i = 0; i < BLOCK_WORDS; i++) {
            key[i] ^= words.getLong();
        }
        Arrays.fill(fresh, (byte) 0);
    }

    /** Writes the permutation of the input, combined with the input, into {@code out}. */
    private void compress(long[] key, long counter, long domain, long[] out) {
        long k0 = key[0];
        long k1 = key[1];
        long k2 = key[2] ^ counter;
        long k3 = key[3] ^ domain;
        out[0] = k0;
        out[1] = k1;
        out[2] = k2;
        out[3] = k3;
        permute(out, variant.rounds());
        switch (variant.feedForward()) {
            case ADD -> {
                out[0] += k0;
                out[1] += k1;
                out[2] += k2;
                out[3] += k3;
            }
            case XOR -> {
                out[0] ^= k0;
                out[1] ^= k1;
                out[2] ^= k2;
                out[3] ^= k3;
            }
            case NONE -> {
            }
        }
    }

    /**
     * The ARX permutation. Every step can be undone, so two different states never give the same result.
     * Rotation amounts and round count were picked by hand; {@code analysis/README.md} shows how many rounds are needed.
     */
    static void tumble(long[] state, int rounds) {
        validateRounds(rounds);
        permute(state, rounds);
    }

    private static void permute(long[] state, int rounds) {
        long a = state[0];
        long b = state[1];
        long c = state[2];
        long d = state[3];
        for (int r = 0; r < rounds; r++) {
            a += b ^ ROUND_CONSTANTS[r];
            d = Long.rotateLeft(d ^ a, 29);
            c += d;
            b = Long.rotateLeft(b ^ c, 47);
            a += b;
            d = Long.rotateLeft(d ^ a, 13);
            c += d;
            b = Long.rotateLeft(b ^ c, 41);

            // Shift roles, so every word goes through every position.
            long tumbled = a;
            a = b;
            b = c;
            c = d;
            d = tumbled;
        }
        state[0] = a;
        state[1] = b;
        state[2] = c;
        state[3] = d;
    }

    private static void validateRounds(int rounds) {
        if (rounds < 0 || rounds > ROUNDS) {
            throw new IllegalArgumentException("rounds must be between 0 and " + ROUNDS + ": " + rounds);
        }
    }

    private static long tag(String eightAsciiChars) {
        return ByteBuffer.wrap(eightAsciiChars.getBytes(StandardCharsets.US_ASCII)).getLong();
    }
}
