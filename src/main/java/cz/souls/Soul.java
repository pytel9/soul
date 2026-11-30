package cz.souls;

import net.minecraft.ChatFormatting;

public enum Soul {
    // cooldowny jsou v sekundách, jeden údaj na každou klávesu schopnosti
    GREEN("zelena", "Zelená – Život, příroda a klid", ChatFormatting.GREEN, 0x33FF66, new int[]{30}),
    BLUE("modra", "Modrá – Voda", ChatFormatting.BLUE, 0x3399FF, new int[]{60}),
    YELLOW("zluta", "Žlutá – Svoboda a mír", ChatFormatting.YELLOW, 0xFFE933, new int[]{15}),
    PINK("ruzova", "Růžová – Milost", ChatFormatting.LIGHT_PURPLE, 0xFF77CC, new int[]{40}),
    WHITE("bila", "Bílá – Záře", ChatFormatting.WHITE, 0xFFFFFF, new int[]{60}),
    RED("cervena", "Červená – Démon", ChatFormatting.DARK_RED, 0xFF1A1A, new int[]{25, 20, 30, 45});

    public final String id;
    public final String title;
    public final ChatFormatting color;
    public final int rgb;
    public final int[] cooldownSeconds;

    Soul(String id, String title, ChatFormatting color, int rgb, int[] cooldownSeconds) {
        this.id = id;
        this.title = title;
        this.color = color;
        this.rgb = rgb;
        this.cooldownSeconds = cooldownSeconds;
    }

    public static Soul byId(String id) {
        for (Soul s : values()) {
            if (s.id.equalsIgnoreCase(id)) return s;
        }
        return null;
    }
}
