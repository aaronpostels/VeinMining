package com.einent.veinmining.systems;

import com.einent.veinmining.config.VeinMiningConfig;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.EntityEventSystem;
import com.hypixel.hytale.protocol.MovementStates;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.movement.MovementStatesComponent;
import com.hypixel.hytale.server.core.event.events.ecs.BreakBlockEvent;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkGrid;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.Config;

import javax.annotation.Nonnull;

import org.joml.Vector3i;

import java.util.List;
import java.util.concurrent.CompletableFuture;

public class VeinMiningSystem extends EntityEventSystem<EntityStore, BreakBlockEvent> {

    private final Config<VeinMiningConfig> config;
    private final MiningManager miningManager;
    private static final int PERFORM_BLOCK_UPDATE = 256;

    public VeinMiningSystem(Config<VeinMiningConfig> config) {
        super(BreakBlockEvent.class);
        this.config = config;
        this.miningManager = new MiningManager(config);
    }

    @Override
    public void handle(int index, @Nonnull ArchetypeChunk<EntityStore> archetypeChunk, @Nonnull Store<EntityStore> store, @Nonnull CommandBuffer<EntityStore> commandBuffer, @Nonnull BreakBlockEvent event) {
        if (event.isCancelled()) return;
        if (MiningManager.IS_VEIN_MINING.get()) return;

        ChunkGrid chunkGrid = event.getChunkGrid();
        if (chunkGrid != null && (!chunkGrid.isMainChunkGrid() || chunkGrid.getAttachedEntityReference() != null)) return;

        Ref<EntityStore> ref = archetypeChunk.getReferenceTo(index);
        PlayerRef playerRef = store.getComponent(ref, PlayerRef.getComponentType());
        Player player = store.getComponent(ref, Player.getComponentType());
        if (playerRef == null) return;

        UUIDComponent uuidComp = store.getComponent(ref, UUIDComponent.getComponentType());
        if (uuidComp == null) return;

        VeinMiningConfig cfg = config.get();
        String uuid = uuidComp.getUuid().toString();
        boolean isAdmin = playerRef.hasPermission("veinmining.admin");
        if (!cfg.isModEnabled(uuid, isAdmin)) return;
        VeinMiningConfig.GroupSettings group = cfg.resolveGroup(player);

        String targetMode = cfg.getValidatedTargetMode(uuid, group, isAdmin);

        if ("off".equalsIgnoreCase(targetMode)) return;

        String activationMode = cfg.getPlayerActivation(uuid);
        boolean isActive;

        if ("always".equalsIgnoreCase(activationMode)) {
            isActive = true;
        } else {
            MovementStatesComponent moveComp = store.getComponent(ref, MovementStatesComponent.getComponentType());
            if (moveComp == null) return;
            MovementStates states = moveComp.getMovementStates();
            isActive = "crouching".equalsIgnoreCase(activationMode) ? states.crouching : states.walking;
        }

        if (!isActive) return;

        BlockType blockType = event.getBlockType();
        String blockId = blockType.getId();
        if (blockId.equals("Empty")) return;

        if ("ores".equalsIgnoreCase(targetMode)) {
            if (!blockId.contains("Ore_") || blockId.contains("_Cracked")) {
                return;
            }
        }

        if (cfg.getBlockBlacklist().contains(blockId)) return;
        List<String> blockWhitelist = cfg.getBlockWhitelist();
        if (!blockWhitelist.isEmpty() && !blockWhitelist.contains(blockId)) return;

        if (cfg.isRequireValidTool()) {
            ItemStack tool = InventoryComponent.getItemInHand(store, ref);
            if (tool == null || tool.isEmpty()) return;
            String toolId = tool.getItem().getId();
            boolean isValid = false;
            for (String allowedTool : cfg.getValidTools()) {
                if (toolId.contains(allowedTool)) { isValid = true; break; }
            }
            if (!isValid) return;
        }

        Vector3i targetPos = event.getTargetBlock();
        int effectiveLimit = cfg.getEffectiveLimit(uuid, group, isAdmin);

        if (player.getWorld() != null) {
            ChunkGrid targetGrid = (chunkGrid != null) ? chunkGrid : player.getWorld().getChunkStore();
            event.setCancelled(true);
            MiningManager.setBlock(targetGrid, targetPos.x, targetPos.y, targetPos.z, "Empty", PERFORM_BLOCK_UPDATE);

            CompletableFuture.runAsync(() -> {
                if (player.getWorld() == null) return;
                miningManager.performVeinMine(player, ref, targetPos, blockId, blockType, store, uuid, effectiveLimit, targetGrid);
            }, player.getWorld());
        }
    }

    @Override
    @Nonnull
    public Query<EntityStore> getQuery() {
        return Query.any();
    }
}