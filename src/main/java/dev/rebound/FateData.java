package dev.rebound;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/** Same save name and fields as 0.1, so old worlds keep their progress. */
public class FateData extends SavedData {
    public record Fate(int lives, int deaths, boolean hud, long breathReady) {
        static final Codec<Fate> CODEC = RecordCodecBuilder.create(i -> i.group(
                Codec.INT.fieldOf("lives").forGetter(Fate::lives),
                Codec.INT.fieldOf("deaths").forGetter(Fate::deaths),
                Codec.BOOL.fieldOf("hud").forGetter(Fate::hud),
                Codec.LONG.optionalFieldOf("breath", 0L).forGetter(Fate::breathReady)
        ).apply(i, Fate::new));
    }

    private static final Codec<FateData> CODEC = Codec.unboundedMap(UUIDUtil.STRING_CODEC, Fate.CODEC)
            .xmap(FateData::new, d -> d.players);
    private static final SavedDataType<FateData> TYPE =
            new SavedDataType<>("rebound_fates", FateData::new, CODEC, null);

    private final Map<UUID, Fate> players;

    private FateData() { players = new HashMap<>(); }
    private FateData(Map<UUID, Fate> map) { players = new HashMap<>(map); }

    public static FateData get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(TYPE);
    }

    public Fate of(UUID id) {
        return players.getOrDefault(id, new Fate(Rebound.config.startingLives, 0, true, 0L));
    }

    public void put(UUID id, Fate fate) {
        players.put(id, fate);
        setDirty();
    }
}
