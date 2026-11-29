package cz.souls;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Server -> klient: zobraz bílou obrazovku na X ticků. */
public record FlashPayload(int ticks) implements CustomPacketPayload {
    public static final Type<FlashPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("souls", "flash"));
    public static final StreamCodec<RegistryFriendlyByteBuf, FlashPayload> CODEC =
            StreamCodec.composite(ByteBufCodecs.VAR_INT, FlashPayload::ticks, FlashPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
