package com.ishland.fabric.rsls.mixin;

import com.ishland.fabric.rsls.common.CancellableSoundTask;
import com.ishland.fabric.rsls.common.ListFromSortedSet;
import com.ishland.fabric.rsls.common.SoundSystemDuck;
import com.ishland.fabric.rsls.mixin.access.IThreadExecutor;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.sound.Channel;
import net.minecraft.client.sound.SoundExecutor;
import net.minecraft.client.sound.SoundInstance;
import net.minecraft.client.sound.SoundSystem;
import net.minecraft.client.sound.TickableSoundInstance;
import net.minecraft.gui.hud.debug.FactBuilder;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

@Mixin(SoundSystem.class)
public abstract class MixinSoundSystem implements SoundSystemDuck {

    @Mutable
    @Shadow @Final private Map<SoundInstance, Integer> soundEndTicks;

    @Mutable
    @Shadow @Final private Map<SoundInstance, Channel.SourceManager> sources;

    @Shadow @Final private List<TickableSoundInstance> soundsToPlayNextTick;

    @Mutable
    @Shadow @Final private List<TickableSoundInstance> tickingSounds;

    @Shadow public abstract void play(SoundInstance sound, int delay);

    @Shadow public abstract SoundSystem.PlayResult play(SoundInstance sound);

    @Shadow @Final private SoundExecutor taskQueue;

    @Shadow private boolean started;

    @Unique
    private AtomicLong rsls$droppedSoundsPerf;

    @Unique
    private Set<SoundInstance> rsls$pendingSounds;

    @Unique
    private ArrayList<TickableSoundInstance> rsls$cachedTickableSoundInstanceList;

    @Inject(method = "<init>", at = @At("RETURN"), remap = false)
    private void onInit(CallbackInfo ci) {
        this.soundEndTicks = Collections.synchronizedMap(this.soundEndTicks);
        this.sources = Collections.synchronizedMap(this.sources);
        this.tickingSounds = new ListFromSortedSet<>(new ObjectLinkedOpenHashSet<>(this.tickingSounds));
        this.rsls$droppedSoundsPerf = new AtomicLong();
        this.rsls$pendingSounds = Collections.synchronizedSet(new HashSet<>());
    }

    @Redirect(method = "tick()V", at = @At(value = "INVOKE", target = "Ljava/util/List;stream()Ljava/util/stream/Stream;"))
    private Stream<?> optimizeNextTickIteration(List<?> instance) {
        if (instance == this.soundsToPlayNextTick) {
            for (TickableSoundInstance soundInstance : this.soundsToPlayNextTick) {
                this.rsls$schedulePlay(soundInstance); // canPlay check done in play()
            }

            return null;
        }
        return instance.stream();
    }

    @Override
    public void rsls$schedulePlay(SoundInstance instance) {
        long scheduleTime = System.nanoTime();
        this.rsls$pendingSounds.add(instance);
        this.taskQueue.execute(CancellableSoundTask.of(() -> {
            try {
                if (!this.started) {
                    return;
                }
                if (System.nanoTime() - scheduleTime < 1_000_000_000L) { // 1 second
                    this.rsls$playInternal0(instance);
                } else {
                    this.rsls$droppedSoundsPerf.incrementAndGet();
                }
            } finally {
                this.rsls$pendingSounds.remove(instance);
            }
        }, () -> this.rsls$pendingSounds.remove(instance)));
    }

    @Inject(method = "reloadSounds", at = @At("RETURN"))
    private void onReload(CallbackInfo ci) {
        this.rsls$droppedSoundsPerf.set(0);
    }

    @Inject(method = "addDebugFact", at = @At("RETURN"))
    private void appendDebugString(FactBuilder factBuilder, CallbackInfo ci) {
        final long dropped = this.rsls$droppedSoundsPerf.get();
        if (dropped != 0) {
            factBuilder.text(" (").value(dropped).text(" dropped)");
        }
    }

    @Redirect(method = "tick()V", at = @At(value = "INVOKE", target = "Ljava/util/stream/Stream;filter(Ljava/util/function/Predicate;)Ljava/util/stream/Stream;"))
    private <T> Stream<T> tickDisableFilter(Stream<T> instance, Predicate<? super T> predicate) {
        if (instance == null) return null;
        return instance.filter(predicate);
    }

    @Redirect(method = "tick()V", at = @At(value = "INVOKE", target = "Ljava/util/stream/Stream;forEach(Ljava/util/function/Consumer;)V"))
    private <T> void tickDisableForEach(Stream<T> instance, Consumer<? super T> consumer) {
        if (instance == null) return;
        instance.forEach(consumer);
    }

    @WrapMethod(method = "isPlaying")
    private boolean wrapIsPlaying(SoundInstance sound, Operation<Boolean> original) {
        return this.rsls$pendingSounds.contains(sound) || original.call(sound);
    }

    @WrapMethod(method = "tick()V")
    private void wrapTick(Operation<Void> original, @Share("rsls$pendingTicks") LocalRef<List<TickableSoundInstance>> rsls$pendingTicks) {
        ArrayList<TickableSoundInstance> list = this.rsls$cachedTickableSoundInstanceList;
        if (list == null) {
            this.rsls$cachedTickableSoundInstanceList = list = new ArrayList<>();
        }
        rsls$pendingTicks.set(list);
        try {
            original.call();
        } finally {
            if (!list.isEmpty()) {
                MinecraftClient client = MinecraftClient.getInstance();
                if (client != null) {
                    TickableSoundInstance[] array = list.toArray(TickableSoundInstance[]::new);
                    client.execute(() -> {
                        for (TickableSoundInstance instance : array) {
                            instance.tick();
                        }
                    });
                }
                list.clear();
            }
        }
    }

    @Redirect(method = "tick()V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/sound/TickableSoundInstance;tick()V"))
    private void redirectTickSound(TickableSoundInstance instance, @Share("rsls$pendingTicks") LocalRef<List<TickableSoundInstance>> rsls$pendingTicks) {
        rsls$pendingTicks.get().add(instance);
    }

    @Override
    public void rsls$playInternal0(SoundInstance instance) {
        this.play(instance);
    }

    @Redirect(method = "tick()V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/sound/SoundSystem;play(Lnet/minecraft/client/sound/SoundInstance;)Lnet/minecraft/client/sound/SoundSystem$PlayResult;"))
    private SoundSystem.PlayResult redirectDelayedPlay(SoundSystem instance, SoundInstance sound) {
        this.rsls$schedulePlay(sound);
        return SoundSystem.PlayResult.STARTED; // return value is unused
    }

    @Redirect(method = "stopAll", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/sound/SoundExecutor;stop()V"))
    private void redirectExecutorStop(SoundExecutor instance) {
        Queue<Runnable> tasks = ((IThreadExecutor<Runnable>) this.taskQueue).getTasks();
        Runnable task;
        while ((task = tasks.poll()) != null) {
            if (task instanceof CancellableSoundTask cancellable) {
                cancellable.rsls$cancel();
            }
        }
    }

    @Redirect(method = "stopAll", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/sound/SoundExecutor;restart()V"))
    private void redirectExecutorStart(SoundExecutor instance) {
        // no-op
    }

}
