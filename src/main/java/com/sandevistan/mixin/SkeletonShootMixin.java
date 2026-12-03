package com.sandevistan.mixin;

import com.sandevistan.SandevistanMod;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.AbstractSkeletonEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractSkeletonEntity.class)
public abstract class SkeletonShootMixin {
    // Скелеты стреляют реже в зоне замедления.
    @Inject(method = "shootAt", at = @At("HEAD"), cancellable = true, require = 0)
    private void sandevistan$slowShot(LivingEntity target, float pullProgress, CallbackInfo ci) {
        if (SandevistanMod.shouldDropAction((Entity) (Object) this)) {
            ci.cancel();
        }
    }
}
