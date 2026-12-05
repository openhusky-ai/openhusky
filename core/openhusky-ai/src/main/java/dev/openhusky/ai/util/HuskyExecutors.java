package dev.openhusky.ai.util;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-dependency executor and thread factory utility providing Java 17 compatibility while
 * preserving native Java 21 Virtual Threads on JDK 21+.
 *
 * <p>Virtual-thread capabilities are detected once at class initialization via
 * {@link MethodHandles#publicLookup()} and cached in {@code static final MethodHandle} fields,
 * avoiding reflection lookup overhead on hot paths while compiling cleanly against
 * {@code --release 17}.</p>
 */
public final class HuskyExecutors {

    private static final boolean VIRTUAL_THREADS_SUPPORTED;
    private static final MethodHandle MH_NEW_VT_EXECUTOR;
    private static final MethodHandle MH_NEW_THREAD_PER_TASK_EXECUTOR;
    private static final MethodHandle MH_IS_VIRTUAL;
    private static final MethodHandle MH_START_VIRTUAL_THREAD;
    private static final MethodHandle MH_OF_VIRTUAL;
    private static final MethodHandle MH_BUILDER_NAME;
    private static final MethodHandle MH_BUILDER_NAME_PREFIX;
    private static final MethodHandle MH_BUILDER_FACTORY;
    private static final MethodHandle MH_BUILDER_START;

    static {
        boolean supported = false;
        MethodHandle newVtExecutor = null;
        MethodHandle newThreadPerTaskExecutor = null;
        MethodHandle isVirtual = null;
        MethodHandle startVirtualThread = null;
        MethodHandle ofVirtual = null;
        MethodHandle builderName = null;
        MethodHandle builderNamePrefix = null;
        MethodHandle builderFactory = null;
        MethodHandle builderStart = null;

        if (Runtime.version().feature() >= 21) {
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                Class<?> builderClass = Class.forName("java.lang.Thread$Builder");
                Class<?> ofVirtualClass = Class.forName("java.lang.Thread$Builder$OfVirtual");

                newVtExecutor = lookup.findStatic(
                        Executors.class,
                        "newVirtualThreadPerTaskExecutor",
                        MethodType.methodType(ExecutorService.class));
                newThreadPerTaskExecutor = lookup.findStatic(
                        Executors.class,
                        "newThreadPerTaskExecutor",
                        MethodType.methodType(ExecutorService.class, ThreadFactory.class));
                isVirtual = lookup.findVirtual(
                        Thread.class,
                        "isVirtual",
                        MethodType.methodType(boolean.class));
                startVirtualThread = lookup.findStatic(
                        Thread.class,
                        "startVirtualThread",
                        MethodType.methodType(Thread.class, Runnable.class));
                ofVirtual = lookup.findStatic(
                                Thread.class,
                                "ofVirtual",
                                MethodType.methodType(ofVirtualClass))
                        .asType(MethodType.methodType(Object.class));
                builderName = lookup.findVirtual(
                                builderClass,
                                "name",
                                MethodType.methodType(builderClass, String.class))
                        .asType(MethodType.methodType(Object.class, Object.class, String.class));
                builderNamePrefix = lookup.findVirtual(
                                builderClass,
                                "name",
                                MethodType.methodType(builderClass, String.class, long.class))
                        .asType(MethodType.methodType(Object.class, Object.class, String.class, long.class));
                builderFactory = lookup.findVirtual(
                                builderClass,
                                "factory",
                                MethodType.methodType(ThreadFactory.class))
                        .asType(MethodType.methodType(ThreadFactory.class, Object.class));
                builderStart = lookup.findVirtual(
                                builderClass,
                                "start",
                                MethodType.methodType(Thread.class, Runnable.class))
                        .asType(MethodType.methodType(Thread.class, Object.class, Runnable.class));

                supported = true;
            } catch (ReflectiveOperationException | SecurityException | LinkageError ignored) {
                supported = false;
                newVtExecutor = null;
                newThreadPerTaskExecutor = null;
                isVirtual = null;
                startVirtualThread = null;
                ofVirtual = null;
                builderName = null;
                builderNamePrefix = null;
                builderFactory = null;
                builderStart = null;
            }
        }

        VIRTUAL_THREADS_SUPPORTED = supported;
        MH_NEW_VT_EXECUTOR = newVtExecutor;
        MH_NEW_THREAD_PER_TASK_EXECUTOR = newThreadPerTaskExecutor;
        MH_IS_VIRTUAL = isVirtual;
        MH_START_VIRTUAL_THREAD = startVirtualThread;
        MH_OF_VIRTUAL = ofVirtual;
        MH_BUILDER_NAME = builderName;
        MH_BUILDER_NAME_PREFIX = builderNamePrefix;
        MH_BUILDER_FACTORY = builderFactory;
        MH_BUILDER_START = builderStart;
    }

    private HuskyExecutors() {}

    /**
     * Returns {@code true} when running on JDK 21+ with Virtual Thread APIs available.
     */
    public static boolean isVirtualThreadsSupported() {
        return VIRTUAL_THREADS_SUPPORTED;
    }

    /**
     * Returns {@code true} if {@code thread} is a virtual thread on JDK 21+, or {@code false}
     * on JDK 17 (and when {@code thread} is {@code null}).
     */
    public static boolean isVirtual(Thread thread) {
        if (thread == null || !VIRTUAL_THREADS_SUPPORTED) {
            return false;
        }
        try {
            return (boolean) MH_IS_VIRTUAL.invokeExact(thread);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Creates a per-task virtual thread executor on JDK 21+, or a named daemon cached thread pool
     * on JDK 17.
     */
    public static ExecutorService newVirtualOrCachedExecutor() {
        if (VIRTUAL_THREADS_SUPPORTED) {
            try {
                return (ExecutorService) MH_NEW_VT_EXECUTOR.invokeExact();
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }
        return Executors.newCachedThreadPool(newDaemonThreadFactory("openhusky-worker-", 0L));
    }

    /**
     * Creates a named per-task virtual thread executor on JDK 21+, or a named daemon cached thread
     * pool on JDK 17.
     */
    public static ExecutorService newVirtualOrCachedExecutor(String namePrefix) {
        ThreadFactory factory = newThreadFactory(namePrefix, 0L);
        if (VIRTUAL_THREADS_SUPPORTED) {
            try {
                return (ExecutorService) MH_NEW_THREAD_PER_TASK_EXECUTOR.invokeExact(factory);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }
        return Executors.newCachedThreadPool(factory);
    }

    /**
     * Creates a {@link ThreadFactory} backed by virtual threads on JDK 21+ or daemon platform
     * threads on JDK 17, naming threads {@code namePrefix + counter}.
     */
    public static ThreadFactory newThreadFactory(String namePrefix, long start) {
        Objects.requireNonNull(namePrefix, "namePrefix");
        if (start < 0L) {
            throw new IllegalArgumentException("start must be non-negative: " + start);
        }
        if (VIRTUAL_THREADS_SUPPORTED) {
            try {
                Object builder = MH_OF_VIRTUAL.invokeExact();
                builder = MH_BUILDER_NAME_PREFIX.invokeExact(builder, namePrefix, start);
                return (ThreadFactory) MH_BUILDER_FACTORY.invokeExact(builder);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }
        return newDaemonThreadFactory(namePrefix, start);
    }

    /**
     * Starts an unnamed virtual thread on JDK 21+ or a daemon platform thread on JDK 17.
     */
    public static Thread startThread(Runnable task) {
        Objects.requireNonNull(task, "task");
        if (VIRTUAL_THREADS_SUPPORTED) {
            try {
                return (Thread) MH_START_VIRTUAL_THREAD.invokeExact(task);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }
        Thread thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /**
     * Starts a named virtual thread on JDK 21+ or a named daemon platform thread on JDK 17.
     */
    public static Thread startThread(String name, Runnable task) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(task, "task");
        if (VIRTUAL_THREADS_SUPPORTED) {
            try {
                Object builder = MH_OF_VIRTUAL.invokeExact();
                builder = MH_BUILDER_NAME.invokeExact(builder, name);
                return (Thread) MH_BUILDER_START.invokeExact(builder, task);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /**
     * Null-safe equivalent of JDK 19+ {@code ExecutorService.close()}: initiates an orderly
     * shutdown and waits until all tasks complete, calling {@code shutdownNow()} once on
     * interruption and restoring the interrupt status before returning.
     */
    public static void close(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        boolean terminated = executor.isTerminated();
        if (!terminated) {
            executor.shutdown();
            boolean interrupted = false;
            while (!terminated) {
                try {
                    terminated = executor.awaitTermination(1L, TimeUnit.DAYS);
                } catch (InterruptedException e) {
                    if (!interrupted) {
                        executor.shutdownNow();
                        interrupted = true;
                    }
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static ThreadFactory newDaemonThreadFactory(String namePrefix, long start) {
        AtomicLong counter = new AtomicLong(start);
        return runnable -> {
            Thread thread = new Thread(runnable, namePrefix + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new IllegalStateException("Failed to invoke virtual thread API", t);
    }
}
