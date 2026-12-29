package com.example.letterclutch;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.*;

public final class ClutchGame {
    // ---- настройки ----
    public static final int DEFAULT_PREP_SECONDS = 20;
    private static final int ROUND_TICKS = 10 * 20;
    private static final int MIN_LANDING_TICKS = 3 * 20;  // минимум до проверки "выжил"
    private static final int MAX_LANDING_TICKS = 15 * 20; // дольше не ждём
    private static final int PAUSE_TICKS = 3 * 20;        // пауза между раундами
    private static final int GRACE_TICKS = 2 * 20;        // защита после телепорта
    private static final int TRAIL_DEPTH = 1;             // 1 = только y-1
    private static final boolean AUTO_NEXT_ROUND = true;

    /** Язык букв: AUTO — русский, если названия блоков в игре на русском. */
    public enum Lang { AUTO, RU, EN }

    private static Lang lang = Lang.AUTO;

    private static final List<String> KIT = List.of(
            "oak_planks", "cobblestone", "stone", "dirt", "glass", "sand",
            "bricks", "hay_block", "white_wool", "pumpkin");

    private enum Phase { PREP, ROUND, LANDING, PAUSE }

    private static final class Session {
        Phase phase;
        int ticks;       // сколько тиков осталось (в LANDING — сколько прошло)
        int grace;
        ServerLevel level;
        Vec3 start;
        float yRot, xRot;
        String letter;
        boolean russian;
        // позиция -> состояние до раунда
        final Map<BlockPos, BlockState> trail = new LinkedHashMap<>();
    }

    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    public static void start(ServerPlayer player, int prepSeconds) {
        stop(player.getUUID());
        Session s = new Session();
        s.level = player.level();
        s.phase = Phase.PREP;
        s.ticks = prepSeconds * 20;
        SESSIONS.put(player.getUUID(), s);

        giveKit(player);
        player.resetFallDistance();
        title(player, Component.literal("Letter Clutch").withStyle(ChatFormatting.GOLD),
                Component.literal("Подготовка: " + prepSeconds + " с"));
    }

    /** Остановить игру и откатить блоки. */
    public static void stop(UUID id) {
        Session s = SESSIONS.remove(id);
        if (s != null) restore(s);
    }

    public static void stopAll() {
        SESSIONS.values().forEach(ClutchGame::restore);
        SESSIONS.clear();
    }

    public static void setLang(Lang value) {
        lang = value;
    }

    public static boolean isProtected(UUID id) {
        Session s = SESSIONS.get(id);
        return s != null && (s.phase == Phase.PREP || s.grace > 0);
    }

    public static void onDeath(ServerPlayer player) {
        if (!SESSIONS.containsKey(player.getUUID())) return;
        stop(player.getUUID());
        player.sendSystemMessage(Component.literal("Провал! Игра сброшена. /letterclutch start — заново")
                .withStyle(ChatFormatting.RED));
    }

    public static void tick(MinecraftServer server) {
        for (UUID id : new ArrayList<>(SESSIONS.keySet())) {
            ServerPlayer player = server.getPlayerList().getPlayer(id);
            Session s = SESSIONS.get(id);
            if (player == null || player.level() != s.level || player.isSpectator()) {
                stop(id); // вышел, сменил измерение или ушёл в наблюдатели
                continue;
            }
            if (!player.isAlive()) continue; // обработает onDeath
            tick(player, s);
        }
    }

    private static void tick(ServerPlayer player, Session s) {
        if (s.grace > 0) {
            s.grace--;
            player.resetFallDistance();
        }
        switch (s.phase) {
            case PREP -> {
                player.resetFallDistance();
                if (s.ticks > 0) {
                    if (s.ticks % 20 == 0) {
                        player.sendOverlayMessage(Component.literal("Старт через " + s.ticks / 20 + " с")
                                .withStyle(ChatFormatting.YELLOW));
                    }
                    s.ticks--;
                } else if (player.onGround()) { // точку старта берём только на земле
                    s.start = player.position();
                    s.yRot = player.getYRot();
                    s.xRot = player.getXRot();
                    s.grace = GRACE_TICKS;
                    beginRound(player, s);
                }
            }
            case ROUND -> {
                record(player, s);
                if (s.ticks % 20 == 0) {
                    player.sendOverlayMessage(Component.literal("Буква " + s.letter + ": " + s.ticks / 20 + " с")
                            .withStyle(ChatFormatting.AQUA));
                }
                if (--s.ticks <= 0) {
                    removeTrail(s);
                    s.grace = 0;
                    s.phase = Phase.LANDING;
                    s.ticks = 0;
                }
            }
            case LANDING -> {
                s.ticks++;
                boolean landed = player.onGround() || player.isInWater();
                if ((s.ticks >= MIN_LANDING_TICKS && landed) || s.ticks >= MAX_LANDING_TICKS) {
                    judge(player, s);
                }
            }
            case PAUSE -> {
                if (--s.ticks <= 0) beginRound(player, s);
            }
        }
    }

    private static void beginRound(ServerPlayer player, Session s) {
        s.russian = lang == Lang.RU || (lang == Lang.AUTO && hasCyrillic(Blocks.STONE.getName().getString()));
        if (s.russian && !hasCyrillic(Blocks.STONE.getName().getString())) {
            s.russian = false;
            player.sendSystemMessage(Component.literal(
                    "Русские названия недоступны: включи русский язык игры (одиночный мир). Играем на английском."));
        }
        s.letter = pickLetter(player, s);
        s.trail.clear();
        s.phase = Phase.ROUND;
        s.ticks = ROUND_TICKS;
        title(player, Component.literal(s.letter).withStyle(ChatFormatting.AQUA),
                Component.literal((s.russian ? "Русская" : "Английская") + " буква, "
                        + ROUND_TICKS / 20 + " с"));
    }

    /** Буква берётся из блоков в инвентаре, чтобы у раунда всегда было решение. */
    private static String pickLetter(ServerPlayer player, Session s) {
        Set<String> letters = new TreeSet<>();
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            if (player.getInventory().getItem(i).getItem() instanceof BlockItem item) {
                letters.addAll(initials(item.getBlock(), s.russian));
            }
        }
        if (letters.isEmpty()) { // блоки кончились — берём из стартового набора
            for (String id : KIT) {
                Identifier key = Identifier.withDefaultNamespace(id);
                letters.addAll(initials(BuiltInRegistries.BLOCK.getValue(key), s.russian));
            }
        }
        List<String> list = new ArrayList<>(letters);
        return list.get(s.level.getRandom().nextInt(list.size()));
    }

    /** Первые буквы всех слов названия блока. */
    private static Set<String> initials(Block block, boolean russian) {
        // английское имя берём из id (oak_planks), русское — из перевода игры
        String name = russian
                ? block.getName().getString()
                : BuiltInRegistries.BLOCK.getKey(block).getPath();
        Set<String> result = new HashSet<>();
        for (String word : name.toUpperCase(Locale.ROOT).replace('Ё', 'Е').split("[^\\p{L}]+")) {
            if (word.isEmpty()) continue;
            boolean cyrillic = hasCyrillic(word.substring(0, 1));
            if (cyrillic == russian) result.add(word.substring(0, 1));
        }
        return result;
    }

    private static boolean hasCyrillic(String text) {
        return text.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.CYRILLIC);
    }

    /** Выжил мало: надо стоять на блоке с нужной буквой. */
    private static void judge(ServerPlayer player, Session s) {
        // в воде проверяем саму воду, иначе — блок, на котором игрок стоит
        BlockPos pos = player.isInWater() && !player.onGround() ? player.blockPosition() : player.getOnPos();
        BlockState state = s.level.getBlockState(pos);
        if (!state.isAir() && initials(state.getBlock(), s.russian).contains(s.letter)) {
            succeed(player, s);
            return;
        }
        String name = s.russian
                ? state.getBlock().getName().getString()
                : BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().replace('_', ' ');
        stop(player.getUUID());
        title(player, Component.literal("Провал").withStyle(ChatFormatting.RED),
                Component.literal(name + " — нет буквы " + s.letter));
        player.sendSystemMessage(Component.literal("Игра сброшена. /letterclutch start — заново")
                .withStyle(ChatFormatting.RED));
    }

    private static void record(ServerPlayer player, Session s) {
        BlockPos feet = player.blockPosition();
        for (int d = 1; d <= TRAIL_DEPTH; d++) {
            BlockPos pos = feet.below(d);
            BlockState state = s.level.getBlockState(pos);
            // контейнеры и неразрушимые блоки не трогаем
            if (state.isAir() || state.hasBlockEntity() || state.getDestroySpeed(s.level, pos) < 0) continue;
            s.trail.putIfAbsent(pos, state);
        }
    }

    private static void removeTrail(Session s) {
        s.trail.forEach((pos, saved) -> {
            // смотрим на текущий блок: игрок мог заменить его во время раунда
            if (!initials(s.level.getBlockState(pos).getBlock(), s.russian).contains(s.letter)) {
                set(s.level, pos, Blocks.AIR.defaultBlockState()); // без дропа
            }
        });
    }

    private static void restore(Session s) {
        s.trail.forEach((pos, saved) -> set(s.level, pos, saved));
        s.trail.clear();
    }

    private static void set(ServerLevel level, BlockPos pos, BlockState state) {
        // без обновления соседей: вода не течёт, песок не падает при удалении опоры
        level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
    }

    private static void succeed(ServerPlayer player, Session s) {
        restore(s); // сначала блоки, потом телепорт
        player.stopRiding();
        player.teleportTo(s.level, s.start.x, s.start.y, s.start.z, Set.of(), s.yRot, s.xRot, true);
        player.setDeltaMovement(Vec3.ZERO);
        player.resetFallDistance();
        s.grace = GRACE_TICKS;
        title(player, Component.literal("Выжил!").withStyle(ChatFormatting.GREEN), Component.empty());

        if (AUTO_NEXT_ROUND) {
            s.phase = Phase.PAUSE;
            s.ticks = PAUSE_TICKS;
        } else {
            SESSIONS.remove(player.getUUID());
        }
    }

    private static void giveKit(ServerPlayer player) {
        player.getInventory().add(new ItemStack(Items.BREAD, 16));
        for (String path : KIT) {
            Identifier id = Identifier.withDefaultNamespace(path);
            player.getInventory().add(new ItemStack(BuiltInRegistries.ITEM.getValue(id), 8));
        }
    }

    private static void title(ServerPlayer player, Component title, Component subtitle) {
        player.connection.send(new ClientboundSetTitlesAnimationPacket(5, 30, 10));
        player.connection.send(new ClientboundSetSubtitleTextPacket(subtitle));
        player.connection.send(new ClientboundSetTitleTextPacket(title));
    }
}
