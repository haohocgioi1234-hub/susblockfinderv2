package com.example.addon.modules;

import com.example.addon.AddonTemplate;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ItemEnchantmentsComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.tag.EnchantmentTags;
import net.minecraft.screen.EnchantmentScreenHandler;
import net.minecraft.screen.GrindstoneScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.function.Predicate;

/**
 * AutoEnchant (Meteor Client addon module, written for Minecraft 1.21.4+ / Yarn mappings)
 *
 * Loop:
 *   1. Every un-enchanted copy of <item> in the inventory goes through a nearby enchanting table.
 *        - If one of the 3 slots shows the wanted enchantment as its clue -> use that slot.
 *        - Else if the top slot (level 30 slot) clue is compatible with the wanted enchantment
 *          (e.g. Unbreaking, so the wanted one may still be rolled) -> use the top slot.
 *        - Else (top slot clue conflicts, e.g. another Protection type) -> use the cheapest slot
 *          (level 1) just to "burn" the item and save XP.
 *   2. Once nothing un-enchanted is left, every item that has enchantments but NOT the wanted one
 *      is sent through a nearby grindstone (curses stay, so curse-only items are ignored).
 *   3. Repeat until all items have the wanted enchantment, then the module turns itself off.
 */
public class AutoEnchant extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Item> item = sgGeneral.add(new ItemSetting.Builder()
        .name("item")
        .description("The item to enchant (e.g. diamond chestplate).")
        .defaultValue(Items.DIAMOND_CHESTPLATE)
        .build()
    );

    // Plain text id so it compiles on any Meteor version (e.g. blast_protection, fire_protection, unbreaking, sharpness).
    private final Setting<String> enchantment = sgGeneral.add(new StringSetting.Builder()
        .name("enchantment")
        .description("Enchantment id to find, e.g. blast_protection, protection, unbreaking, sharpness.")
        .defaultValue("blast_protection")
        .build()
    );

    private final Setting<Integer> delay = sgGeneral.add(new IntSetting.Builder()
        .name("delay")
        .description("Ticks to wait between actions.")
        .defaultValue(4)
        .min(1)
        .sliderMax(20)
        .build()
    );

    private final Setting<Double> range = sgGeneral.add(new DoubleSetting.Builder()
        .name("range")
        .description("How far to look for an enchanting table / grindstone.")
        .defaultValue(4.5)
        .min(1)
        .sliderMax(6)
        .build()
    );

    private enum State { SCAN, OPEN_TABLE, ENCHANTING, OPEN_GRINDSTONE, GRINDING }

    private State state = State.SCAN;
    private int timer;
    private int waiting;
    private int clickWait;
    private int openAttempts;

    private RegistryKey<Enchantment> targetKey;
    private RegistryEntry<Enchantment> target;

    public AutoEnchant() {
        super(AddonTemplate.CATEGORY, "auto-enchant", "Enchants items until they have the enchantment you want, grinding the wrong ones.");
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onActivate() {
        state = State.SCAN;
        timer = 0;
        waiting = 0;
        clickWait = 0;
        openAttempts = 0;

        if (mc.world == null) return;

        String raw = enchantment.get().trim().toLowerCase();
        if (raw.isEmpty()) {
            error("Type an enchantment id, e.g. blast_protection.");
            toggle();
            return;
        }
        Identifier id = Identifier.tryParse(raw.contains(":") ? raw : "minecraft:" + raw);
        if (id == null) {
            error("'%s' is not a valid enchantment id.", raw);
            toggle();
            return;
        }

        targetKey = RegistryKey.of(RegistryKeys.ENCHANTMENT, id);
        Registry<Enchantment> registry = mc.world.getRegistryManager().getOrThrow(RegistryKeys.ENCHANTMENT);
        target = registry.getOptional(targetKey).orElse(null);
        if (target == null) {
            error("Unknown enchantment '%s'.", raw);
            toggle();
            return;
        }

        if (!target.value().isSupportedItem(new ItemStack(item.get()))) {
            error("That enchantment cannot be applied to that item.");
            toggle();
            return;
        }
        if (!target.isIn(EnchantmentTags.IN_ENCHANTING_TABLE)) {
            error("That enchantment can't be obtained from an enchanting table (treasure only).");
            toggle();
        }
    }

    @Override
    public void onDeactivate() {
        if (mc.player != null && (mc.player.currentScreenHandler instanceof EnchantmentScreenHandler
            || mc.player.currentScreenHandler instanceof GrindstoneScreenHandler)) {
            mc.player.closeHandledScreen();
        }
    }

    // ------------------------------------------------------------------ main loop

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null || target == null) return;
        if (timer > 0) { timer--; return; }

        switch (state) {
            case SCAN -> scan();
            case OPEN_TABLE -> openBlock(Blocks.ENCHANTING_TABLE, "enchanting table", State.ENCHANTING);
            case ENCHANTING -> enchantTick();
            case OPEN_GRINDSTONE -> openBlock(Blocks.GRINDSTONE, "grindstone", State.GRINDING);
            case GRINDING -> grindTick();
        }
    }

    private void scan() {
        int fresh = 0, wrong = 0, done = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = mc.player.getInventory().getStack(i);
            if (isFresh(s)) fresh++;
            else if (isWrong(s)) wrong++;
            else if (s.isOf(item.get()) && hasTarget(s)) done++;
        }

        if (fresh > 0) {
            state = State.OPEN_TABLE;
        } else if (wrong > 0) {
            state = State.OPEN_GRINDSTONE;
        } else {
            info("Finished: %d item(s) have the wanted enchantment.", done);
            toggle();
            return;
        }
        openAttempts = 0;
        waiting = 0;
        clickWait = 0;
    }

    // ------------------------------------------------------------------ opening blocks

    private void openBlock(Block block, String name, State next) {
        ScreenHandler handler = mc.player.currentScreenHandler;
        boolean open = next == State.ENCHANTING
            ? handler instanceof EnchantmentScreenHandler
            : handler instanceof GrindstoneScreenHandler;

        if (open) {
            state = next;
            waiting = 0;
            return;
        }
        if (mc.currentScreen != null) return; // some other screen is open, wait

        BlockPos pos = findBlock(block);
        if (pos == null) {
            error("No %s within range.", name);
            toggle();
            return;
        }
        if (++openAttempts > 6) {
            error("Could not open the %s.", name);
            toggle();
            return;
        }

        mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND,
            new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false));
        mc.player.swingHand(Hand.MAIN_HAND);
        timer = Math.max(delay.get(), 8);
    }

    private BlockPos findBlock(Block block) {
        int r = (int) Math.ceil(range.get());
        BlockPos center = mc.player.getBlockPos();
        Vec3d eye = mc.player.getEyePos();
        double maxSq = range.get() * range.get();
        BlockPos best = null;
        double bestSq = Double.MAX_VALUE;

        for (int x = -r; x <= r; x++) {
            for (int y = -r; y <= r; y++) {
                for (int z = -r; z <= r; z++) {
                    BlockPos pos = center.add(x, y, z);
                    if (!mc.world.getBlockState(pos).isOf(block)) continue;
                    double d = eye.squaredDistanceTo(Vec3d.ofCenter(pos));
                    if (d <= maxSq && d < bestSq) {
                        bestSq = d;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ enchanting

    private void enchantTick() {
        if (!(mc.player.currentScreenHandler instanceof EnchantmentScreenHandler h)) {
            state = State.OPEN_TABLE;
            return;
        }

        boolean free = mc.player.getAbilities().creativeMode;
        Slot itemSlot = h.getSlot(0);

        // Slot empty -> load next un-enchanted item (or finish this phase)
        if (!itemSlot.hasStack()) {
            int src = findInv(h, 2, this::isFresh);
            if (src == -1) {
                mc.player.closeHandledScreen();
                state = State.SCAN;
                timer = delay.get();
                return;
            }
            quickMove(h, src);
            waiting = 0;
            clickWait = 0;
            timer = delay.get();
            return;
        }

        ItemStack inTable = itemSlot.getStack();

        // Already enchanted -> take it out
        if (hasAnyEnchant(inTable)) {
            quickMove(h, 0);
            timer = delay.get();
            return;
        }

        if (clickWait > 0) { clickWait--; return; }

        // Lapis
        if (!free && h.getSlot(1).getStack().getCount() < 3) {
            int lapis = findInv(h, 2, s -> s.isOf(Items.LAPIS_LAZULI));
            if (lapis != -1) {
                quickMove(h, lapis);
                timer = delay.get();
                return;
            }
        }

        // Wait for the server to send the 3 options
        if (h.enchantmentPower[0] <= 0) {
            if (++waiting > 40) {
                error("The table offers no enchantments (not enough bookshelves, or item can't be enchanted).");
                toggle();
            }
            return;
        }

        int choice = choose(h, free);
        if (choice == -1) {
            error("Not enough XP levels or lapis lazuli to continue.");
            toggle();
            return;
        }

        mc.interactionManager.clickButton(h.syncId, choice);
        clickWait = 20; // allow the server to answer before re-trying
        timer = delay.get();
    }

    /** Returns the table slot (0-2) to click, or -1 if nothing is affordable. */
    private int choose(EnchantmentScreenHandler h, boolean free) {
        int levels = mc.player.experienceLevel;
        int lapis = h.getSlot(1).getStack().getCount();

        boolean[] ok = new boolean[3];
        for (int i = 0; i < 3; i++) {
            ok[i] = h.enchantmentPower[i] > 0
                && (free || (levels >= h.enchantmentPower[i] && levels >= i + 1 && lapis >= i + 1));
        }

        // 1) A slot whose clue is exactly the wanted enchantment (cheapest first)
        for (int i = 0; i < 3; i++) {
            RegistryEntry<Enchantment> clue = clue(h, i);
            if (ok[i] && clue != null && clue.matchesKey(targetKey)) return i;
        }

        // 2) Top (level 30) slot whose clue does not conflict -> the wanted enchantment may be rolled with it
        if (ok[2] && compatible(clue(h, 2))) return 2;

        // 3) Otherwise burn the item as cheaply as possible
        for (int i = 0; i < 3; i++) if (ok[i]) return i;
        return -1;
    }

    private RegistryEntry<Enchantment> clue(EnchantmentScreenHandler h, int slot) {
        int raw = h.enchantmentId[slot];
        if (raw < 0) return null;
        Registry<Enchantment> registry = mc.world.getRegistryManager().getOrThrow(RegistryKeys.ENCHANTMENT);
        return registry.getEntry(raw).map(e -> (RegistryEntry<Enchantment>) e).orElse(null);
    }

    /** Can the wanted enchantment coexist with this clue? Unknown clue counts as compatible. */
    private boolean compatible(RegistryEntry<Enchantment> clue) {
        if (clue == null) return true;
        if (clue.matchesKey(targetKey)) return true;
        return Enchantment.canBeCombined(target, clue);
    }

    // ------------------------------------------------------------------ grinding

    private void grindTick() {
        if (!(mc.player.currentScreenHandler instanceof GrindstoneScreenHandler h)) {
            state = State.OPEN_GRINDSTONE;
            return;
        }

        // Take the result
        if (h.getSlot(2).hasStack()) {
            quickMove(h, 2);
            waiting = 0;
            timer = delay.get();
            return;
        }

        // Input present but no output yet -> wait
        if (h.getSlot(0).hasStack() || h.getSlot(1).hasStack()) {
            if (++waiting > 40) {
                error("Grindstone is not producing a result.");
                toggle();
            }
            return;
        }

        int src = findInv(h, 3, this::isWrong);
        if (src == -1) {
            mc.player.closeHandledScreen();
            state = State.SCAN; // back to enchanting the freshly ground items
            timer = delay.get();
            return;
        }
        quickMove(h, src);
        waiting = 0;
        timer = delay.get();
    }

    // ------------------------------------------------------------------ helpers

    private void quickMove(ScreenHandler h, int slot) {
        mc.interactionManager.clickSlot(h.syncId, slot, 0, SlotActionType.QUICK_MOVE, mc.player);
    }

    private int findInv(ScreenHandler h, int start, Predicate<ItemStack> predicate) {
        for (int i = start; i < h.slots.size(); i++) {
            ItemStack s = h.getSlot(i).getStack();
            if (!s.isEmpty() && predicate.test(s)) return i;
        }
        return -1;
    }

    private ItemEnchantmentsComponent enchants(ItemStack s) {
        return s.getOrDefault(DataComponentTypes.ENCHANTMENTS, ItemEnchantmentsComponent.DEFAULT);
    }

    private boolean hasAnyEnchant(ItemStack s) {
        return !enchants(s).isEmpty();
    }

    private boolean hasTarget(ItemStack s) {
        for (RegistryEntry<Enchantment> e : enchants(s).getEnchantments()) {
            if (e.matchesKey(targetKey)) return true;
        }
        return false;
    }

    /** Wanted item with no enchantments that can still be enchanted. */
    private boolean isFresh(ItemStack s) {
        return s.isOf(item.get()) && s.isEnchantable();
    }

    /** Wanted item with enchantments (not counting curses) but without the wanted one -> grind it. */
    private boolean isWrong(ItemStack s) {
        if (!s.isOf(item.get()) || hasTarget(s)) return false;
        for (RegistryEntry<Enchantment> e : enchants(s).getEnchantments()) {
            if (!e.isIn(EnchantmentTags.CURSE)) return true;
        }
        return false;
    }
}
