package io.github.anshulsonone.subsync.engine;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class SchedulerLockTest {

    /** 64 "pods" released at the same instant race for one key: exactly one wins, every time. */
    @RepeatedTest(50)
    void exactlyOneOfManyConcurrentCallersWins() throws Exception {
        SchedulerLock lock = new SchedulerLock();
        int pods = 64;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(pods);
        for (int i = 0; i < pods; i++) {
            String name = "pod-" + i;
            pool.submit(() -> {
                start.await();
                if (lock.tryClaim("dailyDigest_2026-11-01", name)) winners.incrementAndGet();
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(winners.get()).isEqualTo(1);
    }

    @Test
    void eachPeriodHasItsOwnKey() {
        SchedulerLock lock = new SchedulerLock();
        assertThat(lock.tryClaim("digest_2026-11-01", "a")).isTrue();
        assertThat(lock.tryClaim("digest_2026-11-01", "b")).isFalse();
        assertThat(lock.tryClaim("digest_2026-11-02", "b")).isTrue();
        assertThat(lock.holder("digest_2026-11-01").owner()).isEqualTo("a");
    }
}
