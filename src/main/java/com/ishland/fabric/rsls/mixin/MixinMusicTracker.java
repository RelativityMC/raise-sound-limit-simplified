package com.ishland.fabric.rsls.mixin;

import com.ishland.fabric.rsls.common.MusicPlayTask;
import com.ishland.fabric.rsls.common.SoundManagerDuck;
import com.ishland.fabric.rsls.mixin.access.ISoundManager;
import com.ishland.fabric.rsls.mixin.access.ISoundSystem;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.sound.MusicTracker;
import net.minecraft.client.sound.SoundExecutor;
import net.minecraft.client.sound.SoundInstance;
import net.minecraft.client.sound.SoundManager;
import net.minecraft.client.sound.SoundSystem;
import net.minecraft.client.toast.ToastManager;
import net.minecraft.sound.MusicSound;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MusicTracker.class)
public class MixinMusicTracker {

    @Shadow @Final private MinecraftClient client;

    @Shadow @Nullable private SoundInstance current;

    @Unique
    private volatile MusicPlayTask rsls$playTask;

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void skipTickWhilePlayInFlight(CallbackInfo ci) {
        MusicPlayTask playTask = this.rsls$playTask;
        if (playTask != null && !playTask.isDone()) {
            ci.cancel();
        }
    }

    @WrapMethod(method = {"play"})
    private void wrapPlay(MusicSound instance, Operation<Void> original) {
        SoundManager soundManager = this.client.getSoundManager();
        if (!((SoundManagerDuck) soundManager).rsls$shouldRunOffthread()) {
            original.call(instance);
            return;
        }
        MusicPlayTask existing = this.rsls$playTask;
        if (existing != null && !existing.isDone()) {
            return;
        }
        SoundSystem soundSystem = ((ISoundManager) soundManager).getSoundSystem();
        SoundExecutor taskQueue = ((ISoundSystem) soundSystem).getTaskQueue();
        MusicPlayTask task = new MusicPlayTask(
                instance,
                () -> original.call(instance),
                () -> {
                    SoundInstance currentMusic = this.current;
                    if (currentMusic != null) {
                        this.client.getSoundManager().stop(currentMusic);
                    }
                },
                this.client::execute
        );
        this.rsls$playTask = task;
        taskQueue.execute(task);
    }

    @WrapMethod(method = "stop()V")
    private void wrapStop(Operation<Void> original) {
        MusicPlayTask playTask = this.rsls$playTask;
        if (playTask != null && !playTask.isDone() && !playTask.handleStop(original::call)) {
            return;
        }
        original.call();
    }

    @WrapMethod(method = "isPlayingType")
    private boolean wrapIsPlayingType(MusicSound type, Operation<Boolean> original) {
        MusicPlayTask playTask = this.rsls$playTask;
        if (playTask != null && !playTask.isDone()) {
            return playTask.matchesMusic(type);
        }
        return original.call(type);
    }

    @WrapMethod(method = "getCurrentMusicTranslationKey")
    private String wrapGetCurrentMusicTranslationKey(Operation<String> original) {
        MusicPlayTask playTask = this.rsls$playTask;
        if (playTask != null && !playTask.isDone()) {
            return null;
        }
        return original.call();
    }

    @WrapOperation(method = {"play"}, at = @At(value = "INVOKE", target = "Lnet/minecraft/client/toast/ToastManager;onMusicTrackStart()V"))
    private void wrapPlayListener(ToastManager instance, Operation<Void> original) {
        if (this.client.isOnThread()) {
            original.call(instance);
        } else {
            this.client.execute(() -> original.call(instance));
        }
    }

    @WrapOperation(method = {"play"}, at = @At(value = "INVOKE", target = "Lnet/minecraft/client/toast/ToastManager;onMusicTrackStop()V"))
    private void wrapPlayStopListener(ToastManager instance, Operation<Void> original) {
        if (this.client.isOnThread()) {
            original.call(instance);
        } else {
            this.client.execute(() -> original.call(instance));
        }
    }

    @WrapMethod(method = "tryShowToast")
    private void wrapTryShowToast(Operation<Void> original) {
        if (this.client.isOnThread()) {
            original.call();
        } else {
            this.client.execute(original::call);
        }
    }

}
