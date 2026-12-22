package com.einent.veinmining.systems;

import com.einent.veinmining.config.VeinMiningConfig;
import com.hypixel.hytale.component.AddReason;
import com.hypixel.hytale.component.Holder;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.vector.Rotation3f;

import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector3i;
import com.hypixel.hytale.protocol.GameMode;
import com.hypixel.hytale.protocol.SoundCategory;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockBreakingDropType;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockGathering;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.asset.type.item.config.Item;
import com.hypixel.hytale.server.core.asset.type.item.config.ItemTool;
import com.hypixel.hytale.server.core.asset.type.item.config.ItemToolSpec;
import com.hypixel.hytale.server.core.asset.type.soundevent.config.SoundEvent;
import com.hypixel.hytale.server.core.blocktype.component.BlockPhysics;
import com.hypixel.hytale.server.core.entity.ItemUtils;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.event.events.ecs.BreakBlockEvent;
import com.hypixel.hytale.server.core.inventory.Inventory;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.inventory.container.ItemContainer;
import com.hypixel.hytale.server.core.modules.entity.item.ItemComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.SoundUtil;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.accessor.SectionReader;
import com.hypixel.hytale.server.core.universe.world.chunk.BlockOperations;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkGrid;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.Config;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class MiningManager {

    public static final ThreadLocal<Boolean> IS_VEIN_MINING = ThreadLocal.withInitial(() -> false);
    private static final int PERFORM_BLOCK_UPDATE = 256;
    private static final Set<Vector3i> ACTIVE_VEINS = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static Method GET_DROPS_METHOD;
    private static Object ITEM_MODULE_INSTANCE;

    static {
        try {
            Class<?> itemModuleClass = Class.forName("com.hypixel.hytale.server.core.modules.item.ItemModule");
            ITEM_MODULE_INSTANCE = itemModuleClass.getMethod("get").invoke(null);
            GET_DROPS_METHOD = itemModuleClass.getMethod("getRandomItemDrops", String.class);
        } catch (Exception ignored) {}
    }

    private final Config<VeinMiningConfig> config;
    private final PatternCalculator patternCalculator;

    public MiningManager(Config<VeinMiningConfig> config) {
        this.config = config;
        this.patternCalculator = new PatternCalculator();
    }

    public static BlockType getBlockType(World world, int x, int y, int z) {
        if (world == null) return BlockType.EMPTY;
        SectionReader reader = new SectionReader(world.getChunkStore());
        int id = reader.getBlock(x, y, z);
        if (id == 0) return BlockType.EMPTY;
        BlockType type = BlockType.getAssetMap().getAsset(id);
        return type != null ? type : BlockType.EMPTY;
    }

    public static boolean setBlock(ChunkGrid chunkGrid, int x, int y, int z, String blockName, int flags) {
        if (chunkGrid == null) return false;
        Ref<ChunkStore> sectionRef = chunkGrid.getChunkSectionReferenceAtBlock(x, y, z);
        if (sectionRef == null || !sectionRef.isValid()) return false;
        int blockId = "Empty".equalsIgnoreCase(blockName) ? 0 : BlockType.getAssetMap().getIndex(blockName);
        BlockType blockType = (blockId == 0) ? BlockType.EMPTY : BlockType.getAssetMap().getAsset(blockId);
        return BlockOperations.setBlock(chunkGrid, sectionRef, x, y, z, blockId, blockType, 0, 0, flags);
    }

    public void performVeinMine(Player player, Ref<EntityStore> pRef, Vector3i startPos, String targetId, BlockType startBlockType, Store<EntityStore> store, String uuid, int effectiveLimit, ChunkGrid chunkGrid) {
        VeinMiningConfig cfg = config.get();
        PlayerRef playerRef = store.getComponent(pRef, PlayerRef.getComponentType());
        boolean isAdmin = playerRef.hasPermission("veinmining.admin");

        if (!cfg.isModEnabled(uuid, isAdmin)) return;

        World world = player.getWorld();
        InventoryComponent.Tool inv = store.getComponent(pRef, InventoryComponent.Tool.getComponentType());
        ItemStack tool = InventoryComponent.getItemInHand(store, pRef);
        if (tool == null || tool.isEmpty()) tool = null;
        String toolId = (tool != null) ? tool.getItem().getId() : "";

        if (cfg.isRequireValidTool()) {
            if (tool == null) return;
            boolean isValid = false;
            for (String allowedTool : cfg.getValidTools()) {
                if (toolId.contains(allowedTool)) { isValid = true; break; }
            }
            if (!isValid) return;
        }

        List<String> blockBlacklist = cfg.getBlockBlacklist();
        if (blockBlacklist.contains(targetId)) return;
        List<String> blockWhitelist = cfg.getBlockWhitelist();
        if (!blockWhitelist.isEmpty() && !blockWhitelist.contains(targetId)) return;

        String pattern = cfg.getValidatedPattern(uuid, null, isAdmin);
        String targetMode = cfg.getValidatedTargetMode(uuid, null, isAdmin);
        String oriMode = cfg.getPlayerOrientation(uuid);

        Vector3i hitFace = patternCalculator.getHitFace(startPos, store, pRef);
        Vector3i originStart = patternCalculator.getMultiblockOrigin(world, startPos);

        List<Vector3i> blocksToBreak;
        if ("freeform".equalsIgnoreCase(pattern)) {
            blocksToBreak = patternCalculator.getFreeformBlocks(world, startPos, targetId, effectiveLimit);
        } else {
            blocksToBreak = patternCalculator.getPatternBlocks(world, targetId, store, pRef, originStart, pattern, effectiveLimit, oriMode, hitFace)
                    .stream()
                    .map(pos -> patternCalculator.getMultiblockOrigin(world, pos))
                    .distinct()
                    .collect(Collectors.toList());
        }

        blocksToBreak.remove(startPos);
        blocksToBreak.remove(originStart);
        blocksToBreak.removeIf(pos -> pos.equals(startPos) || pos.equals(originStart));

        blocksToBreak.removeIf(pos -> {
            if (ACTIVE_VEINS.contains(pos)) return true;
            BlockType t = getBlockType(world, pos.x, pos.y, pos.z);
            if (t == null) return true;
            String tid = t.getId();
            if (tid.contains("_Cracked") && targetMode.equals("ores")) return true;
            return !tid.equals(targetId) || blockBlacklist.contains(tid);
        });

        int neighborsLimit = Math.max(0, effectiveLimit - 1);
        if (blocksToBreak.size() > neighborsLimit) {
            blocksToBreak = blocksToBreak.subList(0, neighborsLimit);
        }

        boolean isCreative = player.getGameMode() == GameMode.Creative;
        String dropMode = cfg.getDropMode();
        double userMultiplier = cfg.getDurabilityMultiplier();
        Item toolItem = (tool != null) ? tool.getItem() : null;
        double lossPerHit = (toolItem != null && toolItem.getDurabilityLossOnHit() > 0) ? toolItem.getDurabilityLossOnHit() : 1.0;

        double totalDurabilityCost = 0;
        if (!isCreative && tool != null) {
            totalDurabilityCost += (calculateHitsToBreak(startBlockType, toolItem) * lossPerHit * userMultiplier) / (toolId.contains("Shovel") ? 20.0 : 4.0);
        }

        List<Vector3i> finalBlocks = new ArrayList<>();
        IS_VEIN_MINING.set(true);
        try {
            for (Vector3i pos : blocksToBreak) {
                BlockType type = getBlockType(world, pos.x, pos.y, pos.z);
                if (type == null) continue;
                double blockCost = 0;
                if (!isCreative && tool != null) {
                    blockCost = (calculateHitsToBreak(type, toolItem) * lossPerHit * userMultiplier) / (toolId.contains("Shovel") ? 20.0 : 4.0);
                    if (!tool.isUnbreakable() && (tool.getDurability() - (totalDurabilityCost + blockCost)) <= 0) break;
                }
                totalDurabilityCost += blockCost;
                finalBlocks.add(pos);
                ACTIVE_VEINS.add(pos);
            }
        } finally { IS_VEIN_MINING.set(false); }

        if (finalBlocks.size() < blocksToBreak.size()) {
            Set<Vector3i> scheduled = new HashSet<>(finalBlocks);
            for (Vector3i p : blocksToBreak) {
                if (!scheduled.contains(p)) ACTIVE_VEINS.remove(p);
            }
        }

        boolean bundling = cfg.isBundleDrops() && !dropMode.equalsIgnoreCase("block") && !dropMode.equalsIgnoreCase("at_block");
        List<ItemStack> bundleAccumulator = new ArrayList<>();

        if (!isCreative) {
            if (!toolId.contains("Shears")) {
                List<ItemStack> drops = getRealDrops(world, startPos, startBlockType, toolId);
                if (!drops.isEmpty()) {
                    if (bundling) {
                        bundleAccumulator.addAll(drops);
                    } else {
                        spawnDropsAtPos(store, startPos, drops, new Random(), dropMode, startPos, pRef);
                    }
                }
            }
        }

        if (!isCreative && tool != null && !tool.isUnbreakable() && totalDurabilityCost > 0
                && inv != null && inv.getActiveSlot() != InventoryComponent.INACTIVE_SLOT_INDEX) {
            ItemUtils.updateItemStackDurability(pRef, tool, inv.getInventory(), inv.getActiveSlot(),
                    -Math.min(totalDurabilityCost, tool.getDurability()), store);
        }

        Random rand = new Random();
        PlayerRef playerRefComp = store.getComponent(pRef, PlayerRef.getComponentType());

        if (cfg.isInstantBreak()) {
            IS_VEIN_MINING.set(true);
            try {
                for (Vector3i pos : finalBlocks) {
                    if (pos.equals(startPos)) continue;
                    List<ItemStack> drops = breakBlockAndGetDrops(world, chunkGrid, pos, isCreative, dropMode, store, pRef, tool, toolId);
                    if (bundling) {
                        bundleAccumulator.addAll(drops);
                    } else {
                        spawnDropsAtPos(store, pos, drops, rand, dropMode, startPos, pRef);
                    }
                    ACTIVE_VEINS.remove(pos);
                }
            } finally { IS_VEIN_MINING.set(false); }

            if (bundling && !bundleAccumulator.isEmpty()) {
                List<ItemStack> merged = mergeDrops(bundleAccumulator);
                spawnDropsAtPos(store, startPos, merged, rand, dropMode, startPos, pRef);
            }

            if (playerRefComp != null) playSound(playerRefComp, "SFX_Pickaxe_T2_Impact_Nice", 7.0f, 0.7f);
        } else {
            if (playerRefComp != null) playSound(playerRefComp, "SFX_Pickaxe_T2_Impact_Nice", 7.0f, 0.7f);
            scheduleSpreadingBreak(playerRefComp, pRef, world, chunkGrid, store, finalBlocks, 0, dropMode, rand, isCreative, tool, toolId, startPos, bundling, bundleAccumulator);
        }
    }

    private List<ItemStack> breakBlockAndGetDrops(World world, ChunkGrid chunkGrid, Vector3i pos, boolean isCreative, String dropMode, Store<EntityStore> store, Ref<EntityStore> entityRef, ItemStack tool, String toolId) {
        List<ItemStack> drops = new ArrayList<>();
        BlockType type = getBlockType(world, pos.x, pos.y, pos.z);
        if (type == null) return drops;

        BreakBlockEvent breakEvent = new BreakBlockEvent(chunkGrid, tool, pos, type);
        store.invoke(entityRef, breakEvent);

        if (!isCreative) {
            drops.addAll(getRealDrops(world, pos, type, toolId));
        }
        setBlock(chunkGrid, pos.x, pos.y, pos.z, "Empty", PERFORM_BLOCK_UPDATE);
        return drops;
    }

    private void scheduleSpreadingBreak(PlayerRef playerRef, Ref<EntityStore> entityRef, World world, ChunkGrid chunkGrid, Store<EntityStore> store, List<Vector3i> blocks, int index, String dropMode, Random rand, boolean isCreative, ItemStack tool, String toolId, Vector3i sourcePos, boolean bundling, List<ItemStack> accumulator) {
        if (index >= blocks.size()) {
            if (bundling && accumulator != null && !accumulator.isEmpty()) {
                List<ItemStack> merged = mergeDrops(accumulator);
                spawnDropsAtPos(store, sourcePos, merged, rand, dropMode, sourcePos, entityRef);
            }
            return;
        }
        int batchSize = 3 + rand.nextInt(3);
        int end = Math.min(index + batchSize, blocks.size());
        for (int i = index; i < end; i++) {
            Vector3i pos = blocks.get(i);
            if (pos.equals(sourcePos)) continue;

            if (rand.nextFloat() < 0.20f && playerRef != null) {
                playSound(playerRef, "SFX_Stone_Break", 0.5f, 0.8f + rand.nextFloat() * 0.4f);
            }
            IS_VEIN_MINING.set(true);
            try {
                List<ItemStack> drops = breakBlockAndGetDrops(world, chunkGrid, pos, isCreative, dropMode, store, entityRef, tool, toolId);
                if (bundling && accumulator != null) {
                    accumulator.addAll(drops);
                } else {
                    spawnDropsAtPos(store, pos, drops, rand, dropMode, sourcePos, entityRef);
                }
            } finally {
                IS_VEIN_MINING.set(false);
            }
            ACTIVE_VEINS.remove(pos);
        }
        CompletableFuture.delayedExecutor(4L + rand.nextInt(5), TimeUnit.MILLISECONDS, world).execute(() -> scheduleSpreadingBreak(playerRef, entityRef, world, chunkGrid, store, blocks, end, dropMode, rand, isCreative, tool, toolId, sourcePos, bundling, accumulator));
    }

    private List<ItemStack> mergeDrops(List<ItemStack> drops) {
        List<ItemStack> merged = new ArrayList<>();
        for (ItemStack drop : drops) {
            if (drop == null || drop.isEmpty()) continue;
            boolean added = false;
            for (int i = 0; i < merged.size(); i++) {
                ItemStack existing = merged.get(i);
                if (existing.isStackableWith(drop)) {
                    merged.set(i, existing.withQuantity(existing.getQuantity() + drop.getQuantity()));
                    added = true;
                    break;
                }
            }
            if (!added) {
                merged.add(drop);
            }
        }
        return merged;
    }

    @SuppressWarnings("unchecked")
    private List<ItemStack> getRealDrops(World world, Vector3i pos, BlockType type, String toolId) {
        List<ItemStack> res = new ArrayList<>();
        if (type == null || "Empty".equals(type.getId())) return res;

        if (toolId != null && toolId.contains("Shears")) {
            String id = (type.getItem() != null) ? type.getItem().getId() : type.getId();
            if (isValidId(id)) { res.add(new ItemStack(id, 1)); return res; }
        }
        BlockGathering g = type.getGathering(); if (g == null) return res;
        if (g.shouldUseDefaultDropWhenPlaced() && isDecoBlock(world, pos)) {
            String id = (type.getItem() != null) ? type.getItem().getId() : type.getId();
            if (isValidId(id)) res.add(new ItemStack(id, 1)); return res;
        }
        String dlid = null; String iid = null; int qty = 1;
        if (g.getBreaking() != null) { dlid = g.getBreaking().getDropListId(); iid = g.getBreaking().getItemId(); qty = g.getBreaking().getQuantity(); }
        else if (g.getSoft() != null) { dlid = g.getSoft().getDropListId(); iid = g.getSoft().getItemId(); }
        else if (g.getHarvest() != null) { dlid = g.getHarvest().getDropListId(); iid = g.getHarvest().getItemId(); }
        if (dlid != null || iid != null) {
            if (dlid != null && GET_DROPS_METHOD != null && ITEM_MODULE_INSTANCE != null) try {
                for (int i = 0; i < qty; i++) {
                    List<ItemStack> d = (List<ItemStack>) GET_DROPS_METHOD.invoke(ITEM_MODULE_INSTANCE, dlid);
                    if (d != null) {
                        for (ItemStack s : d) {
                            if (s != null && isValidId(s.getItemId())) res.add(s);
                        }
                    }
                }
            } catch (Exception ignored) {}
            if (isValidId(iid)) res.add(new ItemStack(iid, qty)); return res;
        }
        String fid = (type.getItem() != null) ? type.getItem().getId() : type.getId();
        if (isValidId(fid)) res.add(new ItemStack(fid, 1)); return res;
    }

    private boolean isValidId(String id) { return id != null && !id.trim().isEmpty() && !id.equalsIgnoreCase("Empty"); }
    private boolean isDecoBlock(World world, Vector3i pos) {
        try {
            ChunkStore cs = world.getChunkStore(); Ref<ChunkStore> ref = cs.getChunkSectionReferenceAtBlock(pos.x, pos.y, pos.z);
            if (ref != null && ref.isValid()) {
                BlockPhysics bp = cs.getStore().getComponent(ref, BlockPhysics.getComponentType());
                return bp != null && bp.isDeco(pos.x, pos.y, pos.z);
            }
        } catch (Exception ignored) {} return false;
    }

    private void spawnDropsAtPos(Store<EntityStore> store, Vector3i blockPos, List<ItemStack> drops, Random rand, String dropMode, Vector3i sourcePos, Ref<EntityStore> playerRef) {
        Vector3d base;
        String mode = dropMode.toLowerCase().trim();

        if (mode.equals("at_player") || mode.equals("player")) {
            TransformComponent t = store.getComponent(playerRef, TransformComponent.getComponentType());
            if (t != null) {
                base = new Vector3d(t.getPosition()).add(0, 0.2, 0);
            } else {
                base = new Vector3d(sourcePos.x + 0.5, sourcePos.y + 0.5, sourcePos.z + 0.5);
            }
        } else if (mode.equals("at_break") || mode.equals("break")) {
            base = new Vector3d(sourcePos.x + 0.5, sourcePos.y + 0.5, sourcePos.z + 0.5);
        } else {
            base = new Vector3d(blockPos.x + 0.5, blockPos.y + 0.5, blockPos.z + 0.5);
        }

        for (ItemStack stack : drops) spawnStack(store, base, stack, rand);
    }

    private void spawnStack(Store<EntityStore> store, Vector3d base, ItemStack stack, Random rand) {
        if (stack == null || !isValidId(stack.getItemId())) return;
        Vector3d pos = base.add(new Vector3d((rand.nextDouble() - 0.5) * 0.5, (rand.nextDouble() - 0.5) * 0.5, (rand.nextDouble() - 0.5) * 0.5));
        Holder<EntityStore> item = ItemComponent.generateItemDrop(store, stack, pos, new Rotation3f(0, 0, 0), 0, 0.15f, 0);
        if (item != null) store.addEntity(item, AddReason.SPAWN);
    }

    private void playSound(PlayerRef ref, String sound, float vol, float pitch) {
        if (!config.get().isMasterSoundEnabled()) return;
        try { SoundUtil.playSoundEvent2dToPlayer(ref, SoundEvent.getAssetMap().getIndex(sound), SoundCategory.SFX, vol, pitch); } catch (Exception ignored) {}
    }

    private double calculateHitsToBreak(BlockType type, Item tool) {
        if (tool == null) return 5.0; BlockGathering g = type.getGathering(); if (g == null || g.getBreaking() == null) return 1.0;
        BlockBreakingDropType b = g.getBreaking(); String req = (b.getGatherType() != null) ? b.getGatherType() : "pickaxe";
        int qual = (b.getQuality() > 0) ? b.getQuality() : 1; ItemTool tc = tool.getTool(); if (tc == null || tc.getSpecs() == null) return 5.0;
        for (ItemToolSpec s : tc.getSpecs()) { if (s.getGatherType().equalsIgnoreCase(req)) return (s.getPower() > 0) ? (double) qual / s.getPower() : 10.0; }
        return 10.0;
    }
}