package cz.souls;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Klient -> server: hráč stiskl klávesu schopnosti (slot 0-3). */
public record AbilityPayload(int slot) implements CustomPacketPayload {
    public static final Type<AbilityPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("souls", "ability"));
    public static final StreamCodec<RegistryFriendlyByteBuf, AbilityPayload> CODEC =
            StreamCodec.composite(ByteBufCodecs.VAR_INT, AbilityPayload::slot, AbilityPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
