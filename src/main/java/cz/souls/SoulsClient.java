package cz.souls;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

public class SoulsClient implements ClientModInitializer {
    private static final KeyMapping[] KEYS = new KeyMapping[4];
    private static final int[] DEFAULT_CODES = {
            GLFW.GLFW_KEY_R, GLFW.GLFW_KEY_G, GLFW.GLFW_KEY_H, GLFW.GLFW_KEY_J
    };
    private static int flashTicks = 0;

    @Override
    public void onInitializeClient() {
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath("souls", "main"));

        for (int i = 0; i < KEYS.length; i++) {
            KEYS[i] = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                    "key.souls.ability" + (i + 1), InputConstants.Type.KEYSYM, DEFAULT_CODES[i], category));
        }

        ClientPlayNetworking.registerGlobalReceiver(FlashPayload.TYPE,
                (payload, context) -> flashTicks = payload.ticks());

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (flashTicks > 0) flashTicks--;
            if (client.player == null) return;
            for (int i = 0; i < KEYS.length; i++) {
                while (KEYS[i].consumeClick()) {
                    ClientPlayNetworking.send(new AbilityPayload(i));
                }
            }
        });

        HudRenderCallback.EVENT.register((graphics, deltaTracker) -> {
            if (flashTicks <= 0) return;
            // plná bílá, na posledních 15 ticků plynule mizí
            int alpha = flashTicks >= 15 ? 255 : flashTicks * 17;
            graphics.fill(0, 0, graphics.guiWidth(), graphics.guiHeight(), (alpha << 24) | 0xFFFFFF);
        });
    }
}
