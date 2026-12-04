package cz.souls;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class SoulsMod implements ModInitializer {
    public static final String MOD_ID = "souls";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    // ===== Nastavení (klidně si hodnoty uprav) =====
    private static final double TARGET_RANGE = 30.0;
    private static final int DROWN_SECONDS = 25;       // modrá: jak dlouho dusí (20-30 s)
    private static final int FREEZE_SECONDS = 5;       // růžová: zmrazení
    private static final int FLASH_SECONDS = 5;        // bílá: bílá obrazovka
    private static final int WITHER_SECONDS = 10;      // červená: wither
    private static final int BURN_SECONDS = 8;         // červená: zapálení
    private static final int RAGE_SECONDS = 8;         // červená: Strength (zvýšený damage)
    private static final float HEAL_AMOUNT = 8.0f;     // zelená: 8 = 4 srdíčka
    private static final int REGEN_SECONDS = 10;       // zelená: délka regenerace
    private static final int REGEN_AMPLIFIER = 3;      // zelená: 3 = Regenerace IV
    private static final float RED_DAMAGE = 4.0f;      // červená: damage jednoho blesku (4 = 2 srdíčka, ignoruje armor)
    private static final float YELLOW_DAMAGE = 8.0f;   // žlutá: damage jednoho blesku (8 = 4 srdíčka, ignoruje armor)
    private static final String CRYSTAL_TAG = "souls_crystal";
    private static final String SOUL_TAG_PREFIX = "souls_soul_";   // krystal, který posedne hráče (souls_soul_green ...)
    private static final float CRYSTAL_SCALE = 3.0f;  // krystal: velikost (3 = přibližně 3 bloky vysoký)
    private static final int SPIRAL_TICKS = 40;       // krystal: jak dlouho se duše točí, než se rozletí (40 = 2 s)
    private static final int ORB_TICKS = 100;          // krystal: jak dlouho létají duše (100 = 5 s)

    private static final Map<UUID, Soul> roles = new HashMap<>();
    private static final Map<UUID, long[]> cooldowns = new HashMap<>();
    private static final Map<LivingEntity, Long> drowning = new HashMap<>();
    private static final Map<LivingEntity, Frozen> frozen = new HashMap<>();
    private static final List<Scheduled> tasks = new ArrayList<>();

    private record Scheduled(long at, Runnable run) {}
    private record Frozen(long end, Vec3 pos) {}

    private static Path rolesFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("souls_roles.json");
    }

    @Override
    public void onInitialize() {
        PayloadTypeRegistry.playC2S().register(AbilityPayload.TYPE, AbilityPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(FlashPayload.TYPE, FlashPayload.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(AbilityPayload.TYPE,
                (payload, context) -> useAbility(context.player(), payload.slot()));

        // Rozbití krystalu duší (útok na něj) a posednutí hráče barevným krystalem (útok i pravý klik)
        AttackEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (level instanceof ServerLevel sl) {
                if (entity.getTags().contains(CRYSTAL_TAG)) {
                    shatterCrystal(sl, entity);
                    return InteractionResult.SUCCESS;
                }
                if (possess(sl, player, entity)) return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });
        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (hand == InteractionHand.MAIN_HAND && level instanceof ServerLevel sl && possess(sl, player, entity)) {
                return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });

        // Čítač ticků se s každým spuštěním světa/serveru vynuluje, proto smažeme staré cooldowny a efekty
        ServerLifecycleEvents.SERVER_STARTING.register(server -> clearRuntimeState());
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> clearRuntimeState());

        loadRoles();
        registerCommands();
        ServerTickEvents.END_SERVER_TICK.register(SoulsMod::tick);
        LOGGER.info("Six Souls načten.");
    }

    private static void clearRuntimeState() {
        cooldowns.clear();
        drowning.clear();
        frozen.clear();
        tasks.clear();
    }

    // ===================== Příkazy =====================

    private static void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(Commands.literal("soul")
                        .requires(src -> src.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                        .then(Commands.literal("give")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .then(Commands.argument("color", StringArgumentType.word())
                                                .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                                                        Arrays.stream(Soul.values()).map(s -> s.id), builder))
                                                .executes(ctx -> {
                                                    ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
                                                    Soul soul = Soul.byId(StringArgumentType.getString(ctx, "color"));
                                                    if (soul == null) {
                                                        ctx.getSource().sendFailure(Component.literal(
                                                                "Neznámá barva. Použij: zelena, modra, zluta, ruzova, bila, cervena"));
                                                        return 0;
                                                    }
                                                    roles.put(target.getUUID(), soul);
                                                    saveRoles();
                                                    target.sendSystemMessage(Component.literal("Získal jsi duši: " + soul.title)
                                                            .withStyle(soul.color));
                                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                                            target.getName().getString() + " dostal duši: " + soul.title), true);
                                                    return 1;
                                                }))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(ctx -> {
                                            ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
                                            roles.remove(target.getUUID());
                                            saveRoles();
                                            ctx.getSource().sendSuccess(() -> Component.literal(
                                                    "Duše hráče " + target.getName().getString() + " byla odebrána."), true);
                                            return 1;
                                        })))
                        .then(Commands.literal("crystal")
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource().withSuppressedOutput();
                                    spawnCrystal(src.getServer(), src, null);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "Krystal duší byl vytvořen. Rozbij ho útokem."), true);
                                    return 1;
                                }))
                        .then(Commands.literal("kristal")
                                .executes(ctx -> {
                                    CommandSourceStack src = ctx.getSource().withSuppressedOutput();
                                    spawnCrystal(src.getServer(), src, null);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "Krystal duší byl vytvořen. Rozbij ho útokem."), true);
                                    return 1;
                                })
                                .then(Commands.argument("color", StringArgumentType.word())
                                        .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                                                Arrays.stream(Soul.values()).map(x -> x.id), builder))
                                        .executes(ctx -> {
                                            Soul soul = Soul.byId(StringArgumentType.getString(ctx, "color"));
                                            if (soul == null) {
                                                ctx.getSource().sendFailure(Component.literal(
                                                        "Neznámá barva. Použij: zelena, modra, zluta, ruzova, bila, cervena"));
                                                return 0;
                                            }
                                            CommandSourceStack src = ctx.getSource().withSuppressedOutput();
                                            spawnCrystal(src.getServer(), src, soul);
                                            ctx.getSource().sendSuccess(() -> Component.literal(
                                                    "Vytvořen krystal: " + soul.title + ". Kdo se ho dotkne, bude posednut."), true);
                                            return 1;
                                        })))
                        .then(Commands.literal("list")
                                .executes(ctx -> {
                                    CommandSourceStack source = ctx.getSource();
                                    MinecraftServer server = source.getServer();
                                    StringBuilder sb = new StringBuilder("Přiřazené duše:");
                                    for (Map.Entry<UUID, Soul> e : roles.entrySet()) {
                                        ServerPlayer p = server.getPlayerList().getPlayer(e.getKey());
                                        String name = p != null ? p.getName().getString() : e.getKey().toString();
                                        sb.append("\n- ").append(name).append(": ").append(e.getValue().title);
                                    }
                                    source.sendSuccess(() -> Component.literal(sb.toString()), false);
                                    return 1;
                                }))));
    }

    // ===================== Schopnosti =====================

    private static void msg(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal(text), true);
    }

    private static void useAbility(ServerPlayer p, int slot) {
        Soul soul = roles.get(p.getUUID());
        if (soul == null) {
            msg(p, "Nemáš žádnou duši.");
            return;
        }
        if (slot < 0 || slot >= soul.cooldownSeconds.length) return;

        MinecraftServer server = p.level().getServer();
        long now = server.getTickCount();
        long[] cd = cooldowns.computeIfAbsent(p.getUUID(), k -> new long[4]);
        // pojistka: cooldown nikdy nemůže být delší, než je nastaveno
        if (cd[slot] - now > soul.cooldownSeconds[slot] * 20L) cd[slot] = 0;
        if (now < cd[slot]) {
            msg(p, "Schopnost se nabíjí: " + (int) Math.ceil((cd[slot] - now) / 20.0) + " s");
            return;
        }

        boolean used = switch (soul) {
            case GREEN -> heal(p);
            case BLUE -> drown(p, now);
            case YELLOW -> lightning(p, new Random().nextBoolean() ? 2 : 1, now, Soul.YELLOW.rgb, YELLOW_DAMAGE);
            case PINK -> freeze(p, now);
            case WHITE -> flash(p, server);
            case RED -> switch (slot) {
                case 0 -> lightning(p, 3, now, Soul.RED.rgb, RED_DAMAGE);
                case 1 -> ignite(p);
                case 2 -> wither(p);
                case 3 -> rage(p);
                default -> false;
            };
        };

        if (used) cd[slot] = now + soul.cooldownSeconds[slot] * 20L;
    }

    /** Zaměřená entita (kam se hráč dívá). */
    private static LivingEntity findTarget(ServerPlayer p) {
        Vec3 eye = p.getEyePosition();
        Vec3 look = p.getViewVector(1.0F).scale(TARGET_RANGE);
        Vec3 end = eye.add(look);
        AABB area = p.getBoundingBox().expandTowards(look).inflate(1.0);

        LivingEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (LivingEntity e : p.level().getEntitiesOfClass(LivingEntity.class, area,
                x -> x != p && x.isAlive() && !x.isSpectator())) {
            Optional<Vec3> hit = e.getBoundingBox().inflate(0.3).clip(eye, end);
            if (hit.isPresent()) {
                double d = eye.distanceToSqr(hit.get());
                if (d < bestDist) {
                    bestDist = d;
                    best = e;
                }
            }
        }
        return best;
    }

    private static LivingEntity requireTarget(ServerPlayer p) {
        LivingEntity t = findTarget(p);
        if (t == null) msg(p, "Nikoho nemíříš.");
        return t;
    }

    // ===== Pomocné animace (částice) =====

    private static Vec3 center(LivingEntity e) {
        return e.position().add(0.0, e.getBbHeight() / 2.0, 0.0);
    }

    private static void dust(ServerLevel w, Vec3 pos, int rgb, float size) {
        w.sendParticles(new DustParticleOptions(rgb, size), pos.x, pos.y, pos.z, 1, 0.0, 0.0, 0.0, 0.0);
    }

    /** Barevný paprsek z kouzelníka na cíl. */
    private static void beam(ServerLevel w, Vec3 from, Vec3 to, int rgb) {
        Vec3 d = to.subtract(from);
        double len = d.length();
        if (len < 0.1) return;
        Vec3 step = d.scale(0.5 / len);
        int n = (int) (len / 0.5);
        Vec3 pos = from;
        for (int i = 0; i <= n; i++) {
            dust(w, pos, rgb, 1.2f);
            pos = pos.add(step);
        }
    }

    private static void ring(ServerLevel w, Vec3 c, double radius, int rgb, int points) {
        for (int i = 0; i < points; i++) {
            double a = i * (Math.PI * 2.0 / points);
            dust(w, new Vec3(c.x + Math.cos(a) * radius, c.y, c.z + Math.sin(a) * radius), rgb, 1.5f);
        }
    }

    /** Postupně se zvětšující kruhy kolem bodu. */
    private static void expandingRings(MinecraftServer server, ServerLevel w, Vec3 c, int rgb,
                                       double maxRadius, int ticks) {
        long now = server.getTickCount();
        for (int t = 0; t < ticks; t++) {
            final double radius = 0.5 + (t + 1) * (maxRadius / ticks);
            tasks.add(new Scheduled(now + t, () -> ring(w, c, radius, rgb, 36)));
        }
    }

    /** Šroubovice částic, která se točí kolem entity po celou dobu účinku. */
    private static void aura(MinecraftServer server, LivingEntity e, int rgb, ParticleOptions extra, int ticks) {
        long now = server.getTickCount();
        for (int t = 0; t < ticks; t += 2) {
            final int tt = t;
            tasks.add(new Scheduled(now + t, () -> {
                if (!e.isAlive() || !(e.level() instanceof ServerLevel w)) return;
                double h = e.getBbHeight();
                double y = e.getY() + ((tt % 40) / 40.0) * h;
                for (int k = 0; k < 2; k++) {
                    double ang = tt * 0.3 + k * Math.PI;
                    Vec3 pos = new Vec3(e.getX() + Math.cos(ang) * 0.7, y, e.getZ() + Math.sin(ang) * 0.7);
                    dust(w, pos, rgb, 1.3f);
                    if (extra != null) w.sendParticles(extra, pos.x, pos.y, pos.z, 1, 0.1, 0.1, 0.1, 0.0);
                }
            }));
        }
    }

    // ZELENÁ – léčení
    private static boolean heal(ServerPlayer p) {
        ServerLevel w = (ServerLevel) p.level();
        MinecraftServer server = w.getServer();
        int rgb = Soul.GREEN.rgb;
        for (ServerPlayer o : w.getPlayers(pl -> pl.distanceToSqr(p) <= 100.0)) {
            o.heal(HEAL_AMOUNT);
            o.addEffect(new MobEffectInstance(MobEffects.REGENERATION, REGEN_SECONDS * 20, REGEN_AMPLIFIER));
            w.sendParticles(ParticleTypes.HAPPY_VILLAGER, o.getX(), o.getY() + 1.0, o.getZ(), 20, 0.4, 0.6, 0.4, 0.0);
            aura(server, o, rgb, ParticleTypes.HAPPY_VILLAGER, REGEN_SECONDS * 20);
        }
        expandingRings(server, w, p.position().add(0.0, 0.1, 0.0), rgb, 10.0, 12);
        msg(p, "Zelená duše léčí všechny okolo tebe.");
        return true;
    }

    // MODRÁ – dušení
    private static boolean drown(ServerPlayer p, long now) {
        LivingEntity t = requireTarget(p);
        if (t == null) return false;
        drowning.put(t, now + DROWN_SECONDS * 20L);
        ServerLevel w = (ServerLevel) p.level();
        int rgb = Soul.BLUE.rgb;
        beam(w, p.getEyePosition().add(0.0, -0.3, 0.0), center(t), rgb);
        w.sendParticles(ParticleTypes.SPLASH, t.getX(), t.getY() + 1.0, t.getZ(), 60, 0.5, 0.8, 0.5, 0.2);
        aura(w.getServer(), t, rgb, ParticleTypes.BUBBLE, DROWN_SECONDS * 20);
        msg(p, "Protivník se dusí!");
        return true;
    }

    // ŽLUTÁ / ČERVENÁ – blesky
    // damage > 0: blesk je jen vizuální a cíli ublíží pevný damage, který ignoruje armor
    private static boolean lightning(ServerPlayer p, int count, long now, int rgb, float damage) {
        LivingEntity t = requireTarget(p);
        if (t == null) return false;
        beam((ServerLevel) p.level(), p.getEyePosition().add(0.0, -0.3, 0.0), center(t), rgb);
        long gap = damage > 0 ? 12L : 8L;
        for (int i = 0; i < count; i++) {
            tasks.add(new Scheduled(now + i * gap, () -> {
                if (t.isAlive() && t.level() instanceof ServerLevel w) {
                    strike(w, t.position(), p, damage > 0);
                    if (damage > 0) {
                        t.hurtServer(w, w.damageSources().indirectMagic(p, p), damage);
                    }
                    w.sendParticles(ParticleTypes.ELECTRIC_SPARK, t.getX(), t.getY() + 1.0, t.getZ(),
                            40, 0.6, 1.0, 0.6, 0.3);
                    ring(w, t.position().add(0.0, 0.1, 0.0), 1.5, rgb, 24);
                }
            }));
        }
        return true;
    }

    private static void strike(ServerLevel w, Vec3 pos, ServerPlayer caster, boolean visualOnly) {
        LightningBolt bolt = EntityType.LIGHTNING_BOLT.create(w, EntitySpawnReason.TRIGGERED);
        if (bolt == null) return;
        bolt.setPos(pos.x, pos.y, pos.z);
        bolt.setCause(caster);
        bolt.setVisualOnly(visualOnly);
        w.addFreshEntity(bolt);
    }

    // RŮŽOVÁ – zmrazení
    private static boolean freeze(ServerPlayer p, long now) {
        LivingEntity t = requireTarget(p);
        if (t == null) return false;
        frozen.put(t, new Frozen(now + FREEZE_SECONDS * 20L, t.position()));
        ServerLevel w = (ServerLevel) p.level();
        int rgb = Soul.PINK.rgb;
        beam(w, p.getEyePosition().add(0.0, -0.3, 0.0), center(t), rgb);
        w.sendParticles(ParticleTypes.SNOWFLAKE, t.getX(), t.getY() + 1.0, t.getZ(), 60, 0.5, 0.8, 0.5, 0.05);
        aura(w.getServer(), t, rgb, ParticleTypes.SNOWFLAKE, FREEZE_SECONDS * 20);
        msg(p, "Protivník je zmrazen.");
        return true;
    }

    // BÍLÁ – bílá obrazovka všem ostatním
    private static boolean flash(ServerPlayer p, MinecraftServer server) {
        for (ServerPlayer o : server.getPlayerList().getPlayers()) {
            if (o == p) continue;
            if (ServerPlayNetworking.canSend(o, FlashPayload.TYPE)) {
                ServerPlayNetworking.send(o, new FlashPayload(FLASH_SECONDS * 20));
            }
        }
        ServerLevel w = (ServerLevel) p.level();
        Vec3 c = p.position().add(0.0, 1.0, 0.0);
        w.sendParticles(ParticleTypes.END_ROD, c.x, c.y, c.z, 120, 0.3, 0.6, 0.3, 0.4);
        expandingRings(server, w, p.position().add(0.0, 0.1, 0.0), Soul.WHITE.rgb, 15.0, 15);
        expandingRings(server, w, p.position().add(0.0, 1.0, 0.0), Soul.WHITE.rgb, 12.0, 12);
        msg(p, "Bílá záře!");
        return true;
    }

    // ČERVENÁ – zapálení
    private static boolean ignite(ServerPlayer p) {
        LivingEntity t = requireTarget(p);
        if (t == null) return false;
        t.igniteForSeconds((float) BURN_SECONDS);
        ServerLevel w = (ServerLevel) p.level();
        beam(w, p.getEyePosition().add(0.0, -0.3, 0.0), center(t), 0xFF6A00);
        w.sendParticles(ParticleTypes.FLAME, t.getX(), t.getY() + 1.0, t.getZ(), 60, 0.4, 0.8, 0.4, 0.08);
        aura(w.getServer(), t, 0xFF6A00, ParticleTypes.FLAME, BURN_SECONDS * 20);
        return true;
    }

    // ČERVENÁ – wither
    private static boolean wither(ServerPlayer p) {
        LivingEntity t = requireTarget(p);
        if (t == null) return false;
        t.addEffect(new MobEffectInstance(MobEffects.WITHER, WITHER_SECONDS * 20, 1));
        ServerLevel w = (ServerLevel) p.level();
        beam(w, p.getEyePosition().add(0.0, -0.3, 0.0), center(t), 0x330033);
        w.sendParticles(ParticleTypes.SMOKE, t.getX(), t.getY() + 1.0, t.getZ(), 60, 0.4, 0.8, 0.4, 0.05);
        aura(w.getServer(), t, 0x330033, ParticleTypes.SMOKE, WITHER_SECONDS * 20);
        return true;
    }

    // ČERVENÁ – krátký výbuch síly
    private static boolean rage(ServerPlayer p) {
        p.addEffect(new MobEffectInstance(MobEffects.STRENGTH, RAGE_SECONDS * 20, 3));
        ServerLevel w = (ServerLevel) p.level();
        MinecraftServer server = w.getServer();
        w.sendParticles(ParticleTypes.FLAME, p.getX(), p.getY() + 1.0, p.getZ(), 60, 0.4, 0.8, 0.4, 0.1);
        expandingRings(server, w, p.position().add(0.0, 0.1, 0.0), Soul.RED.rgb, 6.0, 10);
        aura(server, p, Soul.RED.rgb, ParticleTypes.ANGRY_VILLAGER, RAGE_SECONDS * 20);
        msg(p, "Démonská zuřivost!");
        return true;
    }

    // ===================== Krystal duší =====================
    // Skládá se z neviditelného hitboxu (Interaction) a dvou točících se bloků
    // (vlastní 3D model z resource packu uvnitř modu), který mění barvu.

    private static String transform(double step, float scale, float spinSign, float bob) {
        float theta = (float) (step * Math.PI / 2.0) * spinSign;
        Quaternionf q = new Quaternionf().rotateY(theta).rotateZ(0.2f);
        return String.format(Locale.ROOT,
                "{left_rotation:[%.5ff,%.5ff,%.5ff,%.5ff],right_rotation:[0f,0f,0f,1f],"
                        + "translation:[0f,%.4ff,0f],scale:[%.3ff,%.3ff,%.3ff]}",
                q.x, q.y, q.z, q.w, bob, scale, scale, scale);
    }

    private static String crystalItem(String color) {
        return "{id:\"minecraft:stick\",count:1,components:{\"minecraft:item_model\":\"souls:crystal_" + color + "\"}}";
    }

    /** soul == null: duhový krystal, který se rozbije a uvolní šest duší; jinak krystal, který posedne hráče. */
    private static void spawnCrystal(MinecraftServer server, CommandSourceStack src, Soul soul) {
        Vec3 pos = src.getPosition();
        double yaw = Math.toRadians(src.getRotation().y);
        double x = pos.x - Math.sin(yaw) * 3.0;
        double z = pos.z + Math.cos(yaw) * 3.0;
        double y = pos.y;

        String hitboxTag = soul == null ? CRYSTAL_TAG : SOUL_TAG_PREFIX + soul.name().toLowerCase(Locale.ROOT);
        String visualTags = soul == null ? "\"souls_crystal_visual\",\"souls_inner\"" : "\"souls_crystal_visual\",\"souls_fixed\"";
        String color = soul == null ? "green" : soul.name().toLowerCase(Locale.ROOT);

        Commands cmds = server.getCommands();
        cmds.performPrefixedCommand(src, String.format(Locale.ROOT,
                "summon minecraft:interaction %.3f %.3f %.3f {width:2.6f,height:3.4f,response:1b,Tags:[\"%s\"]}",
                x, y, z, hitboxTag));
        cmds.performPrefixedCommand(src, String.format(Locale.ROOT,
                "summon minecraft:item_display %.3f %.3f %.3f {Tags:[%s],"
                        + "item:%s,interpolation_duration:20,transformation:%s}",
                x, y + 1.7, z, visualTags, crystalItem(color), transform(0, CRYSTAL_SCALE, 1f, 0f)));
    }

    private static void runInAllLevels(MinecraftServer server, String command) {
        for (ServerLevel lv : server.getAllLevels()) {
            CommandSourceStack src = server.createCommandSourceStack().withLevel(lv).withSuppressedOutput();
            server.getCommands().performPrefixedCommand(src, command);
        }
    }

    /** Každou sekundu: otočení, houpání a změna barvy krystalu (mění se model). */
    private static void animateCrystals(MinecraftServer server, long step) {
        Soul[] souls = Soul.values();
        String color = souls[(int) (step % souls.length)].name().toLowerCase(Locale.ROOT);
        float bob = (float) (Math.sin(step * 1.2) * 0.12);
        runInAllLevels(server, String.format(Locale.ROOT,
                "execute as @e[type=minecraft:item_display,tag=souls_inner] run data merge entity @s "
                        + "{start_interpolation:0,interpolation_duration:20,item:%s,transformation:%s}",
                crystalItem(color), transform(step, CRYSTAL_SCALE, 1f, bob)));
        // jednobarevné krystaly: jen otáčení a houpání
        runInAllLevels(server, String.format(Locale.ROOT,
                "execute as @e[type=minecraft:item_display,tag=souls_fixed] run data merge entity @s "
                        + "{start_interpolation:0,interpolation_duration:20,transformation:%s}",
                transform(step, CRYSTAL_SCALE, 1f, bob)));
    }

    /** Jednobarevné krystaly: dvě jiskřičky jejich barvy krouží kolem nich. */
    private static void soulCrystalParticles(MinecraftServer server, long now) {
        for (Soul so : Soul.values()) {
            int c = so.rgb;
            for (int k = 0; k < 2; k++) {
                double a = now * 0.1 + k * Math.PI;
                double dx = Math.cos(a) * 1.5;
                double dz = Math.sin(a) * 1.5;
                double dy = 1.7 + Math.sin(now * 0.08 + k) * 0.8;
                runInAllLevels(server, String.format(Locale.ROOT,
                        "execute as @e[type=minecraft:interaction,tag=%s%s] at @s run particle "
                                + "minecraft:dust{color:[%.2f,%.2f,%.2f],scale:1.3} ~%.3f ~%.3f ~%.3f 0 0 0 0 1 force",
                        SOUL_TAG_PREFIX, so.name().toLowerCase(Locale.ROOT),
                        ((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f, dx, dy, dz));
            }
        }
    }

    private static Soul soulFromTags(Entity e) {
        for (String tag : e.getTags()) {
            if (tag.startsWith(SOUL_TAG_PREFIX)) {
                String name = tag.substring(SOUL_TAG_PREFIX.length());
                for (Soul so : Soul.values()) {
                    if (so.name().equalsIgnoreCase(name)) return so;
                }
            }
        }
        return null;
    }

    /** Barevný krystal posedne hráče, který na něj zaútočí nebo na něj klikne pravým tlačítkem. */
    private static boolean possess(ServerLevel w, Player player, Entity crystal) {
        Soul found = soulFromTags(crystal);
        if (found == null || !(player instanceof ServerPlayer sp)) return false;
        final Soul soul = found;

        MinecraftServer server = w.getServer();
        Vec3 c = crystal.position().add(0.0, 1.7, 0.0);
        crystal.discard();
        CommandSourceStack src = server.createCommandSourceStack().withLevel(w).withPosition(c).withSuppressedOutput();
        server.getCommands().performPrefixedCommand(src, "kill @e[tag=souls_crystal_visual,distance=..5]");

        roles.put(sp.getUUID(), soul);
        cooldowns.remove(sp.getUUID());
        saveRoles();

        w.sendParticles(ParticleTypes.END_ROD, c.x, c.y, c.z, 60, 0.5, 0.5, 0.5, 0.25);
        long now = server.getTickCount();
        for (int t = 0; t < 20; t++) {
            final double frac = (t + 1) / 20.0;
            tasks.add(new Scheduled(now + t, () -> {
                Vec3 target = sp.position().add(0.0, 1.0, 0.0);
                Vec3 pos = c.add(target.subtract(c).scale(frac));
                w.sendParticles(new DustParticleOptions(soul.rgb, 2.0f), pos.x, pos.y, pos.z, 6, 0.15, 0.15, 0.15, 0.0);
            }));
        }
        tasks.add(new Scheduled(now + 20, () -> {
            expandingRings(server, w, sp.position().add(0.0, 0.1, 0.0), soul.rgb, 5.0, 10);
            aura(server, sp, soul.rgb, ParticleTypes.END_ROD, 80);
        }));

        sp.sendSystemMessage(Component.literal("Posedla tě duše: " + soul.title).withStyle(soul.color));
        server.getPlayerList().broadcastSystemMessage(Component.literal(
                sp.getName().getString() + " byl posednut duší: " + soul.title).withStyle(soul.color), false);
        return true;
    }

    /** Šest barevných jiskřiček, které neustále krouží kolem krystalu. */
    private static void crystalParticles(MinecraftServer server, long now) {
        Soul[] souls = Soul.values();
        for (int i = 0; i < souls.length; i++) {
            double a = now * 0.08 + i * (Math.PI * 2.0 / souls.length);
            double dx = Math.cos(a) * 1.8;
            double dz = Math.sin(a) * 1.8;
            double dy = 1.7 + Math.sin(now * 0.07 + i) * 0.8;
            int c = souls[i].rgb;
            runInAllLevels(server, String.format(Locale.ROOT,
                    "execute as @e[type=minecraft:interaction,tag=souls_crystal] at @s run particle "
                            + "minecraft:dust{color:[%.2f,%.2f,%.2f],scale:1.3} ~%.3f ~%.3f ~%.3f 0 0 0 0 1 force",
                    ((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f, dx, dy, dz));
        }
    }

    private static void shatterCrystal(ServerLevel w, Entity crystal) {
        Vec3 center = crystal.position().add(0.0, 1.7, 0.0);
        crystal.discard();

        MinecraftServer server = w.getServer();
        CommandSourceStack src = server.createCommandSourceStack().withLevel(w).withPosition(center).withSuppressedOutput();
        server.getCommands().performPrefixedCommand(src,
                "kill @e[tag=souls_crystal_visual,distance=..5]");

        server.getPlayerList().broadcastSystemMessage(
                Component.literal("Krystal duší se roztříštil! Šest duší se vydalo do světa..."), false);
        w.sendParticles(ParticleTypes.END_ROD, center.x, center.y, center.z, 80, 0.5, 0.5, 0.5, 0.3);

        // každá duše dostane po roztočení náhodný směr, kterým odletí
        Random rnd = new Random();
        Vec3[] dirs = new Vec3[Soul.values().length];
        for (int i = 0; i < dirs.length; i++) {
            dirs[i] = new Vec3(rnd.nextDouble() * 2 - 1, 0.1 + rnd.nextDouble() * 0.9, rnd.nextDouble() * 2 - 1).normalize();
        }

        long now = server.getTickCount();
        for (int t = 0; t < ORB_TICKS; t++) {
            final int tick = t;
            tasks.add(new Scheduled(now + t, () -> spawnOrbs(w, center, tick, dirs)));
        }
    }

    private static Vec3 spiralPos(Vec3 center, int i, int count, int t) {
        double angle = i * (Math.PI * 2.0 / count) + t * 0.07;
        double radius = 0.3 + t * 0.04;
        return new Vec3(center.x + Math.cos(angle) * radius, center.y + t * 0.07, center.z + Math.sin(angle) * radius);
    }

    /** Šest duší se nejdřív spirálovitě točí vzhůru, potom se každá rozletí náhodným směrem. */
    private static void spawnOrbs(ServerLevel w, Vec3 center, int t, Vec3[] dirs) {
        Soul[] souls = Soul.values();
        for (int i = 0; i < souls.length; i++) {
            Vec3 pos;
            if (t < SPIRAL_TICKS) {
                pos = spiralPos(center, i, souls.length, t);
            } else {
                Vec3 start = spiralPos(center, i, souls.length, SPIRAL_TICKS);
                pos = start.add(dirs[i].scale((t - SPIRAL_TICKS) * 0.35));
                if (t == SPIRAL_TICKS) {
                    w.sendParticles(ParticleTypes.END_ROD, start.x, start.y, start.z, 25, 0.2, 0.2, 0.2, 0.15);
                }
            }
            w.sendParticles(new DustParticleOptions(souls[i].rgb, 2.0f), pos.x, pos.y, pos.z, 4, 0.05, 0.05, 0.05, 0.0);
            if (t >= SPIRAL_TICKS && t % 2 == 0) {
                w.sendParticles(ParticleTypes.END_ROD, pos.x, pos.y, pos.z, 1, 0.05, 0.05, 0.05, 0.0);
            }
        }
    }

    // ===================== Tick =====================

    private static void tick(MinecraftServer server) {
        long now = server.getTickCount();

        if (now % 20 == 0) animateCrystals(server, now / 20);
        if (now % 3 == 0) crystalParticles(server, now);
        if (now % 4 == 0) soulCrystalParticles(server, now);

        if (!tasks.isEmpty()) {
            List<Scheduled> copy = new ArrayList<>(tasks);
            tasks.clear();
            for (Scheduled s : copy) {
                if (now >= s.at()) s.run().run();
                else tasks.add(s);
            }
        }

        Iterator<Map.Entry<LivingEntity, Long>> di = drowning.entrySet().iterator();
        while (di.hasNext()) {
            Map.Entry<LivingEntity, Long> e = di.next();
            LivingEntity t = e.getKey();
            if (!t.isAlive() || t.isRemoved() || now >= e.getValue()) {
                di.remove();
                continue;
            }
            if (!(t.level() instanceof ServerLevel w)) continue;
            t.setAirSupply(0);
            if (now % 20 == 0) {
                t.hurtServer(w, w.damageSources().drown(), 1.0f);
                t.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 30, 0));
            }
            if (now % 4 == 0) {
                w.sendParticles(ParticleTypes.BUBBLE, t.getX(), t.getY() + 1.2, t.getZ(), 6, 0.3, 0.5, 0.3, 0.02);
            }
        }

        Iterator<Map.Entry<LivingEntity, Frozen>> fi = frozen.entrySet().iterator();
        while (fi.hasNext()) {
            Map.Entry<LivingEntity, Frozen> e = fi.next();
            LivingEntity t = e.getKey();
            Frozen f = e.getValue();
            if (!t.isAlive() || t.isRemoved() || now >= f.end()) {
                if (t.isAlive()) t.setTicksFrozen(0);
                fi.remove();
                continue;
            }
            t.setTicksFrozen(100);
            t.setDeltaMovement(Vec3.ZERO);
            t.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 5, 6, true, false, false));
            if (t.position().distanceToSqr(f.pos()) > 0.0025) {
                if (t instanceof ServerPlayer sp) {
                    sp.connection.teleport(f.pos().x, f.pos().y, f.pos().z, sp.getYRot(), sp.getXRot());
                } else {
                    t.setPos(f.pos().x, f.pos().y, f.pos().z);
                }
            }
        }

        // Pasivky: modrá = dýchání pod vodou + rychlé plavání, červená = trvale vyšší damage (Strength I)
        if (now % 20 == 0) {
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (roles.get(p.getUUID()) == Soul.BLUE) {
                    p.addEffect(new MobEffectInstance(MobEffects.WATER_BREATHING, 60, 0, true, false, false));
                    p.addEffect(new MobEffectInstance(MobEffects.DOLPHINS_GRACE, 60, 0, true, false, false));
                }
                if (roles.get(p.getUUID()) == Soul.RED) {
                    MobEffectInstance cur = p.getEffect(MobEffects.STRENGTH);
                    if (cur == null || cur.getAmplifier() < 1) {
                        p.addEffect(new MobEffectInstance(MobEffects.STRENGTH, 60, 0, true, false, false));
                    }
                }
            }
        }
    }

    // ===================== Ukládání rolí =====================

    private static void loadRoles() {
        Path file = rolesFile();
        if (!Files.exists(file)) return;
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Type type = new TypeToken<Map<String, String>>() {}.getType();
            Map<String, String> raw = new Gson().fromJson(r, type);
            if (raw == null) return;
            for (Map.Entry<String, String> e : raw.entrySet()) {
                Soul s = Soul.byId(e.getValue());
                if (s != null) roles.put(UUID.fromString(e.getKey()), s);
            }
        } catch (IOException | RuntimeException ex) {
            LOGGER.error("Nepodařilo se načíst souls_roles.json", ex);
        }
    }

    private static void saveRoles() {
        Map<String, String> raw = new LinkedHashMap<>();
        for (Map.Entry<UUID, Soul> e : roles.entrySet()) raw.put(e.getKey().toString(), e.getValue().id);
        try (Writer w = Files.newBufferedWriter(rolesFile(), StandardCharsets.UTF_8)) {
            new Gson().toJson(raw, w);
        } catch (IOException ex) {
            LOGGER.error("Nepodařilo se uložit souls_roles.json", ex);
        }
    }
}
