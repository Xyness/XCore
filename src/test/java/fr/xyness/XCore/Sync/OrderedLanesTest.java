package fr.xyness.XCore.Sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class OrderedLanesTest {

    @Test
    void tasksOfOneKeyRunInSubmissionOrder() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            OrderedLanes lanes = new OrderedLanes(pool, 8);
            int keys = 20, perKey = 500;
            Map<String, List<Integer>> seen = new ConcurrentHashMap<>();
            CountDownLatch done = new CountDownLatch(keys * perKey);
            for (int i = 0; i < perKey; i++) {
                for (int k = 0; k < keys; k++) {
                    String key = "player-" + k;
                    int n = i;
                    lanes.execute(key, () -> {
                        seen.computeIfAbsent(key, x -> Collections.synchronizedList(new ArrayList<>())).add(n);
                        done.countDown();
                    });
                }
            }
            assertTrue(done.await(20, TimeUnit.SECONDS), "every task ran");
            for (int k = 0; k < keys; k++) {
                List<Integer> order = seen.get("player-" + k);
                assertEquals(perKey, order.size());
                for (int i = 0; i < perKey; i++) assertEquals(i, order.get(i), "order of player-" + k);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aFailingTaskDoesNotStopItsLane() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            OrderedLanes lanes = new OrderedLanes(pool, 1);
            CountDownLatch done = new CountDownLatch(1);
            lanes.execute("k", () -> { throw new IllegalStateException("boom"); });
            lanes.execute("k", done::countDown);
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }
}
