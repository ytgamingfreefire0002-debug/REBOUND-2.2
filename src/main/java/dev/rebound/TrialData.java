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

/** Saved, so quitting in the middle of a trial never strands a player. */
public class TrialData extends SavedData {
    public record Trial(int secondsLeft, boolean homeNether, double x, double y, double z) {
        static final Codec<Trial> CODEC = RecordCodecBuilder.create(i -> i.group(
                Codec.INT.fieldOf("left").forGetter(Trial::secondsLeft),
                Codec.BOOL.fieldOf("nether").forGetter(Trial::homeNether),
                Codec.DOUBLE.fieldOf("x").forGetter(Trial::x),
                Codec.DOUBLE.fieldOf("y").forGetter(Trial::y),
                Codec.DOUBLE.fieldOf("z").forGetter(Trial::z)
        ).apply(i, Trial::new));
    }

    private static final Codec<TrialData> CODEC = Codec.unboundedMap(UUIDUtil.STRING_CODEC, Trial.CODEC)
            .xmap(TrialData::new, d -> d.trials);
    private static final SavedDataType<TrialData> TYPE =
            new SavedDataType<>("rebound_trials", TrialData::new, CODEC, null);

    private final Map<UUID, Trial> trials;

    private TrialData() { trials = new HashMap<>(); }
    private TrialData(Map<UUID, Trial> map) { trials = new HashMap<>(map); }

    public static TrialData get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(TYPE);
    }

    public Trial of(UUID id) { return trials.get(id); }
    public void put(UUID id, Trial trial) { trials.put(id, trial); setDirty(); }
    public void remove(UUID id) { if (trials.remove(id) != null) setDirty(); }
}
