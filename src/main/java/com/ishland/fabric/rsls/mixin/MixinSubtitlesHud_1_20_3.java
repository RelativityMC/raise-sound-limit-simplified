package com.ishland.fabric.rsls.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.hud.SubtitlesHud;
import net.minecraft.client.sound.SoundInstance;
import net.minecraft.client.sound.WeightedSoundSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(SubtitlesHud.class)
public abstract class MixinSubtitlesHud_1_20_3 {

    @Shadow @Final private MinecraftClient client;

    @WrapMethod(method = "onSoundPlayed")
    private void onSoundPlayedHandler(SoundInstance sound, WeightedSoundSet soundEvent, float range, boolean soundEngineLoaded, Operation<Void> original) {
        if (!this.client.isOnThread()) {
            this.client.execute(() -> original.call(sound, soundEvent, range, soundEngineLoaded));
        } else {
            original.call(sound, soundEvent, range, soundEngineLoaded);
        }
    }

}
