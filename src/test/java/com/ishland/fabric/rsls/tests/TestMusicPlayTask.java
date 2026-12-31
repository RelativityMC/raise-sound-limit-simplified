package com.ishland.fabric.rsls.tests;

import com.ishland.fabric.rsls.common.CancellableSoundTask;
import com.ishland.fabric.rsls.common.MusicPlayTask;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.sound.MusicSound;
import net.minecraft.sound.SoundEvent;
import net.minecraft.util.Identifier;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class TestMusicPlayTask {

    private static final MusicSound MENU_MUSIC = new MusicSound(
            RegistryEntry.of(SoundEvent.of(Identifier.ofVanilla("music.menu"))), 20, 600, true);
    private static final MusicSound CREDITS_MUSIC = new MusicSound(
            RegistryEntry.of(SoundEvent.of(Identifier.ofVanilla("music.credits"))), 0, 0, true);

    private static final class TestSoundExecutor implements AutoCloseable {
        final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
        final Thread thread;
        volatile boolean running = true;

        TestSoundExecutor() {
            this.thread = new Thread(() -> {
                while (this.running) {
                    Runnable task = this.queue.poll();
                    if (task != null) {
                        task.run();
                    } else {
                        Thread.onSpinWait();
                    }
                }
            }, "Test-Sound-Executor");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        void execute(Runnable task) {
            if (Thread.currentThread() == this.thread) {
                task.run();
            } else {
                this.queue.add(task);
            }
        }

        void cancelTasks() {
            Runnable task;
            while ((task = this.queue.poll()) != null) {
                if (task instanceof CancellableSoundTask cancellable) {
                    cancellable.rsls$cancel();
                }
            }
        }

        void flush() throws InterruptedException {
            CountDownLatch latch = new CountDownLatch(1);
            this.execute(latch::countDown);
            Assertions.assertTrue(latch.await(5, TimeUnit.SECONDS));
        }

        @Override
        public void close() {
            this.running = false;
            try {
                this.thread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    public void testNoDuplicateTracksDuringAsyncPlay() throws Exception {
        try (TestSoundExecutor executor = new TestSoundExecutor()) {
            Set<String> activeSources = Collections.synchronizedSet(new LinkedHashSet<>());
            AtomicInteger startedCount = new AtomicInteger();
            AtomicInteger maxConcurrent = new AtomicInteger();
            AtomicReference<String> current = new AtomicReference<>();
            AtomicInteger timeUntilNextSong = new AtomicInteger(1);
            AtomicReference<MusicPlayTask> playTaskRef = new AtomicReference<>();
            ConcurrentLinkedQueue<Runnable> clientQueue = new ConcurrentLinkedQueue<>();

            CountDownLatch enteredPlay = new CountDownLatch(1);
            CountDownLatch releasePlay = new CountDownLatch(1);
            AtomicBoolean blockFirstPlay = new AtomicBoolean(true);

            Runnable wrappedPlay = () -> {
                MusicPlayTask existing = playTaskRef.get();
                if (existing != null && !existing.isDone()) {
                    return;
                }
                MusicPlayTask task = new MusicPlayTask(
                        MENU_MUSIC,
                        () -> {
                            if (blockFirstPlay.compareAndSet(true, false)) {
                                enteredPlay.countDown();
                                try {
                                    Assertions.assertTrue(releasePlay.await(5, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            String track = "menu#" + startedCount.incrementAndGet();
                            activeSources.add(track);
                            maxConcurrent.accumulateAndGet(activeSources.size(), Math::max);
                            current.set(track);
                            timeUntilNextSong.set(Integer.MAX_VALUE);
                        },
                        () -> {
                            String c = current.get();
                            if (c != null) {
                                activeSources.remove(c);
                            }
                        },
                        clientQueue::add
                );
                playTaskRef.set(task);
                executor.execute(task);
            };

            Runnable wrappedTick = () -> {
                MusicPlayTask inFlight = playTaskRef.get();
                if (inFlight != null && !inFlight.isDone()) {
                    return;
                }
                String c = current.get();
                if (c != null && !activeSources.contains(c)) {
                    current.set(null);
                    timeUntilNextSong.set(20);
                }
                timeUntilNextSong.set(Math.min(timeUntilNextSong.get(), 600));
                if (current.get() == null && timeUntilNextSong.decrementAndGet() <= 0) {
                    wrappedPlay.run();
                }
            };

            // Deterministic check while first play is in flight
            wrappedTick.run();
            Assertions.assertTrue(enteredPlay.await(5, TimeUnit.SECONDS));
            wrappedTick.run(); // Must skip while in flight
            wrappedTick.run();
            releasePlay.countDown();
            while (!playTaskRef.get().isDone()) {
                Thread.onSpinWait();
            }
            wrappedTick.run();
            Assertions.assertEquals(1, startedCount.get());
            Assertions.assertEquals(1, activeSources.size());
            Assertions.assertEquals(1, maxConcurrent.get());

            // Tight concurrent stress across 200 track starts
            for (int i = 0; i < 200; i++) {
                String c = current.getAndSet(null);
                if (c != null) {
                    executor.execute(() -> activeSources.remove(c));
                }
                executor.flush();
                timeUntilNextSong.set(1);

                for (int t = 0; t < 16; t++) {
                    wrappedTick.run();
                    if ((t & 3) == 0) {
                        Thread.yield();
                    }
                }
                while (playTaskRef.get() != null && !playTaskRef.get().isDone()) {
                    Thread.onSpinWait();
                }
                wrappedTick.run();
                Assertions.assertEquals(1, activeSources.size());
            }
            Assertions.assertEquals(1, maxConcurrent.get());
        }
    }

    @Test
    public void testStopWhilePendingCancelsBeforePlay() throws Exception {
        try (TestSoundExecutor executor = new TestSoundExecutor()) {
            CountDownLatch blockerEntered = new CountDownLatch(1);
            CountDownLatch blockerRelease = new CountDownLatch(1);
            executor.execute(() -> {
                blockerEntered.countDown();
                try {
                    blockerRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Assertions.assertTrue(blockerEntered.await(5, TimeUnit.SECONDS));

            AtomicBoolean playRan = new AtomicBoolean(false);
            AtomicBoolean stopRan = new AtomicBoolean(false);
            MusicPlayTask task = new MusicPlayTask(
                    CREDITS_MUSIC,
                    () -> playRan.set(true),
                    () -> {},
                    Runnable::run
            );
            executor.execute(task);

            Assertions.assertTrue(task.matchesMusic(CREDITS_MUSIC));
            Assertions.assertFalse(task.matchesMusic(MENU_MUSIC));
            Assertions.assertTrue(task.handleStop(() -> stopRan.set(true)));
            Assertions.assertTrue(task.isDone());
            Assertions.assertFalse(task.matchesMusic(CREDITS_MUSIC));

            blockerRelease.countDown();
            executor.flush();
            Assertions.assertFalse(playRan.get());
            Assertions.assertFalse(stopRan.get());
        }
    }

    @Test
    public void testStopWhileRunningStopsImmediatelyAndDefersClientCleanup() throws Exception {
        try (TestSoundExecutor executor = new TestSoundExecutor()) {
            Set<String> activeSources = Collections.synchronizedSet(new LinkedHashSet<>());
            AtomicReference<String> current = new AtomicReference<>();
            AtomicInteger timeUntilNextSong = new AtomicInteger(0);
            AtomicInteger clientStopCalls = new AtomicInteger(0);
            ConcurrentLinkedQueue<Runnable> clientQueue = new ConcurrentLinkedQueue<>();

            CountDownLatch playEntered = new CountDownLatch(1);
            CountDownLatch playRelease = new CountDownLatch(1);

            MusicPlayTask task = new MusicPlayTask(
                    CREDITS_MUSIC,
                    () -> {
                        playEntered.countDown();
                        try {
                            Assertions.assertTrue(playRelease.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        activeSources.add("credits#1");
                        current.set("credits#1");
                        timeUntilNextSong.set(Integer.MAX_VALUE);
                    },
                    () -> {
                        String c = current.get();
                        if (c != null) {
                            activeSources.remove(c);
                        }
                    },
                    clientQueue::add
            );

            Runnable clientStop = () -> {
                String c = current.getAndSet(null);
                if (c != null) {
                    activeSources.remove(c);
                    clientStopCalls.incrementAndGet();
                }
                timeUntilNextSong.set(220);
            };

            executor.execute(task);
            Assertions.assertTrue(playEntered.await(5, TimeUnit.SECONDS));
            Assertions.assertTrue(task.matchesMusic(CREDITS_MUSIC));

            // Repeated stop() while RUNNING must defer cleanly without deadlocking
            Assertions.assertFalse(task.handleStop(clientStop));
            Assertions.assertFalse(task.handleStop(clientStop));
            Assertions.assertFalse(task.isDone());
            Assertions.assertFalse(task.matchesMusic(CREDITS_MUSIC));

            playRelease.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (clientQueue.isEmpty() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            Assertions.assertFalse(clientQueue.isEmpty());
            Assertions.assertTrue(activeSources.isEmpty());

            // Another stop() before clientQueue drains must still not deadlock
            Assertions.assertFalse(task.handleStop(clientStop));

            while (!clientQueue.isEmpty()) {
                clientQueue.poll().run();
            }
            Assertions.assertTrue(task.isDone());
            Assertions.assertNull(current.get());
            Assertions.assertEquals(220, timeUntilNextSong.get());
            Assertions.assertEquals(1, clientStopCalls.get());
            Assertions.assertTrue(activeSources.isEmpty());
        }
    }

    @Test
    public void testStopAllCancelsQueuedMusicAndPendingSoundsImmediately() throws Exception {
        try (TestSoundExecutor executor = new TestSoundExecutor()) {
            CountDownLatch blockerEntered = new CountDownLatch(1);
            CountDownLatch blockerRelease = new CountDownLatch(1);
            executor.execute(() -> {
                blockerEntered.countDown();
                try {
                    blockerRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Assertions.assertTrue(blockerEntered.await(5, TimeUnit.SECONDS));

            AtomicBoolean musicRan = new AtomicBoolean(false);
            MusicPlayTask musicTask = new MusicPlayTask(MENU_MUSIC, () -> musicRan.set(true), () -> {}, Runnable::run);
            executor.execute(musicTask);

            Set<String> pendingSounds = Collections.synchronizedSet(new HashSet<>());
            pendingSounds.add("sfx#1");
            executor.execute(CancellableSoundTask.of(
                    () -> pendingSounds.remove("sfx#1"),
                    () -> pendingSounds.remove("sfx#1")
            ));

            executor.cancelTasks();

            Assertions.assertTrue(musicTask.isDone());
            Assertions.assertFalse(pendingSounds.contains("sfx#1"));

            blockerRelease.countDown();
            executor.flush();
            Assertions.assertFalse(musicRan.get());
        }
    }

}
