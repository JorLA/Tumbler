# Tumbler

An experimental, **non-cryptographic** random generator, built as a learning project around a custom 256-bit ARX
permutation.

| Mode | Factory | Reproducible | Notes |
|------|---------|--------------|-------|
| Seeded | `Tumbler.seeded(long)` | Yes | Only 2^64 possible sequences, so the seed can be brute-forced |
| Entropy | `Tumbler.fromEntropy()` | No | Starts from 32 bytes of `SecureRandom` output, mixes in 32 more every 2 MiB |

`Tumbler` implements `java.util.random.RandomGenerator`, so `nextInt(bound)`, `nextDouble()`, `nextBytes()` and the
rest come for free. Use `Random.from(tumbler)` when a `java.util.Random` is needed.

## Algorithm

The state is a 256-bit key `(k0, k1, k2, k3)` and a 64-bit block counter.

**Permutation** (16 rounds over four 64-bit words):

```
a += b ^ RC[r];   d = rotl(d ^ a, 29)
c += d;           b = rotl(b ^ c, 47)
a += b;           d = rotl(d ^ a, 13)
c += d;           b = rotl(b ^ c, 41)
(a, b, c, d) = (b, c, d, a)            // the words tumble through every role
```

- Every step can be undone, so the whole thing is a permutation.
- `RC[r] = (r + 1) * 0x9E3779B97F4A7C15` just makes each round different.
- Rotations were picked by hand. Without the ratchet, 3 rounds fails PractRand on some keys and 4 rounds passes on
  every key tested. Production uses 16 rounds, four times that. This is an engineering choice, not evidence of a
  statistical or cryptographic margin.

**Block**: `input = (k0, k1, k2 ^ counter, k3 ^ domain)`, then `block = permute(input) + input`.

**Domain tags** (`"TMB-SEED"`, `"TMB-OUT."`, `"TMB-RTCH"`) keep seeding, output and ratchet apart.

**Ratchet**: every 16 blocks (512 bytes), the key is replaced by a block computed from itself. The goal is that a
stolen state cannot rebuild past output, but that is not proven. In seeded mode it adds no entropy.

**Reseed** (entropy mode only): every 2 MiB, 32 bytes of `SecureRandom` output are XORed into the key before the
ratchet.

**Counter wrap**: after 2^64 blocks the counter wraps and ratcheting keeps going. In seeded mode the whole state is
finite and deterministic, so it must repeat eventually. The cycle length is unknown.

## Status

PractRand passes 256 GB at 16 rounds.
