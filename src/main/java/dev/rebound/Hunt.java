package dev.rebound;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/** Death trials and The Observer. */
public final class Hunt {
    private static final String NAME = "The Observer";
    private static final int TRIAL_SECONDS = 90;

    private static final class Watcher {
        Mob mob;
        int stage; // 1 watches, 2 moves when unseen, 3 attacks
        int age;
    }

    private static final Map<UUID, Watcher> watchers = new HashMap<>();
    private static final Set<UUID> alive = new HashSet<>();
    private static final Map<UUID, Integer> pending = new HashMap<>();
    private static final Map<UUID, Integer> cooldown = new HashMap<>();

    private Hunt() {}

    public static void register() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            watchers.clear();
            alive.clear();
            pending.clear();
            cooldown.clear();
            // 2.0 rule: dying never costs you your items or XP
            server.getCommands().performPrefixedCommand(
                    server.createCommandSourceStack().withSuppressedOutput(), "gamerule keep_inventory true");
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> vanish(handler.player.getUUID()));

        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, player, stillAlive) -> {
            if (stillAlive) return;
            UUID id = player.getUUID();
            vanish(id);
            MinecraftServer server = player.level().getServer();
            var trials = TrialData.get(server);
            if (trials.of(id) != null) { // died during a trial: it ends, no death loop
                trials.remove(id);
                return;
            }
            if (Rebound.config.consequences && FateData.get(server).of(id).lives() > 0) pending.put(id, 4);
        });

        // Observers left over from an earlier session or an unloaded chunk are removed
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity.getType() == EntityType.WITHER_SKELETON && entity.hasCustomName()
                    && entity.getCustomName().getString().equals(NAME) && !alive.contains(entity.getUUID())) {
                level.getServer().execute(entity::discard);
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(Hunt::tick);

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("fate").then(Commands.literal("admin")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("trial").then(Commands.argument("player", EntityArgument.player()).executes(c -> {
                    ServerPlayer p = EntityArgument.getPlayer(c, "player");
                    boolean ok = TrialData.get(c.getSource().getServer()).of(p.getUUID()) == null && startTrial(p);
                    c.getSource().sendSuccess(() -> Component.literal(ok ? "Trial started." : "Could not start a trial."), false);
                    return ok ? 1 : 0;
                })))
                .then(Commands.literal("observer").then(Commands.argument("player", EntityArgument.player()).executes(c -> {
                    ServerPlayer p = EntityArgument.getPlayer(c, "player");
                    int deaths = FateData.get(c.getSource().getServer()).of(p.getUUID()).deaths();
                    vanish(p.getUUID());
                    boolean ok = appear(p, stageFor(deaths));
                    c.getSource().sendSuccess(() -> Component.literal(ok ? "It is watching." : "No room for it here."), false);
                    return ok ? 1 : 0;
                }))))
        ));
    }

    private static int stageFor(int deaths) {
        return deaths >= 7 ? 3 : deaths >= 4 ? 2 : 1;
    }

    private static void tick(MinecraftServer server) {
        int time = server.getTickCount();
        if (time % 10 != 0) return;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!player.isAlive() || player.isSpectator()) continue;
            UUID id = player.getUUID();
            boolean second = time % 20 == 0;
            var trials = TrialData.get(server);
            var trial = trials.of(id);
            if (second && pending.containsKey(id)) {
                int left = pending.get(id) - 1;
                if (left > 0) pending.put(id, left);
                else {
                    pending.remove(id);
                    startTrial(player);
                    continue;
                }
            }
            if (second && trial != null) {
                runTrial(player, trials, trial);
                trial = trials.of(id);
            }
            var watcher = watchers.get(id);
            if (watcher != null) {
                watch(player, watcher);
            } else if (second && trial != null) {
                if (trial.secondsLeft() < TRIAL_SECONDS - 8) appear(player, 3);
            } else if (second && !player.isCreative() && Rebound.config.consequences) {
                var fate = FateData.get(server).of(id);
                // from the first death, about once every four minutes, at least three minutes apart
                if (fate.deaths() >= 1 && fate.lives() > 0 && time >= cooldown.getOrDefault(id, 0)
                        && player.getRandom().nextInt(240) == 0) {
                    appear(player, stageFor(fate.deaths()));
                }
            }
        }
    }

    private static boolean startTrial(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        boolean nether = player.getRandom().nextBoolean();
        ServerLevel target = nether ? server.getLevel(Level.NETHER) : server.overworld();
        if (target == null) return false;
        BlockPos spot = null;
        for (int i = 0; i < 24 && spot == null; i++) {
            int x = player.getBlockX() + player.getRandom().nextInt(1200) - 600;
            int z = player.getBlockZ() + player.getRandom().nextInt(1200) - 600;
            target.getChunk(x >> 4, z >> 4);
            if (nether) {
                for (int y = 100; y > 34 && spot == null; y--) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (safe(target, pos)) spot = pos;
                }
            } else {
                BlockPos pos = new BlockPos(x, target.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
                if (safe(target, pos)) spot = pos;
            }
        }
        if (spot == null) return false;
        vanish(player.getUUID());
        TrialData.get(server).put(player.getUUID(), new TrialData.Trial(TRIAL_SECONDS,
                player.level().dimension() == Level.NETHER, player.getX(), player.getY(), player.getZ()));
        move(player, target, spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5);
        player.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, 200, 3));
        player.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 300));
        player.sendSystemMessage(Component.literal("§5Fate has taken you. Survive " + TRIAL_SECONDS
                + " seconds to return. The Observer is coming."));
        sound(player, SoundEvents.WARDEN_HEARTBEAT, 1f, 0.5f);
        return true;
    }

    private static void runTrial(ServerPlayer player, TrialData trials, TrialData.Trial t) {
        int left = t.secondsLeft() - 1;
        if (left > 0) {
            trials.put(player.getUUID(), new TrialData.Trial(left, t.homeNether(), t.x(), t.y(), t.z()));
            player.displayClientMessage(Component.literal("§dSurvive: " + left + "s"), true);
            return;
        }
        MinecraftServer server = player.level().getServer();
        ServerLevel home = t.homeNether() ? server.getLevel(Level.NETHER) : server.overworld();
        if (home == null) home = server.overworld();
        trials.remove(player.getUUID());
        vanish(player.getUUID());
        move(player, home, t.x(), t.y(), t.z());
        player.giveExperiencePoints(100);
        player.sendSystemMessage(Component.literal("§aYou survived your fate. +100 XP"));
        cooldown.put(player.getUUID(), server.getTickCount() + 3600);
    }

    private static boolean appear(ServerPlayer player, int stage) {
        ServerLevel level = (ServerLevel) player.level();
        int distance = stage == 3 ? 14 : 24;
        for (int i = 0; i < 20; i++) {
            double angle = player.getRandom().nextDouble() * Math.PI * 2;
            BlockPos pos = near(level, player.getX() + Math.cos(angle) * distance, player.getBlockY(),
                    player.getZ() + Math.sin(angle) * distance);
            if (pos == null) continue;
            Mob mob = EntityType.WITHER_SKELETON.create(level, EntitySpawnReason.EVENT);
            if (mob == null) return false;
            mob.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 0f, 0f);
            mob.setCustomName(Component.literal(NAME));
            mob.setCustomNameVisible(true);
            mob.setGlowingTag(true);
            mob.setPersistenceRequired();
            mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE_SWORD));
            mob.setNoAi(stage < 3);
            mob.setInvulnerable(stage < 3);
            alive.add(mob.getUUID());
            if (!level.addFreshEntity(mob)) return false;
            var w = new Watcher();
            w.mob = mob;
            w.stage = stage;
            watchers.put(player.getUUID(), w);
            sound(player, SoundEvents.ENDERMAN_STARE, 1f, 0.5f);
            player.sendSystemMessage(Component.literal(stage == 3
                    ? "§4The Observer is hunting you." : "§8You feel something watching you..."));
            return true;
        }
        return false;
    }

    private static void watch(ServerPlayer player, Watcher w) {
        Mob mob = w.mob;
        double distance = mob.distanceTo(player);
        w.age++;
        int life = w.stage == 3 ? 120 : 60; // half-seconds
        if (mob.isRemoved() || !mob.isAlive() || mob.level() != player.level() || w.age > life || distance > 64) {
            vanish(player.getUUID());
            return;
        }
        ServerLevel level = (ServerLevel) mob.level();
        level.sendParticles(ParticleTypes.SOUL, mob.getX(), mob.getY() + 1.2, mob.getZ(), 4, 0.3, 0.8, 0.3, 0.01);
        if (w.stage == 3) {
            mob.setTarget(player);
            return;
        }
        mob.lookAt(EntityAnchorArgument.Anchor.EYES, player.getEyePosition());
        Vec3 toMob = mob.getEyePosition().subtract(player.getEyePosition()).normalize();
        boolean seen = player.getViewVector(1f).dot(toMob) > 0.5 && player.hasLineOfSight(mob);
        if (distance < (w.stage == 1 ? 14 : 5)) {
            sound(player, SoundEvents.WARDEN_HEARTBEAT, 1f, 1.2f);
            vanish(player.getUUID());
        } else if (w.stage == 2 && !seen && w.age % 4 == 0) {
            Vec3 step = player.position().subtract(mob.position()).normalize().scale(3);
            BlockPos pos = near(level, mob.getX() + step.x, mob.getBlockY(), mob.getZ() + step.z);
            if (pos != null) mob.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, mob.getYRot(), mob.getXRot());
        }
    }

    private static void vanish(UUID playerId) {
        var w = watchers.remove(playerId);
        if (w == null) return;
        alive.remove(w.mob.getUUID());
        if (!w.mob.isRemoved()) {
            ((ServerLevel) w.mob.level()).sendParticles(ParticleTypes.LARGE_SMOKE,
                    w.mob.getX(), w.mob.getY() + 1, w.mob.getZ(), 30, 0.3, 0.8, 0.3, 0.02);
            w.mob.discard();
        }
        cooldown.put(playerId, ((ServerLevel) w.mob.level()).getServer().getTickCount() + 3600);
    }

    private static BlockPos near(ServerLevel level, double x, int y, double z) {
        for (int dy = 6; dy >= -6; dy--) {
            BlockPos pos = BlockPos.containing(x, y + dy, z);
            // a wither skeleton is three blocks of headroom
            if (level.isLoaded(pos) && safe(level, pos) && level.getBlockState(pos.above(2)).isAir()) return pos;
        }
        return null;
    }

    private static boolean safe(ServerLevel level, BlockPos pos) {
        var floor = level.getBlockState(pos.below());
        return !floor.getCollisionShape(level, pos.below()).isEmpty() && floor.getFluidState().isEmpty()
                && !floor.is(Blocks.MAGMA_BLOCK) && level.getBlockState(pos).isAir() && level.getBlockState(pos.above()).isAir();
    }

    private static void move(ServerPlayer player, ServerLevel level, double x, double y, double z) {
        player.stopRiding();
        player.teleportTo(level, x, y, z, Set.of(), player.getYRot(), player.getXRot(), true);
    }

    private static void sound(ServerPlayer player, SoundEvent sound, float volume, float pitch) {
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(), sound, SoundSource.HOSTILE, volume, pitch);
    }
}
