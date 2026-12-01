package dev.totemofmembers.fabric;

import com.mojang.serialization.Codec;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;

import java.util.ArrayList;
import java.util.List;

/**
 * Totem of Members: triple ender chest (81 slots) + custom totems, shown as 3 pages of 27 so vanilla clients can use it.
 *   page 1 = the player's normal vanilla ender chest (27 slots, so removing the mod loses nothing)
 *   page 2 + 3 = 54 extra slots, saved on the player as a persistent attachment
 * Server-side only: the client just sees a normal 4-row chest GUI.
 */
public class TotemOfMembersMod implements ModInitializer {
    public static final String MOD_ID = "totemofmembers";
    private static final int EXTRA_SLOTS = 54;

    /** Extra 54 slots, stored in the player's data. copyOnDeath = items survive death, like a real ender chest. */
    public static final AttachmentType<List<ItemStack>> EXTRA = AttachmentRegistry.<List<ItemStack>>create(
            Identifier.fromNamespaceAndPath(MOD_ID, "extra_slots"),
            builder -> builder
                    .persistent(Codec.list(ItemStack.OPTIONAL_CODEC))
                    .copyOnDeath());

    @Override
    public void onInitialize() {
        UseBlockCallback.EVENT.register(TotemOfMembersMod::onUseBlock);
        FriedNugtatoTotem.register();
    }

    private static InteractionResult onUseBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (hand != InteractionHand.MAIN_HAND || player.isSpectator()) return InteractionResult.PASS;

        BlockPos pos = hit.getBlockPos();
        if (!level.getBlockState(pos).is(Blocks.ENDER_CHEST)) return InteractionResult.PASS;

        // Vanilla behaviour: sneaking with an item in hand places blocks instead of opening.
        if (player.isShiftKeyDown() && !player.getMainHandItem().isEmpty()) return InteractionResult.PASS;

        // Vanilla behaviour: a solid block on top stops the chest from opening.
        BlockPos above = pos.above();
        if (level.getBlockState(above).isRedstoneConductor(level, above)) return InteractionResult.PASS;

        // Client side: just swallow the click, the server opens the GUI.
        if (!(player instanceof ServerPlayer sp)) return InteractionResult.SUCCESS;

        SimpleContainer extra = loadExtra(sp);
        PagedContainer paged = new PagedContainer(sp.getEnderChestInventory(), extra);

        sp.openMenu(new SimpleMenuProvider(
                (id, inv, p) -> new TripleEnderMenu(id, inv, paged, pos),
                Component.translatable("container.enderchest")));
        return InteractionResult.SUCCESS;
    }

    private static SimpleContainer loadExtra(ServerPlayer player) {
        SimpleContainer c = new SimpleContainer(EXTRA_SLOTS);
        List<ItemStack> saved = player.getAttached(EXTRA);
        if (saved != null) {
            for (int i = 0; i < Math.min(EXTRA_SLOTS, saved.size()); i++) {
                c.setItem(i, saved.get(i).copy());
            }
        }
        // Save to the player every time the extra part changes (no "on close" step to forget).
        c.addListener(changed -> saveExtra(player, c));
        return c;
    }

    private static void saveExtra(ServerPlayer player, SimpleContainer c) {
        List<ItemStack> out = new ArrayList<>(EXTRA_SLOTS);
        for (int i = 0; i < EXTRA_SLOTS; i++) out.add(c.getItem(i).copy());
        player.setAttached(EXTRA, out);
    }

    // ------------------------------------------------------------------------------------------
    // A 36-slot "view": slots 0-26 show the current page, slots 27-35 are the button row.
    // ------------------------------------------------------------------------------------------
    static final class PagedContainer implements Container {
        static final int PAGE_SLOTS = 27;
        static final int PAGES = 3;
        private static final int VANILLA_SLOTS = 27;

        private final Container vanilla;
        private final Container extra;
        private final ItemStack[] nav = new ItemStack[9];
        private int page = 0;

        PagedContainer(Container vanilla, Container extra) {
            this.vanilla = vanilla;
            this.extra = extra;
            rebuildNav();
        }

        int page() { return page; }

        void setPage(int newPage) {
            this.page = newPage;
            rebuildNav();
        }

        private void rebuildNav() {
            for (int i = 0; i < 9; i++) nav[i] = named(Items.GRAY_STAINED_GLASS_PANE, " ");
            if (page > 0) nav[0] = named(Items.ARROW, "< Previous page");
            if (page < PAGES - 1) nav[8] = named(Items.ARROW, "Next page >");
            nav[4] = named(Items.PAPER, "Page " + (page + 1) + " / " + PAGES);
        }

        private static ItemStack named(Item item, String name) {
            ItemStack s = new ItemStack(item);
            s.set(DataComponents.CUSTOM_NAME, Component.literal(name));
            return s;
        }

        // page 0 -> vanilla ender chest, pages 1-2 -> extra container
        private int overall(int slot) { return page * PAGE_SLOTS + slot; }
        private Container backing(int slot) { return overall(slot) < VANILLA_SLOTS ? vanilla : extra; }
        private int backingIndex(int slot) {
            int o = overall(slot);
            return o < VANILLA_SLOTS ? o : o - VANILLA_SLOTS;
        }

        @Override public int getContainerSize() { return 36; }

        @Override public boolean isEmpty() {
            for (int i = 0; i < PAGE_SLOTS; i++) if (!getItem(i).isEmpty()) return false;
            return true;
        }

        @Override public ItemStack getItem(int slot) {
            return slot < PAGE_SLOTS ? backing(slot).getItem(backingIndex(slot)) : nav[slot - PAGE_SLOTS];
        }

        @Override public ItemStack removeItem(int slot, int amount) {
            return slot < PAGE_SLOTS ? backing(slot).removeItem(backingIndex(slot), amount) : ItemStack.EMPTY;
        }

        @Override public ItemStack removeItemNoUpdate(int slot) {
            return slot < PAGE_SLOTS ? backing(slot).removeItemNoUpdate(backingIndex(slot)) : ItemStack.EMPTY;
        }

        @Override public void setItem(int slot, ItemStack stack) {
            if (slot < PAGE_SLOTS) backing(slot).setItem(backingIndex(slot), stack);
        }

        @Override public void setChanged() {
            vanilla.setChanged();
            extra.setChanged();
        }

        @Override public boolean stillValid(Player player) { return true; }

        @Override public void clearContent() { }
    }

    // ------------------------------------------------------------------------------------------
    // Same slot layout as a vanilla 4-row chest, so the vanilla client GUI works unchanged.
    // ------------------------------------------------------------------------------------------
    static final class TripleEnderMenu extends AbstractContainerMenu {
        private static final int NAV_START = 27;
        private static final int TOTAL = 36;

        private final PagedContainer paged;
        private final BlockPos pos;

        TripleEnderMenu(int id, Inventory inv, PagedContainer paged, BlockPos pos) {
            super(MenuType.GENERIC_9x4, id);
            this.paged = paged;
            this.pos = pos;

            for (int y = 0; y < 3; y++)
                for (int x = 0; x < 9; x++)
                    addSlot(new Slot(paged, x + y * 9, 8 + x * 18, 18 + y * 18));

            for (int x = 0; x < 9; x++)
                addSlot(new NavSlot(paged, NAV_START + x, 8 + x * 18, 18 + 3 * 18));

            for (int y = 0; y < 3; y++)
                for (int x = 0; x < 9; x++)
                    addSlot(new Slot(inv, x + y * 9 + 9, 8 + x * 18, 103 + y * 18));

            for (int x = 0; x < 9; x++)
                addSlot(new Slot(inv, x, 8 + x * 18, 161));
        }

        @Override
        public void clicked(int slotId, int button, ClickType clickType, Player player) {
            if (slotId >= NAV_START && slotId < TOTAL) {
                if (clickType != ClickType.QUICK_CRAFT) {
                    int page = paged.page();
                    if (slotId == NAV_START && page > 0) paged.setPage(page - 1);
                    else if (slotId == TOTAL - 1 && page < PagedContainer.PAGES - 1) paged.setPage(page + 1);
                    broadcastFullState(); // also undoes whatever the client guessed the click did
                }
                return;
            }
            super.clicked(slotId, button, clickType, player);
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            ItemStack moved = ItemStack.EMPTY;
            Slot slot = this.slots.get(index);
            if (slot != null && slot.hasItem()) {
                ItemStack stack = slot.getItem();
                moved = stack.copy();
                if (index < PagedContainer.PAGE_SLOTS) {
                    // chest page -> player inventory
                    if (!moveItemStackTo(stack, TOTAL, this.slots.size(), true)) return ItemStack.EMPTY;
                } else if (index < TOTAL) {
                    return ItemStack.EMPTY; // button row
                } else {
                    // player inventory -> current chest page
                    if (!moveItemStackTo(stack, 0, PagedContainer.PAGE_SLOTS, false)) return ItemStack.EMPTY;
                }
                if (stack.isEmpty()) slot.setByPlayer(ItemStack.EMPTY);
                else slot.setChanged();
            }
            return moved;
        }

        @Override
        public boolean stillValid(Player player) {
            return player.level().getBlockState(pos).is(Blocks.ENDER_CHEST)
                    && player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= 64.0;
        }

        /** Button slot: nothing can be taken from it or put into it. */
        private static final class NavSlot extends Slot {
            NavSlot(Container container, int index, int x, int y) { super(container, index, x, y); }
            @Override public boolean mayPlace(ItemStack stack) { return false; }
            @Override public boolean mayPickup(Player player) { return false; }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Fried Nugtato Totem: works like a totem of undying, and when it pops, potato minions spawn
    // and attack whatever killed you. Give it with the /give command from the chat message.
    // The item is a normal totem with the vanilla "death_protection" removed, so this code
    // (not vanilla) handles the pop. Vanilla players see a normal totem item.
    // ------------------------------------------------------------------------------------------
    static final class FriedNugtatoTotem {
        private static final String KEY = "fried_nugtato_totem";
        private static final String MINION_TAG = "totemofmembers_potato_minion";
        private static final int MINIONS = 6;                    // how many potatoes
        private static final int MINION_LIFETIME_TICKS = 20 * 20; // 20 seconds
        private static final double MINION_HEALTH = 8.0;          // 4 hearts

        private record Minion(Entity entity, long expiresAt) { }
        private static final List<Minion> ACTIVE = new ArrayList<>();

        static void register() {
            ServerLivingEntityEvents.ALLOW_DEATH.register(FriedNugtatoTotem::onAllowDeath);
            ServerTickEvents.END_SERVER_TICK.register(FriedNugtatoTotem::onTick);
            // Leftover minions from before a restart get removed when they load.
            ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
                if (entity.getTags().contains(MINION_TAG)) entity.discard();
            });
        }

        private static boolean onAllowDeath(LivingEntity entity, DamageSource source, float amount) {
            // Minions vanish when killed: no drops, no xp farming.
            if (entity.getTags().contains(MINION_TAG)) {
                entity.discard();
                return false;
            }

            if (!(entity instanceof ServerPlayer player)) return true;
            // Same as vanilla: totems don't save you from the void or /kill.
            if (source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) return true;

            ItemStack totem = findTotem(player);
            if (totem == null) return true;

            totem.shrink(1);
            player.setHealth(1.0F);
            player.removeAllEffects();
            player.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 900, 1));
            player.addEffect(new MobEffectInstance(MobEffects.ABSORPTION, 100, 1));
            player.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 800, 0));

            ServerLevel level = (ServerLevel) player.level();
            level.broadcastEntityEvent(player, (byte) 35); // the totem pop animation + particles

            spawnMinions(level, player, source.getEntity());
            return false; // you survive
        }

        private static ItemStack findTotem(ServerPlayer player) {
            for (InteractionHand hand : InteractionHand.values()) {
                ItemStack stack = player.getItemInHand(hand);
                CustomData data = stack.get(DataComponents.CUSTOM_DATA);
                if (!stack.isEmpty() && data != null && data.contains(KEY)) return stack;
            }
            return null;
        }

        private static void spawnMinions(ServerLevel level, ServerPlayer owner, Entity attackerEntity) {
            // source.getEntity() is the real attacker (the shooter if it was an arrow).
            LivingEntity target = (attackerEntity instanceof LivingEntity le && le != owner) ? le : null;
            long expires = level.getServer().getTickCount() + MINION_LIFETIME_TICKS;

            for (int i = 0; i < MINIONS; i++) {
                Zombie z = EntityType.ZOMBIE.create(level, EntitySpawnReason.TRIGGERED);
                if (z == null) continue;

                double angle = owner.getRandom().nextDouble() * Math.PI * 2;
                double radius = 1.5 + owner.getRandom().nextDouble();
                z.setPos(owner.getX() + Math.cos(angle) * radius, owner.getY(), owner.getZ() + Math.sin(angle) * radius);

                z.setBaby(true); // small, fast
                z.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.POTATO)); // potato on its head
                z.setDropChance(EquipmentSlot.HEAD, 0.0F);
                z.setCanPickUpLoot(false);
                z.setCustomName(Component.literal("Potato Minion"));
                z.setCustomNameVisible(true);

                AttributeInstance hp = z.getAttribute(Attributes.MAX_HEALTH);
                if (hp != null) hp.setBaseValue(MINION_HEALTH);
                z.setHealth((float) MINION_HEALTH);
                AttributeInstance reinforcements = z.getAttribute(Attributes.SPAWN_REINFORCEMENTS_CHANCE);
                if (reinforcements != null) reinforcements.setBaseValue(0.0);

                // Remove normal targeting so they never attack their owner, then aim at the attacker.
                z.targetSelector.removeAllGoals(goal -> true);
                if (target != null) z.setTarget(target);

                level.addFreshEntity(z);
                z.addTag(MINION_TAG); // tagged AFTER spawning so the load-cleanup above skips it
                ACTIVE.add(new Minion(z, expires));
            }
        }

        private static void onTick(MinecraftServer server) {
            if (ACTIVE.isEmpty()) return;
            long now = server.getTickCount();
            ACTIVE.removeIf(m -> {
                if (m.entity().isRemoved()) return true;
                if (now >= m.expiresAt()) {
                    m.entity().discard();
                    return true;
                }
                return false;
            });
        }
    }
}
