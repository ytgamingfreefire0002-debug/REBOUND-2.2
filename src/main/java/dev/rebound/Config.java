package dev.rebound;

import com.google.gson.GsonBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

public class Config {
    public int startingLives = 10;
    public double difficulty = 1.0;
    public boolean consequences = true;
    public int fateSightCooldownSeconds = 60;
    public int lastBreathCooldownSeconds = 1200;

    public static Config load() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("rebound.json");
        var gson = new GsonBuilder().setPrettyPrinting().create();
        try {
            if (Files.exists(path)) {
                Config c = gson.fromJson(Files.readString(path), Config.class);
                if (c != null) {
                    c.startingLives = Math.max(1, c.startingLives);
                    return c;
                }
            } else {
                Files.writeString(path, gson.toJson(new Config()));
            }
        } catch (Exception e) {
            Rebound.LOG.warn("Could not read rebound.json, using defaults", e);
        }
        return new Config();
    }
}
