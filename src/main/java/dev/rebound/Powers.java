package dev.rebound;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/** Powers used with the Fate Crystal: right-click to use, sneak + right-click to switch. */
public final class Powers {
    private static final String CRYSTAL = "Fate Crystal";
    private static final String[] NAMES = {"Fate Sight", "Shadow Step", "Echo Mark", "Fate Resistance"};
    private static final int[] UNLOCK = {1, 2, 4, 5};
    private static final Map<UUID, Integer> selected = new HashMap<>();
    private static final Map<String, Integer> ready = new HashMap<>();
    private static final Map<UUID, Integer> warned = new HashMap<>();

    private Powers() {}

    public static void register() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            selected.clear();
            ready.clear();
            warned.clear();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("fate").then(Commands.literal("crystal").executes(c -> {
                ServerPlayer p = c.getSource().getPlayerOrException();
                ItemStack stack = new ItemStack(Items.AMETHYST_SHARD);
                stack.set(DataComponents.CUSTOM_NAME, Component.literal(CRYSTAL));
                if (!p.getInventory().contains(s -> s.getHoverName().getString().equals(CRYSTAL))) p.getInventory().add(stack);
                c.getSource().sendSuccess(() -> Component.literal(
                        "Right-click the Fate Crystal to use a power. Sneak + right-click to switch."), false);
                return 1;
            }))
        ));

        UseItemCallback.EVENT.register((user, world, hand) -> {
            ItemStack stack = user.getItemInHand(hand);
            if (!(user instanceof ServerPlayer player) || !stack.is(Items.AMETHYST_SHARD)
                    || !stack.getHoverName().getString().equals(CRYSTAL)) return InteractionResult.PASS;
            use(player);
            return InteractionResult.SUCCESS;
        });

        // Temporal Instinct (passive, 6 deaths): warns when a monster is targeting you
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            int time = server.getTickCount();
            if (time % 20 != 0) return;
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                var fate = FateData.get(server).of(player.getUUID());
                if (fate.deaths() < 6 || fate.lives() == 0 || time < warned.getOrDefault(player.getUUID(), 0)) continue;
                var near = player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(12),
                        m -> m.getTarget() == player);
                if (near.isEmpty()) continue;
                warned.put(player.getUUID(), time + 200);
                player.displayClientMessage(Component.literal("§c⚠ Temporal Instinct: danger nearby"), true);
                sound(player, 1.8f);
            }
        });
    }

    private static void use(ServerPlayer player) {
        var server = player.level().getServer();
        var fate = FateData.get(server).of(player.getUUID());
        if (fate.lives() == 0 || fate.deaths() < UNLOCK[0]) {
            tell(player, "§7The crystal is silent. Powers awaken after a death.");
            return;
        }
        int power = selected.getOrDefault(player.getUUID(), 0);
        if (player.isShiftKeyDown()) {
            do power = (power + 1) % NAMES.length; while (fate.deaths() < UNLOCK[power]);
            selected.put(player.getUUID(), power);
            tell(player, "§dPower: " + NAMES[power]);
            return;
        }
        if (fate.deaths() < UNLOCK[power]) power = 0;
        if (power == 0) { // shares its cooldown with /fate sight
            server.getCommands().performPrefixedCommand(player.createCommandSourceStack(), "fate sight");
            return;
        }
        String key = player.getUUID() + ":" + power;
        int time = server.getTickCount();
        int wait = ready.getOrDefault(key, 0) - time;
        if (wait > 0) {
            tell(player, "§7" + NAMES[power] + " ready in " + (wait + 19) / 20 + "s");
            return;
        }
        boolean worked = switch (power) {
            case 1 -> shadowStep(player);
            case 2 -> echoMark(player);
            default -> resist(player);
        };
        if (!worked) return;
        int seconds = power == 1 ? 15 : power == 2 ? 30 : 180;
        ready.put(key, time + seconds * 20);
        sound(player, 1.2f);
    }

    private static boolean shadowStep(ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        Vec3 look = player.getLookAngle();
        Vec3 flat = new Vec3(look.x, 0, look.z).normalize();
        Vec3 best = null;
        for (int d = 1; d <= 8; d++) {
            Vec3 next = player.position().add(flat.scale(d));
            BlockPos pos = BlockPos.containing(next.x, next.y + 0.1, next.z);
            // stop at the first wall, so nobody steps through one
            if (!open(level, pos) || !open(level, pos.above())) break;
            if (!open(level, pos.below()) && level.getFluidState(pos).isEmpty()) best = next;
        }
        if (best == null) {
            tell(player, "§7No safe ground to step to.");
            return false;
        }
        level.sendParticles(ParticleTypes.LARGE_SMOKE, player.getX(), player.getY() + 1, player.getZ(), 30, 0.3, 0.8, 0.3, 0.02);
        player.teleportTo(best.x, best.y, best.z);
        level.sendParticles(ParticleTypes.PORTAL, best.x, best.y + 1, best.z, 40, 0.3, 0.8, 0.3, 0.2);
        return true;
    }

    private static boolean open(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
    }

    private static boolean echoMark(ServerPlayer player) {
        var mobs = player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(32),
                m -> m.getType().getCategory() == MobCategory.MONSTER && player.hasLineOfSight(m)
                        && player.getViewVector(1f).dot(m.getEyePosition().subtract(player.getEyePosition()).normalize()) > 0.95);
        Mob target = null;
        for (Mob m : mobs) if (target == null || m.distanceTo(player) < target.distanceTo(player)) target = m;
        if (target == null) {
            tell(player, "§7Look at a monster to mark it.");
            return false;
        }
        target.addEffect(new MobEffectInstance(MobEffects.GLOWING, 1200));
        tell(player, "§dEcho Mark placed. It glows for 60 seconds.");
        return true;
    }

    private static boolean resist(ServerPlayer player) {
        player.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, 200, 1));
        player.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 200));
        tell(player, "§6Fate Resistance: 10 seconds.");
        return true;
    }

    private static void tell(ServerPlayer player, String text) {
        player.displayClientMessage(Component.literal(text), true);
    }

    private static void sound(ServerPlayer player, float pitch) {
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.ENDERMAN_STARE, SoundSource.PLAYERS, 0.3f, pitch);
    }
}
