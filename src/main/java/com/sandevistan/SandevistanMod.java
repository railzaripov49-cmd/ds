package com.sandevistan;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.ProjectileEntity;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class SandevistanMod implements ModInitializer {
    public static final String MOD_ID = "sandevistan";

    // --- настройки (тики: 20 тиков = 1 секунда) ---
    public static final float MAX_ENERGY = 100f;
    public static final int DURATION_TICKS = 300;                 // 15 с работы с полной энергии
    public static final int RECHARGE_TICKS = 600;                 // 30 с полной зарядки
    public static final float DRAIN = MAX_ENERGY / DURATION_TICKS;
    public static final float REGEN = MAX_ENERGY / RECHARGE_TICKS;
    public static final int SLOW = 6;                             // мир идёт в 6 раз медленнее
    public static final double ZONE = 32.0;                       // радиус действия, блоков
    private static final double MAX_STEP = 4.0;                   // шаги больше этого считаем телепортом

    static final class State {
        boolean active;
        float energy = MAX_ENERGY;
    }

    /** Снимок сущности перед тиком мира, чтобы потом замедлить её сдвиг. */
    static final class Snap {
        final double x, y, z, vx, vy, vz;
        final float yaw, pitch, bodyYaw, headYaw;

        Snap(Entity e) {
            x = e.getX();
            y = e.getY();
            z = e.getZ();
            Vec3d v = e.getVelocity();
            vx = v.x;
            vy = v.y;
            vz = v.z;
            yaw = e.getYaw();
            pitch = e.getPitch();
            if (e instanceof LivingEntity le) {
                bodyYaw = le.bodyYaw;
                headYaw = le.headYaw;
            } else {
                bodyYaw = 0f;
                headYaw = 0f;
            }
        }
    }

    private static final Map<UUID, State> STATES = new HashMap<>();
    private static final List<ServerPlayerEntity> ACTIVE_PLAYERS = new ArrayList<>();
    private static final Map<Entity, Snap> SNAPS = new IdentityHashMap<>();

    @Override
    public void onInitialize() {
        PayloadTypeRegistry.playC2S().register(ActivatePayload.ID, ActivatePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(StatePayload.ID, StatePayload.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(ActivatePayload.ID,
                (payload, context) -> toggle(context.player()));

        // Замедление времени: без отмены тиков. Снимок до тика мира, после тика
        // сдвиг/скорость/поворот каждой сущности масштабируются на 1/SLOW.
        ServerTickEvents.START_WORLD_TICK.register(SandevistanMod::beginSlow);
        ServerTickEvents.END_WORLD_TICK.register(SandevistanMod::endSlow);

        ServerTickEvents.END_SERVER_TICK.register(SandevistanMod::tickPlayers);

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ACTIVE_PLAYERS.remove(handler.player);
            STATES.remove(handler.player.getUuid());
        });
    }

    // ------------------------------------------------------------------ активация

    private static void toggle(ServerPlayerEntity p) {
        State s = STATES.computeIfAbsent(p.getUuid(), k -> new State());

        if (s.active) {
            stop(p, s);
            return;
        }
        if (!p.isAlive() || p.isSpectator()) return;
        if (s.energy < MAX_ENERGY - 0.01f) {
            p.sendMessage(Text.translatable("msg.sandevistan.recharging", Math.round(s.energy)), true);
            return;
        }

        s.active = true;
        ACTIVE_PLAYERS.add(p);
        // Скорость бега НЕ трогаем. Haste только ускоряет перезарядку атаки, чтобы бить подряд.
        p.addStatusEffect(new StatusEffectInstance(StatusEffects.HASTE, DURATION_TICKS + 40, 2, false, false, true));

        ServerWorld w = p.getServerWorld();
        w.spawnParticles(ParticleTypes.FLASH, p.getX(), p.getY() + 1.0, p.getZ(), 1, 0, 0, 0, 0);
        w.spawnParticles(ParticleTypes.ELECTRIC_SPARK, p.getX(), p.getY() + 1.0, p.getZ(), 80, 0.6, 0.9, 0.6, 0.7);
        w.spawnParticles(ParticleTypes.END_ROD, p.getX(), p.getY() + 1.0, p.getZ(), 30, 0.4, 0.8, 0.4, 0.25);
        w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.BLOCK_BEACON_ACTIVATE, SoundCategory.PLAYERS, 1.2f, 1.9f);
        w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_WARDEN_HEARTBEAT, SoundCategory.PLAYERS, 2.0f, 0.8f);

        broadcast(p, new StatePayload(p.getUuid(), true, s.energy));
    }

    private static void stop(ServerPlayerEntity p, State s) {
        s.active = false;
        ACTIVE_PLAYERS.remove(p);
        p.removeStatusEffect(StatusEffects.HASTE);

        ServerWorld w = p.getServerWorld();
        w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, p.getX(), p.getY() + 1.0, p.getZ(), 40, 0.5, 0.8, 0.5, 0.08);
        w.spawnParticles(ParticleTypes.ELECTRIC_SPARK, p.getX(), p.getY() + 1.0, p.getZ(), 30, 0.5, 0.8, 0.5, 0.4);
        w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.BLOCK_BEACON_DEACTIVATE, SoundCategory.PLAYERS, 1.2f, 1.4f);

        broadcast(p, new StatePayload(p.getUuid(), false, s.energy));
    }

    // ------------------------------------------------------------------ тик игроков

    private static void tickPlayers(MinecraftServer server) {
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            State s = STATES.get(p.getUuid());
            if (s == null) continue;

            if (s.active) {
                if (!p.isAlive() || p.isSpectator()) {
                    stop(p, s);
                    continue;
                }
                s.energy -= DRAIN;
                ServerWorld w = p.getServerWorld();

                // убираем кадры неуязвимости у мобов рядом, чтобы можно было бить подряд
                Box near = p.getBoundingBox().expand(12.0);
                for (LivingEntity e : w.getEntitiesByClass(LivingEntity.class, near,
                        x -> x != p && x.isAlive() && !(x instanceof PlayerEntity))) {
                    e.timeUntilRegen = 0;
                }

                // электрика и световой след
                w.spawnParticles(ParticleTypes.ELECTRIC_SPARK, p.getX(), p.getY() + 1.0, p.getZ(), 4, 0.35, 0.7, 0.35, 0.25);
                w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, p.getX(), p.getY() + 0.9, p.getZ(), 2, 0.25, 0.6, 0.25, 0.01);
                w.spawnParticles(ParticleTypes.END_ROD, p.getX(), p.getY() + 1.0, p.getZ(), 1, 0.2, 0.5, 0.2, 0.01);

                if (p.age % 12 == 0) {
                    w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_WARDEN_HEARTBEAT,
                            SoundCategory.PLAYERS, 1.5f, 0.9f);
                }

                if (s.energy <= 0f) {
                    s.energy = 0f;
                    stop(p, s);
                }
            } else if (s.energy < MAX_ENERGY) {
                float before = s.energy;
                s.energy = Math.min(MAX_ENERGY, s.energy + REGEN);
                if (before < MAX_ENERGY && s.energy >= MAX_ENERGY) {
                    sendTo(p, new StatePayload(p.getUuid(), false, s.energy));
                }
            }

            if ((s.active || s.energy < MAX_ENERGY) && p.age % 5 == 0) {
                sendTo(p, new StatePayload(p.getUuid(), s.active, s.energy));
            }
        }
    }

    // ------------------------------------------------------------------ замедление времени

    private static boolean isSlowable(Entity e) {
        if (e instanceof PlayerEntity || e.isRemoved() || e.hasVehicle()) return false;
        // транспорт, в котором сидит игрок, не трогаем
        for (Entity passenger : e.getPassengerList()) {
            if (passenger instanceof PlayerEntity) return false;
        }
        // снаряды самого игрока летят на полной скорости
        if (e instanceof ProjectileEntity pr
                && pr.getOwner() instanceof ServerPlayerEntity sp
                && ACTIVE_PLAYERS.contains(sp)) {
            return false;
        }
        return true;
    }

    private static void beginSlow(ServerWorld world) {
        SNAPS.clear();
        if (ACTIVE_PLAYERS.isEmpty()) return;
        for (ServerPlayerEntity p : ACTIVE_PLAYERS) {
            if (p.getServerWorld() != world) continue;
            Box box = p.getBoundingBox().expand(ZONE);
            for (Entity e : world.getEntitiesByClass(Entity.class, box, SandevistanMod::isSlowable)) {
                SNAPS.putIfAbsent(e, new Snap(e));
            }
        }
    }

    private static void endSlow(ServerWorld world) {
        if (SNAPS.isEmpty()) return;
        final double f = 1.0 / SLOW;
        final float ff = (float) f;

        for (Map.Entry<Entity, Snap> me : SNAPS.entrySet()) {
            Entity e = me.getKey();
            Snap s = me.getValue();
            if (e.isRemoved() || e.getWorld() != world || e.hasVehicle()) continue;

            double dx = e.getX() - s.x;
            double dy = e.getY() - s.y;
            double dz = e.getZ() - s.z;
            if (dx * dx + dy * dy + dz * dz > MAX_STEP * MAX_STEP) continue; // телепорт

            Vec3d v1 = e.getVelocity();
            // снаряд, который в этот тик во что-то врезался, не оттягиваем назад
            if (e instanceof ProjectileEntity && hitsBlock(world, e, v1)) continue;

            e.setPosition(s.x + dx * f, s.y + dy * f, s.z + dz * f);
            if (!world.isSpaceEmpty(e)) {
                e.setPosition(s.x, s.y, s.z);
            }
            e.setVelocity(new Vec3d(
                    s.vx + (v1.x - s.vx) * f,
                    s.vy + (v1.y - s.vy) * f,
                    s.vz + (v1.z - s.vz) * f));

            e.setYaw(s.yaw + MathHelper.wrapDegrees(e.getYaw() - s.yaw) * ff);
            e.setPitch(s.pitch + (e.getPitch() - s.pitch) * ff);
            if (e instanceof LivingEntity le) {
                le.bodyYaw = s.bodyYaw + MathHelper.wrapDegrees(le.bodyYaw - s.bodyYaw) * ff;
                le.headYaw = s.headYaw + MathHelper.wrapDegrees(le.headYaw - s.headYaw) * ff;
            }
        }
        SNAPS.clear();
    }

    private static boolean hitsBlock(ServerWorld world, Entity e, Vec3d v) {
        double len = v.length();
        if (len < 1.0E-4) return false;
        Vec3d start = e.getPos();
        Vec3d end = start.add(v.multiply(0.25 / len));
        BlockHitResult r = world.raycast(new RaycastContext(start, end,
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, e));
        return r.getType() == HitResult.Type.BLOCK;
    }

    /**
     * Атаки мобов в зоне замедления проходят редко: примерно одна из SLOW.
     * Вызывается из миксинов. Тики мобов при этом не отменяются.
     */
    public static boolean shouldDropAction(Entity e) {
        if (e.getWorld().isClient || ACTIVE_PLAYERS.isEmpty()) return false;
        for (ServerPlayerEntity p : ACTIVE_PLAYERS) {
            if (p.getWorld() == e.getWorld() && p.squaredDistanceTo(e) <= ZONE * ZONE) {
                return e.getWorld().getRandom().nextInt(SLOW) != 0;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ сеть

    private static void sendTo(ServerPlayerEntity r, StatePayload payload) {
        if (ServerPlayNetworking.canSend(r, StatePayload.ID)) {
            ServerPlayNetworking.send(r, payload);
        }
    }

    private static void broadcast(ServerPlayerEntity src, StatePayload payload) {
        MinecraftServer server = src.getServer();
        if (server == null) return;
        for (ServerPlayerEntity r : server.getPlayerManager().getPlayerList()) {
            sendTo(r, payload);
        }
    }
}
