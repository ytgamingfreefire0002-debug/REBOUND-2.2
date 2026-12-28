package dev.rebound;

public final class Rules {
    private Rules() {}

    public static int livesAfterDeath(int lives) { return Math.max(0, lives - 1); }
    public static int timeline(int deaths) { return deaths + 1; }
    public static boolean fateSightUnlocked(int deaths) { return deaths >= 1; }
    public static boolean lastBreathUnlocked(int deaths) { return deaths >= 3; }

    public static double mobBonus(int deaths, boolean night, double difficulty) {
        double bonus = 0;
        if (deaths >= 3 && night) bonus += 0.2;
        if (deaths >= 7) bonus += 0.3;
        return bonus * Math.max(0, difficulty);
    }

    public static String consequence(int deaths) {
        return switch (deaths) {
            case 1 -> "Fate Sight awakens. Whispers follow you.";
            case 2 -> "Some monsters have grown restless.";
            case 3 -> "Last Breath awakens. The nights grow teeth.";
            case 6 -> "Elite monsters now walk the world.";
            case 7 -> "Something stronger followed you back.";
            default -> "The timeline shifts.";
        };
    }
}
