package com.autocart.client;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Reine Client-Logik: erkennt den eigenen Pfeil, berechnet den Landepunkt und setzt
 * Schienen/Loren mit ganz normalen Block-Interaktionen (funktioniert auf jedem Server).
 * Schienen und Loren müssen dafür in der Hotbar liegen, das Ziel in Reichweite.
 */
public final class ClientPlacer {
    private static final double REACH = 4.5;
    private static final int ACTION_DELAY = 2;          // Ticks zwischen zwei Platzierungen
    private static final int PLAN_LIFETIME = 20 * 60;   // 60 s warten, bis man nah genug ist
    private static final int STATION_LIFETIME = 20 * 60 * 20;
    private static final int MAX_STATIONS = 4;
    private static final int CART_MAX_RAIL_AGE = 25;   // ~1 s: nur auf frisch gesetzten Schienen Loren platzieren

    private static final Set<Integer> SEEN = new HashSet<>();
    private static long now = 0;
    private static long lastShot = -100;
    private static long nextAction = 0;
    private static Plan plan;
    private static final List<Station> STATIONS = new ArrayList<>();

    private static final class Action {
        final BlockPos pos;
        final boolean cart;
        int tries;
        Action(BlockPos pos, boolean cart) { this.pos = pos; this.cart = cart; }
    }

    private static final class Plan {
        final List<Action> actions = new ArrayList<>();
        final List<BlockPos> rails;
        final Direction facing;
        final long expires;
        boolean told;
        final Map<BlockPos, Long> placedAt = new HashMap<>();
        Plan(List<BlockPos> rails, Direction facing, long expires) {
            this.rails = rails; this.facing = facing; this.expires = expires;
        }
    }

    private static final class Station {
        final Level level;
        final List<BlockPos> rails;
        final long expires;
        long nextRefill;
        boolean warned;
        Station(Level level, List<BlockPos> rails, long expires, long nextRefill) {
            this.level = level; this.rails = rails; this.expires = expires; this.nextRefill = nextRefill;
        }
    }

    private ClientPlacer() {}

    // ------------------------------------------------------------------ Tick

    public static void tick(Minecraft mc) {
        if (mc.level == null || mc.player == null || mc.gameMode == null) {
            SEEN.clear();
            plan = null;
            STATIONS.clear();
            return;
        }
        now++;
        ClientConfig cfg = ClientConfig.get();
        if (!cfg.enabled) {
            plan = null;
            return;
        }
        try {
            detectArrows(mc, cfg);
            runPlan(mc);
            runStations(mc, cfg);
        } catch (RuntimeException e) {
            plan = null; // lieber abbrechen als das Spiel zu crashen
        }
    }

    private static void detectArrows(Minecraft mc, ClientConfig cfg) {
        for (Entity e : mc.level.entitiesForRendering()) {
            EntityType<?> type = e.getType();
            if (type != EntityType.ARROW && type != EntityType.SPECTRAL_ARROW) continue;
            if (!SEEN.add(e.getId())) continue;
            if (e.tickCount > 3) continue;
            if (!(e instanceof Projectile p) || p.getOwner() != mc.player) continue;
            if (now - lastShot < 8) continue;
            lastShot = now;
            startPlan(mc, cfg, e.position(), e.getDeltaMovement());
        }
        if (SEEN.size() > 500) SEEN.clear();
    }

    // ------------------------------------------------------------------ Plan

    private static void startPlan(Minecraft mc, ClientConfig cfg, Vec3 pos, Vec3 vel) {
        if (hotbarSlot(mc, Items.TNT_MINECART) < 0) {
            msg(mc, "Auto Cart: keine TNT-Lore im Inventar");
            return;
        }
        if (hotbarSlot(mc, Items.RAIL) < 0) {
            msg(mc, "Auto Cart: keine Schienen im Inventar");
            return;
        }
        Level level = mc.level;
        BlockHitResult hit = predictLanding(level, mc.player, pos, vel);
        if (hit == null) return;
        BlockPos start = findRailSpot(level, hit);
        if (start == null) return;
        if (isRail(level, start)) return; // alte Schiene: nichts darauf platzieren

        Direction facing = Direction.getApproximateNearest(vel.x, 0.0, vel.z);
        List<BlockPos> rails = new ArrayList<>();
        rails.add(start);
        for (int i = 1; i < cfg.carts; i++) {
            BlockPos next = rails.get(i - 1).relative(facing);
            if (!canPlaceRail(level, next)) break;
            rails.add(next);
        }

        Plan p = new Plan(rails, facing, now + PLAN_LIFETIME);
        for (BlockPos r : rails) p.actions.add(new Action(r, false));
        for (BlockPos r : rails) p.actions.add(new Action(r, true));
        plan = p;
        nextAction = now;
    }

    private static void runPlan(Minecraft mc) {
        if (plan == null) return;
        if (now >= plan.expires) {
            msg(mc, "Auto Cart: Ziel nicht rechtzeitig erreicht");
            plan = null;
            return;
        }
        if (now < nextAction) return;
        if (plan.actions.isEmpty()) {
            finishPlan(mc);
            return;
        }

        Action a = plan.actions.get(0);
        if (!inReach(mc, a.pos)) {
            if (!plan.told) {
                plan.told = true;
                msg(mc, "Auto Cart: Ziel zu weit weg - geh näher heran (max. 4,5 Blöcke)");
            }
            return;
        }

        Level level = mc.level;
        if (!a.cart) {
            int slot = hotbarSlot(mc, Items.RAIL);
            if (slot < 0) {
                msg(mc, "Auto Cart: keine Schienen mehr im Inventar");
                plan = null;
                return;
            }
            BlockPos below = a.pos.below();
            BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(below).add(0, 0.5, 0), Direction.UP, below, false);
            boolean ok = use(mc, slot, hit);
            if (ok) plan.placedAt.put(a.pos, now);
            if (ok || ++a.tries >= 3) plan.actions.remove(0);
        } else {
            Long placed = plan.placedAt.get(a.pos);
            if (placed == null || now - placed > CART_MAX_RAIL_AGE) {   // Schiene zu alt: keine Lore
                plan.actions.remove(0);
                nextAction = now;
                return;
            }
            if (!isRail(level, a.pos)) {          // Schiene noch nicht vom Server bestätigt
                if (++a.tries > 15) plan.actions.remove(0);
                nextAction = now + 2;
                return;
            }
            if (hasCart(level, a.pos)) {
                plan.actions.remove(0);
            } else {
                int slot = hotbarSlot(mc, Items.TNT_MINECART);
                if (slot < 0) {
                    msg(mc, "Auto Cart: keine TNT-Loren mehr im Inventar");
                    plan = null;
                    return;
                }
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(a.pos), Direction.UP, a.pos, false);
                boolean ok = use(mc, slot, hit);
                if (ok || ++a.tries >= 3) plan.actions.remove(0);
            }
        }
        nextAction = now + ACTION_DELAY;
    }

    private static void finishPlan(Minecraft mc) {
        ClientConfig cfg = ClientConfig.get();
        if (cfg.refill && !plan.placedAt.isEmpty()) {
            STATIONS.add(new Station(mc.level, new ArrayList<>(plan.placedAt.keySet()), now + STATION_LIFETIME, now + cfg.refillTicks));
            while (STATIONS.size() > MAX_STATIONS) STATIONS.remove(0);
        }
        plan = null;
    }

    // ------------------------------------------------------------------ Nachfüllen

    private static void runStations(Minecraft mc, ClientConfig cfg) {
        if (STATIONS.isEmpty() || !cfg.refill) return;
        Iterator<Station> it = STATIONS.iterator();
        while (it.hasNext()) {
            Station st = it.next();
            if (now >= st.expires || st.level != mc.level || st.rails.isEmpty()) {
                it.remove();
                continue;
            }
            if (now < st.nextRefill) continue;
            st.nextRefill = now + cfg.refillTicks;

            Iterator<BlockPos> rit = st.rails.iterator();
            while (rit.hasNext()) {
                BlockPos pos = rit.next();
                if (!mc.level.hasChunkAt(pos)) continue;
                if (!isRail(mc.level, pos)) {
                    rit.remove();
                    continue;
                }
                if (hasCart(mc.level, pos) || !inReach(mc, pos)) continue;
                int slot = hotbarSlot(mc, Items.TNT_MINECART);
                if (slot < 0) {
                    if (!st.warned) {
                        st.warned = true;
                        msg(mc, "Auto Cart: keine TNT-Loren mehr im Inventar");
                    }
                    break;
                }
                st.warned = false;
                use(mc, slot, new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false));
                break; // pro Durchlauf nur eine Lore
            }
        }
    }

    // ------------------------------------------------------------------ Flugbahn

    private static BlockHitResult predictLanding(Level level, Entity context, Vec3 start, Vec3 velocity) {
        Vec3 pos = start;
        Vec3 vel = velocity;
        for (int i = 0; i < 400; i++) {
            Vec3 next = pos.add(vel);
            BlockHitResult hit = level.clip(new ClipContext(pos, next,
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, context));
            if (hit.getType() == HitResult.Type.BLOCK) return hit;
            pos = next;
            if (pos.y < level.getMinY() - 16) return null;
            vel = vel.scale(0.99).add(0.0, -0.05, 0.0);
        }
        return null;
    }

    private static BlockPos findRailSpot(Level level, BlockHitResult hit) {
        Direction side = hit.getDirection();
        BlockPos base = hit.getBlockPos();
        BlockPos candidate = side == Direction.DOWN ? base.below() : base.relative(side);
        for (int i = 0; i < 5; i++) {
            BlockPos p = candidate.below(i);
            if (isRail(level, p) || canPlaceRail(level, p)) return p;
        }
        return null;
    }

    // ------------------------------------------------------------------ Helfer

    private static boolean use(Minecraft mc, int slot, BlockHitResult hit) {
        Inventory inv = mc.player.getInventory();
        int previous = inv.getSelectedSlot();
        inv.setSelectedSlot(slot);
        InteractionResult result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
        inv.setSelectedSlot(previous);
        boolean ok = result.consumesAction();
        if (ok) mc.player.swing(InteractionHand.MAIN_HAND);
        return ok;
    }

    /** Hotbar-Slot des Items; fehlt es dort, wird es aus dem Inventar in die Hotbar getauscht. */
    private static int hotbarSlot(Minecraft mc, Item item) {
        Inventory inv = mc.player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(item)) return i;
        }
        if (mc.screen != null || mc.gameMode == null) return -1;
        for (int i = 9; i < 36; i++) {
            if (!inv.getItem(i).is(item)) continue;
            int target = freeHotbarSlot(inv);
            if (target < 0) return -1;
            mc.gameMode.handleInventoryMouseClick(mc.player.inventoryMenu.containerId, i, target,
                    ClickType.SWAP, mc.player);
            return inv.getItem(target).is(item) ? target : -1;
        }
        return -1;
    }

    /** Leerer Slot, sonst einer, der nicht gewählt ist und kein Werkzeug der Mod/Bogen enthält. */
    private static int freeHotbarSlot(Inventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).isEmpty()) return i;
        }
        for (int i = 8; i >= 0; i--) {
            if (i == inv.getSelectedSlot()) continue;
            ItemStack st = inv.getItem(i);
            if (st.is(Items.RAIL) || st.is(Items.TNT_MINECART) || st.is(Items.BOW) || st.is(Items.CROSSBOW)) continue;
            return i;
        }
        return -1;
    }

    private static boolean inReach(Minecraft mc, BlockPos pos) {
        return mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) <= REACH;
    }

    private static boolean isRail(Level level, BlockPos pos) {
        return level.getBlockState(pos).getBlock() instanceof BaseRailBlock;
    }

    private static boolean canPlaceRail(Level level, BlockPos pos) {
        return level.getBlockState(pos).canBeReplaced()
                && level.getFluidState(pos).isEmpty()
                && Blocks.RAIL.defaultBlockState().canSurvive(level, pos);
    }

    private static boolean hasCart(Level level, BlockPos pos) {
        return !level.getEntities((Entity) null, new AABB(pos), e -> e.getType() == EntityType.TNT_MINECART).isEmpty();
    }

    private static void msg(Minecraft mc, String text) {
        mc.player.displayClientMessage(Component.literal(text), true);
    }
}
