package cz.souls;

import net.minecraft.ChatFormatting;

public enum Soul {
    // cooldowny jsou v sekundách, jeden údaj na každou klávesu schopnosti
    GREEN("zelena", "Zelená – Život, příroda a klid", ChatFormatting.GREEN, new int[]{30}),
    BLUE("modra", "Modrá – Voda", ChatFormatting.BLUE, new int[]{60}),
    YELLOW("zluta", "Žlutá – Svoboda a mír", ChatFormatting.YELLOW, new int[]{15}),
    PINK("ruzova", "Růžová – Milost", ChatFormatting.LIGHT_PURPLE, new int[]{40}),
    WHITE("bila", "Bílá – Záře", ChatFormatting.WHITE, new int[]{60}),
    RED("cervena", "Červená – Démon", ChatFormatting.DARK_RED, new int[]{25, 20, 30, 45});

    public final String id;
    public final String title;
    public final ChatFormatting color;
    public final int[] cooldownSeconds;

    Soul(String id, String title, ChatFormatting color, int[] cooldownSeconds) {
        this.id = id;
        this.title = title;
        this.color = color;
        this.cooldownSeconds = cooldownSeconds;
    }

    public static Soul byId(String id) {
        for (Soul s : values()) {
            if (s.id.equalsIgnoreCase(id)) return s;
        }
        return null;
    }
}
