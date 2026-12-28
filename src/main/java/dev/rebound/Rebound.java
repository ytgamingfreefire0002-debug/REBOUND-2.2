package dev.rebound;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.BossEvent;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.GameType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class Rebound implements ModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("rebound");
    public static Config config = new Config();
    private static final Identifier BONUS = Identifier.fromNamespaceAndPath("rebound", "timeline_bonus");
    private static final Identifier RESTLESS = Identifier.fromNamespaceAndPath("rebound", "restless");
    private static final Identifier ELITE = Identifier.fromNamespaceAndPath("rebound", "elite");
    private static final Map<UUID, Long> sightReady = new HashMap<>();
    private static final Map<UUID, ServerBossEvent> bars = new HashMap<>();

    @Override
    public void onInitialize() {
        config = Config.load();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            sightReady.clear();
            bars.clear();
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> removeBar(handler.player.getUUID()));

        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (!(entity instanceof ServerPlayer player) || source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) return true;
            return !lastBreath(player);
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer player) {
                onDeath(player);
            } else if (entity instanceof Mob mob && entity.level() instanceof ServerLevel level
                    && source.getEntity() instanceof ServerPlayer) {
                var health = mob.getAttribute(Attributes.MAX_HEALTH);
                if (health != null && health.hasModifier(ELITE)) ExperienceOrb.award(level, mob.position(), 40);
            }
        });

        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, player, alive) -> {
            removeBar(player.getUUID());
            if (alive) return;
            var fate = FateData.get(player.level().getServer()).of(player.getUUID());
            if (fate.lives() == 0) title(player, "THE BROKEN FATE", "You are Hollow. /fate restart to begin again");
            else title(player, "TIMELINE " + Rules.timeline(fate.deaths()), Rules.consequence(fate.deaths()));
        });

        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (config.consequences && entity instanceof Mob mob && mob.getType().getCategory() == MobCategory.MONSTER) {
                empower(mob, level);
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(Rebound::tick);
        registerCommands();
        Hunt.register();
        Powers.register();
    }

    private static void onDeath(ServerPlayer player) {
        var data = FateData.get(player.level().getServer());
        var fate = data.of(player.getUUID());
        if (fate.lives() == 0) return;
        data.put(player.getUUID(), new FateData.Fate(Rules.livesAfterDeath(fate.lives()),
                fate.deaths() + 1, fate.hud(), fate.breathReady()));
        sound(player, SoundEvents.WARDEN_HEARTBEAT, 0.8f, 0.6f);
    }

    private static boolean lastBreath(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        var data = FateData.get(server);
        var fate = data.of(player.getUUID());
        long now = server.overworld().getGameTime();
        if (fate.lives() == 0 || !Rules.lastBreathUnlocked(fate.deaths()) || now < fate.breathReady()) return false;
        data.put(player.getUUID(), new FateData.Fate(fate.lives(), fate.deaths(), fate.hud(),
                now + config.lastBreathCooldownSeconds * 20L));
        player.setHealth(6);
        player.clearFire();
        player.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, 60, 3));
        player.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 100));
        sound(player, SoundEvents.TOTEM_USE, 0.7f, 1.3f);
        title(player, "LAST BREATH", "Fate will not save you again soon");
        return true;
    }

    private static int worstDeaths(MinecraftServer server) {
        var data = FateData.get(server);
        return server.getPlayerList().getPlayers().stream()
                .mapToInt(p -> data.of(p.getUUID()).deaths()).max().orElse(0);
    }

    private static void empower(Mob mob, ServerLevel level) {
        int deaths = worstDeaths(level.getServer());
        boolean full = mob.getHealth() >= mob.getMaxHealth();
        double bonus = Rules.mobBonus(deaths, level.isDarkOutside(), config.difficulty);
        if (bonus > 0) {
            modify(mob, Attributes.MAX_HEALTH, BONUS, bonus);
            modify(mob, Attributes.ATTACK_DAMAGE, BONUS, bonus);
        }
        // addTag is false if the mob was already rolled, so reloading a chunk never rerolls it
        if (deaths >= 2 && mob.addTag("rebound_rolled")) {
            float roll = level.getRandom().nextFloat();
            if (deaths >= 6 && roll < 0.05f) {
                modify(mob, Attributes.MAX_HEALTH, ELITE, 1.0);
                modify(mob, Attributes.ATTACK_DAMAGE, ELITE, 0.25);
                mob.setCustomName(Component.literal("☠ Elite ").append(mob.getType().getDescription()));
                mob.setGlowingTag(true);
                full = true;
            } else if (roll < 0.25f) {
                modify(mob, Attributes.MOVEMENT_SPEED, RESTLESS, 0.15);
            }
        }
        if (full) mob.setHealth(mob.getMaxHealth());
    }

    private static void modify(Mob mob, net.minecraft.core.Holder<net.minecraft.world.entity.ai.attributes.Attribute> type,
                               Identifier id, double amount) {
        var attribute = mob.getAttribute(type);
        if (attribute != null && !attribute.hasModifier(id)) {
            attribute.addPermanentModifier(new AttributeModifier(id, amount, AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
        }
    }

    private static void tick(MinecraftServer server) {
        if (server.getTickCount() % 20 != 0) return;
        var data = FateData.get(server);
        long now = server.overworld().getGameTime();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            var fate = data.of(player.getUUID());
            // Whispers: from the first death, on average once every five minutes
            if (config.consequences && fate.deaths() >= 1 && player.getRandom().nextInt(300) == 0) {
                sound(player, SoundEvents.AMBIENT_CAVE.value(), 0.7f, 0.7f);
            }
            if (!fate.hud()) {
                removeBar(player.getUUID());
                continue;
            }
            String text = "✦ RE:BOUND ✦  Lives " + fate.lives() + "  |  Timeline " + Rules.timeline(fate.deaths())
                    + "  |  Deaths " + fate.deaths();
            if (fate.lives() == 0) text += "  |  HOLLOW";
            else {
                if (Rules.fateSightUnlocked(fate.deaths())) {
                    text += "  |  Sight " + timeLeft(sightReady.getOrDefault(player.getUUID(), 0L) - server.getTickCount());
                }
                if (Rules.lastBreathUnlocked(fate.deaths())) text += "  |  Breath " + timeLeft(fate.breathReady() - now);
            }
            var bar = bars.computeIfAbsent(player.getUUID(), id -> {
                var b = new ServerBossEvent(Component.empty(), BossEvent.BossBarColor.PURPLE, BossEvent.BossBarOverlay.NOTCHED_10);
                b.addPlayer(player);
                return b;
            });
            bar.setName(Component.literal(text));
            bar.setColor(fate.lives() <= 3 ? BossEvent.BossBarColor.RED : BossEvent.BossBarColor.PURPLE);
            bar.setProgress(Math.min(1f, (float) fate.lives() / config.startingLives));
        }
    }

    private static String timeLeft(long ticks) {
        if (ticks <= 0) return "ready";
        long s = (ticks + 19) / 20;
        return s / 60 + ":" + String.format("%02d", s % 60);
    }

    private static void removeBar(UUID id) {
        var bar = bars.remove(id);
        if (bar != null) bar.removeAllPlayers();
    }

    private static void sound(ServerPlayer player, SoundEvent sound, float volume, float pitch) {
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(), sound, SoundSource.PLAYERS, volume, pitch);
    }

    private static void title(ServerPlayer player, String title, String subtitle) {
        player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(subtitle)));
        player.connection.send(new ClientboundSetTitleTextPacket(Component.literal(title)));
    }

    private static int say(CommandSourceStack source, String text) {
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int fail(CommandSourceStack source, String text) {
        source.sendFailure(Component.literal(text));
        return 0;
    }

    private static void reset(FateData data, ServerPlayer player) {
        data.put(player.getUUID(), new FateData.Fate(config.startingLives, 0, true, 0L));
        sightReady.remove(player.getUUID());
        if (player.isSpectator()) player.setGameMode(GameType.SURVIVAL);
    }

    private static int fateSight(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        var fate = FateData.get(source.getServer()).of(player.getUUID());
        if (!Rules.fateSightUnlocked(fate.deaths()) || fate.lives() == 0) return fail(source, "Fate Sight is not available.");
        long now = source.getServer().getTickCount();
        long ready = sightReady.getOrDefault(player.getUUID(), 0L);
        if (now < ready) return fail(source, "Fate Sight ready in " + timeLeft(ready - now));
        sightReady.put(player.getUUID(), now + config.fateSightCooldownSeconds * 20L);
        List<Mob> mobs = player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(32),
                m -> m.getType().getCategory() == MobCategory.MONSTER);
        mobs.forEach(m -> m.addEffect(new MobEffectInstance(MobEffects.GLOWING, 200)));
        sound(player, SoundEvents.ENDERMAN_STARE, 0.4f, 1.4f);
        return say(source, "Fate Sight reveals " + mobs.size() + " threats.");
    }

    private static void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("fate")
                .then(Commands.literal("help").executes(c -> say(c.getSource(),
                        "/fate status | hud | sight | abilities | restart")))
                .then(Commands.literal("status").executes(c -> {
                    var f = FateData.get(c.getSource().getServer()).of(c.getSource().getPlayerOrException().getUUID());
                    return say(c.getSource(), "Lives " + f.lives() + " | Deaths " + f.deaths() + " | Timeline " + Rules.timeline(f.deaths()));
                }))
                .then(Commands.literal("abilities").executes(c -> {
                    var f = FateData.get(c.getSource().getServer()).of(c.getSource().getPlayerOrException().getUUID());
                    return say(c.getSource(), "Fate Sight: " + (Rules.fateSightUnlocked(f.deaths()) ? "unlocked (/fate sight)" : "die once")
                            + "\nLast Breath: " + (Rules.lastBreathUnlocked(f.deaths()) ? "unlocked (automatic)" : "die 3 times"));
                }))
                .then(Commands.literal("hud").executes(c -> {
                    ServerPlayer p = c.getSource().getPlayerOrException();
                    var data = FateData.get(c.getSource().getServer());
                    var f = data.of(p.getUUID());
                    data.put(p.getUUID(), new FateData.Fate(f.lives(), f.deaths(), !f.hud(), f.breathReady()));
                    if (f.hud()) removeBar(p.getUUID());
                    return say(c.getSource(), "HUD " + (f.hud() ? "off" : "on"));
                }))
                .then(Commands.literal("sight").executes(c -> fateSight(c.getSource())))
                .then(Commands.literal("restart").executes(c -> {
                    ServerPlayer p = c.getSource().getPlayerOrException();
                    var data = FateData.get(c.getSource().getServer());
                    if (data.of(p.getUUID()).lives() > 0) return fail(c.getSource(), "Only possible with no lives left.");
                    reset(data, p);
                    return say(c.getSource(), "The first timeline begins again.");
                }))
                .then(Commands.literal("admin").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.literal("reset").then(Commands.argument("player", EntityArgument.player()).executes(c -> {
                        reset(FateData.get(c.getSource().getServer()), EntityArgument.getPlayer(c, "player"));
                        return say(c.getSource(), "Reset done.");
                    })))
                    .then(Commands.literal("lives").then(Commands.argument("player", EntityArgument.player())
                        .then(Commands.argument("amount", IntegerArgumentType.integer(1, 100)).executes(c -> {
                            ServerPlayer p = EntityArgument.getPlayer(c, "player");
                            var data = FateData.get(c.getSource().getServer());
                            var f = data.of(p.getUUID());
                            data.put(p.getUUID(), new FateData.Fate(IntegerArgumentType.getInteger(c, "amount"),
                                    f.deaths(), f.hud(), f.breathReady()));
                            if (p.isSpectator() && f.lives() == 0) p.setGameMode(GameType.SURVIVAL);
                            return say(c.getSource(), "Lives updated.");
                        }))))
                    .then(Commands.literal("timeline").then(Commands.argument("player", EntityArgument.player())
                        .then(Commands.argument("amount", IntegerArgumentType.integer(1, 100)).executes(c -> {
                            ServerPlayer p = EntityArgument.getPlayer(c, "player");
                            var data = FateData.get(c.getSource().getServer());
                            var f = data.of(p.getUUID());
                            data.put(p.getUUID(), new FateData.Fate(f.lives(),
                                    IntegerArgumentType.getInteger(c, "amount") - 1, f.hud(), f.breathReady()));
                            return say(c.getSource(), "Timeline updated.");
                        })))))
        ));
    }
}
