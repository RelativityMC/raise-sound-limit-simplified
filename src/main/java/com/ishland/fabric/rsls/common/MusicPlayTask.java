package com.ishland.fabric.rsls.common;

import net.minecraft.sound.MusicSound;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class MusicPlayTask implements CancellableSoundTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(MusicPlayTask.class);

    private static final int STATE_PENDING = 0;
    private static final int STATE_RUNNING = 1;
    private static final int STATE_STOP_REQUESTED = 2;
    private static final int STATE_CANCELLED = 3;
    private static final int STATE_DONE = 4;

    private final MusicSound musicSound;
    private final Runnable playAction;
    private final Runnable stopImmediateOnSoundThread;
    private final Consumer<Runnable> clientExecutor;
    private final AtomicInteger state = new AtomicInteger(STATE_PENDING);
    private final CompletableFuture<Void> future = new CompletableFuture<Void>().orTimeout(15, TimeUnit.SECONDS);
    private volatile Runnable deferredStopAction;

    public MusicPlayTask(
            MusicSound musicSound,
            Runnable playAction,
            Runnable stopImmediateOnSoundThread,
            Consumer<Runnable> clientExecutor
    ) {
        this.musicSound = musicSound;
        this.playAction = playAction;
        this.stopImmediateOnSoundThread = stopImmediateOnSoundThread;
        this.clientExecutor = clientExecutor;
    }

    public boolean isDone() {
        return this.future.isDone();
    }

    public boolean matchesMusic(MusicSound type) {
        int currentState = this.state.get();
        if (currentState != STATE_PENDING && currentState != STATE_RUNNING) {
            return false;
        }
        return this.musicSound != null
                && type != null
                && type.sound().value().id().equals(this.musicSound.sound().value().id());
    }

    public boolean handleStop(Runnable stopAction) {
        while (true) {
            int currentState = this.state.get();
            if (currentState == STATE_PENDING) {
                if (this.state.compareAndSet(STATE_PENDING, STATE_CANCELLED)) {
                    this.future.cancel(false);
                    return true;
                }
            } else if (currentState == STATE_RUNNING) {
                this.deferredStopAction = stopAction;
                if (this.state.compareAndSet(STATE_RUNNING, STATE_STOP_REQUESTED)) {
                    return false;
                }
            } else if (currentState == STATE_STOP_REQUESTED) {
                return false;
            } else if (currentState == STATE_CANCELLED) {
                return true;
            } else { // STATE_DONE
                this.awaitCompletion();
                return true;
            }
        }
    }

    private void awaitCompletion() {
        try {
            this.future.join();
        } catch (CompletionException | CancellationException ignored) {
        }
    }

    @Override
    public void rsls$cancel() {
        if (this.state.compareAndSet(STATE_PENDING, STATE_CANCELLED)) {
            this.future.cancel(false);
        }
    }

    @Override
    public void run() {
        if (this.future.isDone()) {
            this.state.compareAndSet(STATE_PENDING, STATE_CANCELLED);
            return;
        }
        if (!this.state.compareAndSet(STATE_PENDING, STATE_RUNNING)) {
            if (this.state.get() == STATE_CANCELLED) {
                this.future.cancel(false);
            }
            return;
        }

        Throwable failure = null;
        try {
            this.playAction.run();
        } catch (Throwable t) {
            failure = t;
            LOGGER.error("Failed to start music track asynchronously", t);
        } finally {
            if (this.state.compareAndSet(STATE_RUNNING, STATE_DONE)) {
                if (failure != null) {
                    this.future.completeExceptionally(failure);
                } else {
                    this.future.complete(null);
                }
            } else {
                try {
                    this.stopImmediateOnSoundThread.run();
                } catch (Throwable t) {
                    LOGGER.error("Failed to stop cancelled music track on sound thread", t);
                } finally {
                    Runnable stopAction = this.deferredStopAction;
                    Throwable finalFailure = failure;
                    this.clientExecutor.accept(() -> {
                        try {
                            if (stopAction != null) {
                                stopAction.run();
                            }
                        } finally {
                            this.state.set(STATE_DONE);
                            if (finalFailure != null) {
                                this.future.completeExceptionally(finalFailure);
                            } else {
                                this.future.complete(null);
                            }
                        }
                    });
                }
            }
        }
    }

}
