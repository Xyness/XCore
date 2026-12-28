package fr.xyness.XCore.Sync;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs tasks on a shared executor, in the order they were submitted for the same key.
 *
 * <p>Sync messages used to be handed to the work pool one by one, so two messages about the same
 * player or entry could run side by side and finish in the wrong order: a {@code PLAYER_JOIN}
 * handled after the {@code PLAYER_QUIT} that followed it left a ghost player. A key always maps to
 * the same lane, and a lane runs one task at a time, in order. Different lanes still run in
 * parallel, so a slow listener does not hold up every channel.</p>
 */
final class OrderedLanes {

    private final Executor executor;
    private final Lane[] lanes;

    /**
     * @param executor Where the tasks run.
     * @param count    How many lanes, at least 1.
     */
    OrderedLanes(Executor executor, int count) {
        this.executor = executor;
        this.lanes = new Lane[Math.max(1, count)];
        for (int i = 0; i < lanes.length; i++) lanes[i] = new Lane();
    }

    /**
     * Queues a task behind every earlier task of the same key.
     *
     * @param key  What the task is about (for sync messages: the channel and the message key).
     * @param task The task. An exception it throws is its own: the lane goes on.
     */
    void execute(String key, Runnable task) {
        lanes[Math.floorMod(key == null ? 0 : key.hashCode(), lanes.length)].add(task);
    }

    private final class Lane implements Runnable {
        private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean scheduled = new AtomicBoolean();

        void add(Runnable task) {
            tasks.add(task);
            schedule();
        }

        private void schedule() {
            if (scheduled.compareAndSet(false, true)) {
                try {
                    executor.execute(this);
                } catch (RuntimeException rejected) {
                    scheduled.set(false);
                    throw rejected;
                }
            }
        }

        @Override
        public void run() {
            try {
                // A bounded run, then the thread is handed back: one busy lane cannot keep a pool
                // thread forever.
                for (int i = 0; i < 64; i++) {
                    Runnable task = tasks.poll();
                    if (task == null) break;
                    try {
                        task.run();
                    } catch (RuntimeException ignored) {
                        // Reported by the task itself; the next one still runs.
                    }
                }
            } finally {
                scheduled.set(false);
                if (!tasks.isEmpty()) schedule();
            }
        }
    }
}
