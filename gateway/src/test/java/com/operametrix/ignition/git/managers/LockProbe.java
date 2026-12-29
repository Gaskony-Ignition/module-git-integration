package com.operametrix.ignition.git.managers;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs work on one thread while another holds a monitor, and says whether the work blocked on
 * that monitor (the JVM's own record of what a thread waits for), not on a timing guess.
 */
public final class LockProbe {

    private LockProbe() {
    }

    /** What the work did while the lock was held, and what it returned once released. */
    public record Outcome<T>(boolean blocked, boolean finishedWhileHeld, T value) {
    }

    public static <T> Outcome<T> run(Object lock, Callable<T> work) throws Exception {
        return run(lock, work, () -> {
        });
    }

    /** Something done once the work is seen waiting for the monitor, before the monitor is released. */
    @FunctionalInterface
    public interface WhileBlocked {
        void run() throws Exception;
    }

    /** As {@link #run(Object, Callable)}, running {@code whileBlocked} once the work is seen blocked on it. */
    public static <T> Outcome<T> run(Object lock, Callable<T> work, WhileBlocked whileBlocked) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (lock) {
                held.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        if (!held.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the holder never took the lock");
        }
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Exception> failed = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                value.set(work.call());
            } catch (Exception e) {
                failed.set(e);
            }
        });
        worker.start();
        boolean blocked = false;
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        // Until the work either ends or is seen waiting for exactly this monitor.
        while (worker.isAlive() && System.nanoTime() < until) {
            if (blockedOn(worker, lock)) {
                blocked = true;
                break;
            }
            Thread.sleep(5);
        }
        boolean finishedWhileHeld = !worker.isAlive();
        Exception during = null;
        if (blocked) {
            try {
                whileBlocked.run();
            } catch (Exception e) {
                during = e;
            }
        }
        release.countDown();
        holder.join(10_000);
        worker.join(20_000);
        if (during != null) {
            throw during;
        }
        if (failed.get() != null) {
            throw failed.get();
        }
        return new Outcome<>(blocked, finishedWhileHeld, value.get());
    }

    private static boolean blockedOn(Thread t, Object lock) {
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(t.getId());
        if (info == null || info.getThreadState() != Thread.State.BLOCKED) {
            return false;
        }
        LockInfo l = info.getLockInfo();
        return l != null && l.getIdentityHashCode() == System.identityHashCode(lock);
    }
}
