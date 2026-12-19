package me.aleksilassila.litematica.printer.core.job;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobPoolTest {
    private static JobPool.Job<Long, String> job(long position, String key) {
        return new JobPool.Job<>(position, key);
    }

    @Test
    void discardingTheCurrentBucketReleasesItsPositionsForLaterRounds() {
        JobPool<Long, String> pool = new JobPool<>(UnaryOperator.<Long>identity());
        long generation = pool.generation();
        assertEquals(3, pool.publish(List.of(
                job(1L, "stone"), job(2L, "stone"), job(3L, "dirt")), generation));
        assertEquals(2, pool.bucketCount());

        JobPool.BucketSelection<Long, String> stone = pool.currentBucket();
        assertEquals("stone", stone.key());
        assertEquals(1L, pool.pollFromBucket("stone", stone.bucket()));
        assertEquals(2, pool.size());

        // The consumer gives up on the rest of the bucket, for example because the
        // material was found to be unavailable.
        assertEquals(1, pool.discardCurrentBucket());
        assertEquals(1, pool.size());
        assertEquals(1, pool.bucketCount());
        assertFalse(pool.contains(2L));
        assertEquals(0, pool.discardCurrentBucket());

        // The next bucket is served untouched.
        JobPool.BucketSelection<Long, String> dirt = pool.currentBucket();
        assertEquals("dirt", dirt.key());
        assertEquals(3L, pool.pollFromBucket("dirt", dirt.bucket()));
        assertEquals(0, pool.size());
        assertEquals(0, pool.bucketCount());

        // Released positions are accepted again by a later round of the same generation.
        assertEquals(2, pool.publish(List.of(job(2L, "stone"), job(1L, "stone")), generation));
        assertTrue(pool.contains(1L));
        assertTrue(pool.contains(2L));
    }

    @Test
    void discardingWithoutASelectionIsHarmless() {
        JobPool<Long, String> pool = new JobPool<>(UnaryOperator.<Long>identity());
        assertEquals(0, pool.discardCurrentBucket());
        assertEquals(0, pool.size());
    }
}
