package com.operametrix.ignition.git;

import javax.swing.SwingUtilities;
import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Running on, and waiting for, the event dispatch thread. */
public final class Edt {

    private static final long WAIT_MS = 15_000;

    private Edt() {
    }

    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    /** Runs {@code r} on the EDT and waits; its exception is rethrown here. */
    public static void run(ThrowingRunnable r) {
        call(() -> {
            r.run();
            return null;
        });
    }

    public static <T> T call(Callable<T> c) {
        if (SwingUtilities.isEventDispatchThread()) {
            try {
                return c.call();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
        AtomicReference<T> out = new AtomicReference<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                try {
                    out.set(c.call());
                } catch (Throwable t) {
                    failed.set(t);
                }
            });
        } catch (InterruptedException | InvocationTargetException e) {
            throw new AssertionError(e);
        }
        if (failed.get() != null) {
            throw new AssertionError("failed on the EDT", failed.get());
        }
        return out.get();
    }

    /** Everything queued on the EDT so far has run. */
    public static void flush() {
        run(() -> { });
        run(() -> { });
    }

    /** Waits for {@code done}, then lets the EDT catch up. */
    public static void await(String what, BooleanSupplier done) {
        long end = System.currentTimeMillis() + WAIT_MS;
        while (!done.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        flush();
    }
}
