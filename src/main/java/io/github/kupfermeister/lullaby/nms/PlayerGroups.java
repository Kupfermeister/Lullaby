package io.github.kupfermeister.lullaby.nms;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.Container;
import net.minecraft.world.ItemStackWithSlot;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.bukkit.NamespacedKey;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer;
import org.bukkit.event.entity.EntityPotionEffectEvent;

/**
 * Inventory groups (register_world{ inventory = "arena" }): every player has one state per group, and a player who
 * gets into a world of another group swaps states. A state is the part of vanilla's own player save listed in
 * {@link #KEYS} (plus FoodData's keys): inventory, armor and offhand, ender chest, xp, health, food, effects and the
 * respawn point. Game mode is per world (WorldRules), the position stays.
 *
 * <p><b>No new way to dupe.</b> Everything lives INSIDE the player's own vanilla file: the live state is vanilla's own
 * (Inventory, EnderItems, ...), the other groups' states are one entry {@code "lullaby:inventories"} {group = state}
 * of the player's plugin data, and {@code "lullaby:inventory"} names the group the live state belongs to (missing:
 * "default"). Vanilla writes that file in one go (temp file, rename, .dat_old kept), so every group is saved in the
 * same write at the same moments: there is never a file where one group is saved and another isn't. A swap is
 * main-thread memory work inside one tick: the open window is closed first (vanilla then puts the cursor item and
 * the crafting grid back into the inventory), the live state goes into the old group's entry, the new group's entry
 * is TAKEN OUT (removed, so no copy of the live state exists twice) and becomes the live state.
 *
 * <p>Offline players: reads and changes go to the player file directly, read, changed in that one place, written next
 * to it and swapped in (as vanilla saves it, .dat_old kept), like EntityData does. Main thread.
 */
public final class PlayerGroups {

    public static final String DEFAULT = "default";
    private static final String CURRENT = "lullaby:inventory";
    private static final NamespacedKey CURRENT_KEY = NamespacedKey.fromString(CURRENT);
    private static final String SAVED = "lullaby:inventories";
    private static final NamespacedKey SAVED_KEY = NamespacedKey.fromString(SAVED);
    private static final String BUKKIT_VALUES = "BukkitValues";

    /**
     * The keys of vanilla's player save a group holds (Player and LivingEntity addAdditionalSaveData; ServerPlayer for
     * "respawn"). Food's keys come from FoodData itself ({@link #FOOD_KEYS}). Chosen by jft 2026-11-28: inventory,
     * ender chest, xp, health, effects; food, respawn point and the selected hotbar slot go with them.
     */
    static final List<String> KEYS = List.of("Inventory", "SelectedItemSlot", "equipment", "EnderItems", "XpP",
            "XpLevel", "XpTotal", "Score", "Health", "active_effects", "respawn");
    private static final Set<String> FOOD_KEYS = foodKeys();

    /** The player inventory's slot numbers (Paper's): 0-35 items, then the equipment slots (36 feet ... 40 offhand). */
    public static final int PLAYER_SLOTS = Inventory.INVENTORY_SIZE + Inventory.EQUIPMENT_SLOT_MAPPING.size();
    public static final int ENDER_SLOTS = 27;

    private PlayerGroups() {
    }

    private static MinecraftServer server() {
        return MinecraftServer.getServer();
    }

    private static Set<String> foodKeys() {
        TagValueOutput out = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        new FoodData().addAdditionalSaveData(out);
        return new LinkedHashSet<>(out.buildResult().keySet());
    }

    private static CraftPersistentDataContainer container(ServerPlayer p) {
        return p.getBukkitEntity().getPersistentDataContainer();
    }

    /** The group an online player's live state belongs to. */
    public static String current(ServerPlayer p) {
        return container(p).getTag(CURRENT) instanceof StringTag(String value) ? value : DEFAULT;
    }

    // ---- swapping ----

    /**
     * Makes {@code group} the player's live state (nothing happens if it already is). The window closes first, so
     * the cursor item and the crafting grid go back into the old group's inventory.
     */
    public static void swap(ServerPlayer p, String group) {
        String old = current(p);
        if (old.equals(group)) return;
        p.closeContainer(org.bukkit.event.inventory.InventoryCloseEvent.Reason.PLUGIN);
        CraftPersistentDataContainer pdc = container(p);
        CompoundTag saved = pdc.getTag(SAVED) instanceof CompoundTag c ? c.copy() : new CompoundTag();
        saved.put(old, capture(p));
        Tag next = saved.get(group);
        saved.remove(group); // taken out: the live state is now the only copy of that group
        apply(p, next instanceof CompoundTag c ? fix(c) : new CompoundTag());
        if (saved.isEmpty()) pdc.remove(SAVED_KEY);
        else pdc.put(SAVED, saved);
        if (group.equals(DEFAULT)) pdc.remove(CURRENT_KEY);
        else pdc.put(CURRENT, StringTag.valueOf(group));
    }

    /** The live state as a group entry: vanilla's own save of the player, only the group's keys. */
    private static CompoundTag capture(ServerPlayer p) {
        TagValueOutput all = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, p.registryAccess());
        p.saveWithoutId(all);
        CompoundTag whole = all.buildResult();
        CompoundTag state = new CompoundTag();
        for (String key : KEYS) copyKey(whole, state, key);
        for (String key : FOOD_KEYS) copyKey(whole, state, key);
        NbtUtils.addCurrentDataVersion(state);
        return state;
    }

    private static void copyKey(CompoundTag from, CompoundTag to, String key) {
        Tag t = from.get(key);
        if (t != null) to.put(key, t.copy());
    }

    /** A group entry (empty: a fresh start) becomes the live state, piece by piece as vanilla's load reads it. */
    private static void apply(ServerPlayer p, CompoundTag state) {
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, p.registryAccess(), state);
        Inventory inv = p.getInventory();
        inv.load(in.listOrEmpty("Inventory", ItemStackWithSlot.CODEC));
        inv.setSelectedSlot(in.getIntOr("SelectedItemSlot", 0));
        EntityEquipment eq = in.read("equipment", EntityEquipment.CODEC).orElseGet(EntityEquipment::new);
        for (var e : Inventory.EQUIPMENT_SLOT_MAPPING.int2ObjectEntrySet()) inv.setItem(e.getIntKey(), eq.get(e.getValue()));
        p.getEnderChestInventory().fromSlots(in.listOrEmpty("EnderItems", ItemStackWithSlot.CODEC));
        p.experienceProgress = in.getFloatOr("XpP", 0);
        p.experienceLevel = in.getIntOr("XpLevel", 0);
        p.totalExperience = in.getIntOr("XpTotal", 0);
        p.setScore(in.getIntOr("Score", 0));
        p.lastSentExp = -1; // vanilla resends the xp bar
        p.getFoodData().readAdditionalSaveData(in);
        p.setHealth(in.getFloatOr("Health", p.getMaxHealth()));
        p.removeAllEffects(EntityPotionEffectEvent.Cause.PLUGIN);
        for (MobEffectInstance effect : in.read("active_effects", MobEffectInstance.CODEC.listOf()).orElse(List.of())) {
            p.addEffect(effect, EntityPotionEffectEvent.Cause.PLUGIN);
        }
        p.setRespawnPosition(in.read("respawn", ServerPlayer.RespawnConfig.CODEC).orElse(null), false);
        p.inventoryMenu.sendAllDataToRemote();
    }

    /** A state from an older Minecraft goes through vanilla's data fixer for player files first. */
    private static CompoundTag fix(CompoundTag state) {
        int version = NbtUtils.getDataVersion(state, -1);
        if (version < 0) return state;
        return DataFixTypes.PLAYER.updateToCurrentVersion(server().getFixerUpper(), state, version);
    }

    // ---- inventory objects: one group's inventory or ender chest, live or saved ----

    /**
     * Which inventory an inventory object means: a player's main inventory or ender chest, of one group (null: the
     * live one, the group the player is in now).
     */
    public record Target(UUID player, boolean ender, String group) {
        public int size() {
            return ender ? ENDER_SLOTS : PLAYER_SLOTS;
        }
    }

    /**
     * A slot as a script writes it: a whole number (Paper's numbering: 0-8 hotbar, 9-35 the rest, 36-39 feet to head,
     * 40 offhand; an ender chest 0-26) or one of vanilla's slot names as commands take them ("hotbar.0",
     * "armor.head", "weapon.offhand", "enderchest.3", "container.5"). Gives the slot's number in this inventory.
     */
    public static int slot(Fields a, Target t) {
        String what = a.what();
        Object raw = a.required("slot", "a slot number or a slot name like \"hotbar.0\"");
        int size = t.size();
        if (raw instanceof String name) {
            SlotRange range = SlotRanges.nameToIds(name);
            // FORMAT: an unknown slot name
            if (range == null || range.size() != 1) throw new IllegalArgumentException(what + ": slot \"" + name
                    + "\" is not one slot (vanilla's names: hotbar.0, inventory.0, armor.head, weapon.offhand, enderchest.0, container.0, ...)");
            int id = range.slots().getInt(0), n = fromVanilla(id, t);
            // FORMAT: a slot name this inventory doesn't have
            if (n < 0) throw new IllegalArgumentException(what + ": slot \"" + name + "\" is not in " + (t.ender
                    ? "an ender chest (enderchest.0 to enderchest.26, or 0 to 26)" : "a player's inventory"));
            return n;
        }
        int n = a.whole("slot", 0);
        if (n < 0 || n >= size) throw a.wrong("slot", "a slot from 0 to " + (size - 1) + " or a slot name like \"hotbar.0\"", raw);
        return n;
    }

    /** One of vanilla's command slot ids -> this inventory's slot number; -1 if it has no such slot. */
    private static int fromVanilla(int id, Target t) {
        if (t.ender) {
            if (id >= 200 && id < 200 + ENDER_SLOTS) return id - 200; // enderchest.N
            return id >= 0 && id < ENDER_SLOTS ? id : -1; // container.N
        }
        if (id >= 0 && id < PLAYER_SLOTS) return id; // hotbar.N, inventory.N (9 + N), container.N
        for (var e : Inventory.EQUIPMENT_SLOT_MAPPING.int2ObjectEntrySet()) {
            EquipmentSlot slot = e.getValue();
            if (slot.getIndex(98) == id && slot.getType() == EquipmentSlot.Type.HAND) return e.getIntKey(); // weapon.offhand
            if (slot.getIndex(100) == id && slot.getType() == EquipmentSlot.Type.HUMANOID_ARMOR) return e.getIntKey(); // armor.*
        }
        return -1;
    }

    /** A copy of the item in a slot (empty stack: nothing there). */
    public static ItemStack get(Target t, int slot) {
        ServerPlayer p = server().getPlayerList().getPlayer(t.player);
        if (p != null && live(p, t)) return container(p, t).getItem(slot).copy();
        CompoundTag state = p != null ? savedState(p, t.group) : offlineState(t);
        if (state == null) return ItemStack.EMPTY;
        return items(state, t, p != null ? p.registryAccess() : server().registryAccess())[slot].copy();
    }

    /** Puts a copy of the item into a slot (empty stack: clears it). */
    public static void set(Target t, int slot, ItemStack item) {
        ServerPlayer p = server().getPlayerList().getPlayer(t.player);
        if (p != null && live(p, t)) {
            container(p, t).setItem(slot, item.copy());
            p.inventoryMenu.broadcastChanges();
            return;
        }
        if (p != null) {
            CraftPersistentDataContainer pdc = container(p);
            CompoundTag saved = pdc.getTag(SAVED) instanceof CompoundTag c ? c.copy() : new CompoundTag();
            CompoundTag state = saved.get(t.group) instanceof CompoundTag c ? fix(c) : new CompoundTag();
            if (!state.contains("DataVersion")) NbtUtils.addCurrentDataVersion(state);
            setItem(state, t, slot, item, p.registryAccess());
            saved.put(t.group, state);
            pdc.put(SAVED, saved);
            return;
        }
        writeOffline(t, slot, item);
    }

    /** Whether the target is the online player's live inventory (no group named, or the group they are in now). */
    private static boolean live(ServerPlayer p, Target t) {
        return t.group == null || t.group.equals(current(p));
    }

    private static Container container(ServerPlayer p, Target t) {
        return t.ender ? p.getEnderChestInventory() : p.getInventory();
    }

    /** An online player's saved state of another group (null: none yet, a fresh start). */
    private static CompoundTag savedState(ServerPlayer p, String group) {
        if (!(container(p).getTag(SAVED) instanceof CompoundTag saved)) return null;
        return saved.get(group) instanceof CompoundTag c ? fix(c.copy()) : null;
    }

    // ---- states as tags (saved groups, offline player files): vanilla's keys and codecs ----

    /** Every slot of a state's inventory (or ender chest) as stacks, empty where nothing is. */
    private static ItemStack[] items(CompoundTag state, Target t, HolderLookup.Provider registries) {
        ItemStack[] out = new ItemStack[t.size()];
        java.util.Arrays.fill(out, ItemStack.EMPTY);
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, registries, state);
        for (ItemStackWithSlot s : in.listOrEmpty(t.ender ? "EnderItems" : "Inventory", ItemStackWithSlot.CODEC)) {
            int limit = t.ender ? ENDER_SLOTS : Inventory.INVENTORY_SIZE;
            if (s.isValidInContainer(limit)) out[s.slot()] = s.stack();
        }
        if (!t.ender) {
            EntityEquipment eq = in.read("equipment", EntityEquipment.CODEC).orElseGet(EntityEquipment::new);
            for (var e : Inventory.EQUIPMENT_SLOT_MAPPING.int2ObjectEntrySet()) out[e.getIntKey()] = eq.get(e.getValue());
        }
        return out;
    }

    /** One slot of a state changed, written back with vanilla's codecs (the rest of the state stays as it is). */
    private static void setItem(CompoundTag state, Target t, int slot, ItemStack item, HolderLookup.Provider registries) {
        ItemStack[] all = items(state, t, registries);
        all[slot] = item.copy();
        TagValueOutput out = TagValueOutput.createWrappingWithContext(ProblemReporter.DISCARDING, registries, state);
        int listed = t.ender ? ENDER_SLOTS : Inventory.INVENTORY_SIZE;
        ValueOutput.TypedOutputList<ItemStackWithSlot> list = out.list(t.ender ? "EnderItems" : "Inventory", ItemStackWithSlot.CODEC);
        for (int i = 0; i < listed; i++) if (!all[i].isEmpty()) list.add(new ItemStackWithSlot(i, all[i]));
        if (!t.ender) {
            EntityEquipment eq = new EntityEquipment();
            for (var e : Inventory.EQUIPMENT_SLOT_MAPPING.int2ObjectEntrySet()) eq.set(e.getValue(), all[e.getIntKey()]);
            if (eq.isEmpty()) out.discard("equipment");
            else out.store("equipment", EntityEquipment.CODEC, eq);
        }
    }

    private static Path playerFile(UUID uuid) {
        return server().storageSource.getLevelPath(LevelResource.PLAYER_DATA_DIR).resolve(uuid + ".dat");
    }

    /** An offline player's whole file, fixed to this version; null if the player has no file. */
    private static CompoundTag readFile(UUID uuid) {
        Path path = playerFile(uuid);
        if (!Files.isRegularFile(path)) return null;
        try {
            return fix(NbtIo.readCompressed(path, NbtAccounter.unlimitedHeap()));
        } catch (IOException e) {
            // FORMAT: an offline player's file can't be read for an inventory
            throw new IllegalStateException("the player file can't be read (" + e.getMessage() + ")");
        }
    }

    /** The group an offline player's live state (the file's own Inventory) belongs to. */
    private static String fileGroup(CompoundTag whole) {
        CompoundTag values = whole.getCompoundOrEmpty(BUKKIT_VALUES);
        return values.get(CURRENT) instanceof StringTag(String value) ? value : DEFAULT;
    }

    /** The state an offline target reads: the file itself for the group they were in, else that group's entry. */
    private static CompoundTag offlineState(Target t) {
        CompoundTag whole = readFile(t.player);
        if (whole == null) return null;
        if (t.group == null || t.group.equals(fileGroup(whole))) return whole;
        CompoundTag saved = whole.getCompoundOrEmpty(BUKKIT_VALUES).getCompoundOrEmpty(SAVED);
        return saved.get(t.group) instanceof CompoundTag c ? fix(c.copy()) : null;
    }

    private static void writeOffline(Target t, int slot, ItemStack item) {
        CompoundTag whole = readFile(t.player);
        // FORMAT: changing the inventory of a player who never joined
        if (whole == null) throw new IllegalArgumentException("this player has never joined (no player file yet)");
        var registries = server().registryAccess();
        if (t.group == null || t.group.equals(fileGroup(whole))) {
            setItem(whole, t, slot, item, registries);
        } else {
            CompoundTag values = whole.getCompoundOrEmpty(BUKKIT_VALUES);
            CompoundTag saved = values.getCompoundOrEmpty(SAVED);
            CompoundTag state = saved.get(t.group) instanceof CompoundTag c ? fix(c.copy()) : new CompoundTag();
            if (!state.contains("DataVersion")) NbtUtils.addCurrentDataVersion(state);
            setItem(state, t, slot, item, registries);
            saved.put(t.group, state);
            values.put(SAVED, saved);
            whole.put(BUKKIT_VALUES, values);
        }
        Path path = playerFile(t.player);
        try {
            Path fresh = Files.createTempFile(path.getParent(), t.player + "-", ".dat");
            NbtIo.writeCompressed(whole, fresh);
            Util.safeReplaceFile(path, fresh, path.resolveSibling(t.player + ".dat_old"));
        } catch (IOException e) {
            // FORMAT: an offline player's file couldn't be written for an inventory
            throw new IllegalStateException("the player file could not be written: " + e.getMessage());
        }
    }

    /** Every group a player has a saved state for, plus the live one (for docs and errors). */
    public static List<String> groups(ServerPlayer p) {
        List<String> out = new ArrayList<>();
        out.add(current(p));
        if (container(p).getTag(SAVED) instanceof CompoundTag saved) out.addAll(saved.keySet());
        return out;
    }

    // ---- last location per world (forced_spawn = false) ----

    private static final String LAST = "lullaby:last_locations";
    private static final NamespacedKey LAST_KEY = NamespacedKey.fromString(LAST);

    /** Remembers where the player was in a world when they left it (x, y, z, yaw, pitch). */
    public static void rememberLast(ServerPlayer p, String world, double x, double y, double z, float yaw, float pitch) {
        CraftPersistentDataContainer pdc = container(p);
        CompoundTag all = pdc.getTag(LAST) instanceof CompoundTag c ? c.copy() : new CompoundTag();
        net.minecraft.nbt.ListTag l = new net.minecraft.nbt.ListTag();
        for (double d : new double[]{x, y, z, yaw, pitch}) l.add(net.minecraft.nbt.DoubleTag.valueOf(d));
        all.put(world, l);
        pdc.put(LAST, all);
    }

    /** Forgets the last location in a world (they died there: the death spot is no place to come back to). */
    public static void forgetLast(ServerPlayer p, String world) {
        CraftPersistentDataContainer pdc = container(p);
        if (!(pdc.getTag(LAST) instanceof CompoundTag c) || !c.contains(world)) return;
        CompoundTag all = c.copy();
        all.remove(world);
        if (all.isEmpty()) pdc.remove(LAST_KEY);
        else pdc.put(LAST, all);
    }

    /** The last location in a world: {x, y, z, yaw, pitch}, or null if none is known. */
    public static double[] last(ServerPlayer p, String world) {
        if (!(container(p).getTag(LAST) instanceof CompoundTag c)) return null;
        if (!(c.get(world) instanceof net.minecraft.nbt.ListTag l) || l.size() != 5) return null;
        double[] out = new double[5];
        for (int i = 0; i < 5; i++) out[i] = l.getDoubleOr(i, 0);
        return out;
    }
}
