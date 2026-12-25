package com.moulberry.flashback.playback;

import com.mojang.authlib.GameProfile;
import com.mojang.datafixers.util.Either;
import com.moulberry.flashback.Flashback;
import com.moulberry.flashback.PacketHelper;
import com.moulberry.flashback.compat.sittingplus.SittingPlusCompat;
import com.moulberry.flashback.exception.UnsupportedPacketException;
import com.moulberry.flashback.ext.LevelChunkExt;
import com.moulberry.flashback.ext.ServerLevelExt;
import com.moulberry.flashback.ext.ThreadedLevelLightEngineExt;
import com.moulberry.flashback.packet.FlashbackRemoteExperience;
import com.moulberry.flashback.packet.FlashbackRemoteFoodData;
import com.moulberry.flashback.packet.FlashbackRemoteSelectHotbarSlot;
import com.moulberry.flashback.packet.FlashbackRemoteSetSlot;
import io.github.fabricators_of_create.porting_lib.core.PortingLib;
import io.github.fabricators_of_create.porting_lib.entity.IEntityAdditionalSpawnData;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.tags.TagKey;
import net.minecraft.tags.TagNetworkSerialization;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.decoration.Painting;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.saveddata.maps.MapIndex;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.world.level.storage.ServerLevelData;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public class ReplayGamePacketHandler implements ClientGamePacketListener {

    private final ReplayServer replayServer;
    private final Map<UUID, PlayerInfo> playerInfoMap = new HashMap<>();
    private Int2ObjectMap<Entity> pendingEntities = new Int2ObjectOpenHashMap<>();
    private ResourceKey<Level> currentDimension = null;
    public int localPlayerId = -1;

    public ReplayGamePacketHandler(ReplayServer replayServer) {
        this.replayServer = replayServer;
    }

    private long lastEmptyForwardWarnMillis = 0;
    private long emptyForwardCount = 0;
    private long missingBlockEntityDiagCount = 0;
    private int chunkApplyDiagCount = 0;
    private int showBlockChunkDiagCount = 0;
    private int showBlockPacketDiagCount = 0;

    private static boolean isShowBlockType(@Nullable BlockEntityType<?> type) {
        if (type == null) {
            return false;
        }
        ResourceLocation id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
        // Yuushya registers blocks and block entities under the "yuushya" namespace, not the mod id
        return id != null && id.getPath().contains("showblock");
    }

    private static final java.util.concurrent.atomic.AtomicInteger VIEWER_PACKET_LOGS = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [Diag] Logs the show block entities in a chunk packet that is about to be sent to the viewer.
     */
    public static void logViewerChunkPacket(Packet<?> packet, String context) {
        if (!(packet instanceof ClientboundLevelChunkWithLightPacket chunkPacket)) {
            return;
        }
        List<ClientboundLevelChunkPacketData.BlockEntityInfo> list = chunkPacket.getChunkData().blockEntitiesData;
        int count = 0;
        int withBlocks = 0;
        int emptyBlocks = 0;
        int nullTag = 0;
        int nullType = 0;
        BlockPos firstPos = null;
        CompoundTag firstState = null;
        for (ClientboundLevelChunkPacketData.BlockEntityInfo info : list) {
            if (info.type == null) {
                nullType++;
                continue;
            }
            if (isShowBlockType(info.type)) {
                count++;
                CompoundTag tag = info.tag;
                if (tag == null) {
                    nullTag++;
                } else {
                    ListTag blocks = tag.getList("Blocks", 10);
                    if (blocks.isEmpty()) {
                        emptyBlocks++;
                    } else {
                        withBlocks++;
                        if (firstState == null) {
                            firstState = blocks.getCompound(0).getCompound("BlockState");
                            firstPos = new BlockPos(chunkPacket.getX() * 16 + ((info.packedXZ >> 4) & 15), info.y,
                                    chunkPacket.getZ() * 16 + (info.packedXZ & 15));
                        }
                    }
                }
            }
        }
        if ((count > 0 || nullType > 0) && VIEWER_PACKET_LOGS.incrementAndGet() <= 60) {
            Flashback.LOGGER.info("[Diag] {} ({},{}): SENT PACKET showblock BEs={} withBlocks={} empty={} nullTag={} nullType={} firstPos={} firstState={}",
                    context, chunkPacket.getX(), chunkPacket.getZ(), count, withBlocks, emptyBlocks, nullTag, nullType, firstPos, firstState);
        }
    }

    private int remappedBlockEntityTypes = 0;

    /**
     * Cached chunk packets come from the recorded server, whose block entity type registry order may
     * differ from the local registry order. Vanilla skips loading the block entity tag when the
     * type id does not match the block entity created from the block state. Remap each entry to the
     * local type (taken from the block state) and load its tag, so the forwarded packet and the
     * chunk's block entities carry the correct data.
     */
    private void remapBlockEntityTypes(LevelChunk chunk, ClientboundLevelChunkPacketData chunkData) {
        ChunkPos chunkPos = chunk.getPos();
        for (ClientboundLevelChunkPacketData.BlockEntityInfo info : chunkData.blockEntitiesData) {
            int localX = (info.packedXZ >> 4) & 15;
            int localZ = info.packedXZ & 15;
            BlockPos pos = new BlockPos(chunkPos.getMinBlockX() + localX, info.y, chunkPos.getMinBlockZ() + localZ);
            BlockEntity blockEntity = chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.IMMEDIATE);
            if (blockEntity == null) {
                continue;
            }
            BlockEntityType<?> localType = blockEntity.getType();
            if (localType != info.type) {
                BlockEntityType<?> oldType = info.type;
                info.type = localType;
                this.remappedBlockEntityTypes++;
                if (this.remappedBlockEntityTypes <= 10) {
                    Flashback.LOGGER.info("[Diag] Remapped block entity type at {} in chunk ({}, {}) from {} to {}",
                            pos, chunkPos.x, chunkPos.z, oldType, localType);
                }
                if (info.tag != null) {
                    try {
                        blockEntity.load(info.tag);
                    } catch (Exception e) {
                        Flashback.LOGGER.warn("[Diag] Failed to load remapped block entity tag at {}", pos, e);
                    }
                }
            }
        }
    }

    /**
     * [Diag] Reports the show block entities and their "Blocks" data inside a chunk packet
     * that is about to be sent to the replay viewer.
     */
    public void logPacketShowBlocks(ClientboundLevelChunkWithLightPacket packet, String context) {
        List<ClientboundLevelChunkPacketData.BlockEntityInfo> list = packet.getChunkData().blockEntitiesData;
        int count = 0;
        int withBlocks = 0;
        int emptyBlocks = 0;
        int nullTag = 0;
        int firstBlocks = -1;
        BlockPos firstPos = null;
        for (ClientboundLevelChunkPacketData.BlockEntityInfo info : list) {
            if (isShowBlockType(info.type)) {
                count++;
                CompoundTag tag = info.tag;
                if (tag == null) {
                    nullTag++;
                } else {
                    ListTag blocks = tag.getList("Blocks", 10);
                    if (blocks.isEmpty()) {
                        emptyBlocks++;
                    } else {
                        withBlocks++;
                    }
                    if (firstBlocks < 0) {
                        firstBlocks = blocks.size();
                        int lx = (info.packedXZ >> 4) & 15;
                        int lz = info.packedXZ & 15;
                        firstPos = new BlockPos(packet.getX() * 16 + lx, info.y, packet.getZ() * 16 + lz);
                    }
                }
            }
        }
        if (count > 0 && this.showBlockPacketDiagCount < 60) {
            this.showBlockPacketDiagCount++;
            Flashback.LOGGER.info("[Diag] {} ({},{}): packet showblock BEs={} withBlocks={} emptyBlocks={} nullTag={} first={} firstBlocks={}",
                    context, packet.getX(), packet.getZ(), count, withBlocks, emptyBlocks, nullTag, firstPos, firstBlocks);
        }
    }

    private void forward(Packet<?> packet) {
        var viewers = this.replayServer.getReplayViewers();
        if (viewers.isEmpty()) {
            this.emptyForwardCount++;
            long now = System.currentTimeMillis();
            if (now - this.lastEmptyForwardWarnMillis > 3000) {
                this.lastEmptyForwardWarnMillis = now;
                Flashback.LOGGER.warn("[Diag] forward({}) with ZERO replay viewers ({} packets dropped for viewers so far)",
                        packet.getClass().getSimpleName(), this.emptyForwardCount);
            }
        }
        for (ServerPlayer replayViewer : viewers) {
            replayViewer.connection.send(packet);
        }
    }

    /**
     * [Diag] Temporary instrumentation for invisible show blocks in replays.
     * Verifies that every block state requiring a block entity actually has one after a
     * chunk is applied (or when re-sent to a viewer), and that Yuushya show block entities
     * carry their "Blocks" data. If {@code packetTags} is provided, also reports whether the
     * first missing position was present in the incoming packet's block entity tag list.
     */
    public void logMissingBlockEntities(LevelChunk chunk, String context,
                                        @Nullable List<ClientboundLevelChunkPacketData.BlockEntityInfo> packetTags) {
        int hasBlockEntity = 0;
        int missing = 0;
        int showBlockCount = 0;
        int showBlockWithData = 0;
        int emptyShowBlockData = 0;
        CompoundTag showBlockFirstState = null;
        int showBlockFirstBlocks = -1;
        String showBlockTypeKey = null;
        int firstX = 0, firstY = 0, firstZ = 0;
        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        ChunkPos chunkPos = chunk.getPos();
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                for (int y = chunk.getMinBuildHeight(); y < chunk.getMaxBuildHeight(); y++) {
                    mutablePos.set(chunkPos.getMinBlockX() + x, y, chunkPos.getMinBlockZ() + z);
                    BlockState state = chunk.getBlockState(mutablePos);
                    if (state.hasBlockEntity()) {
                        hasBlockEntity++;
                        BlockEntity blockEntity = chunk.getBlockEntity(mutablePos);
                        if (blockEntity == null) {
                            if (missing == 0) {
                                firstX = mutablePos.getX();
                                firstY = mutablePos.getY();
                                firstZ = mutablePos.getZ();
                            }
                            missing++;
                        } else if (isShowBlockType(blockEntity.getType()) || blockEntity.getClass().getName().contains("ShowBlock")) {
                            showBlockCount++;
                            if (showBlockTypeKey == null) {
                                BlockEntityType<?> beType = blockEntity.getType();
                                showBlockTypeKey = beType + "/" + BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(beType);
                            }
                            CompoundTag updateTag = blockEntity.getUpdateTag();
                            ListTag blocks = updateTag.getList("Blocks", 10);
                            if (blocks.isEmpty()) {
                                emptyShowBlockData++;
                                if (emptyShowBlockData <= 10) {
                                    Flashback.LOGGER.warn("[Diag] {} ({},{}): show block entity at {} has EMPTY 'Blocks' data (tag keys={}, class={})",
                                            context, chunkPos.x, chunkPos.z, mutablePos.immutable(), updateTag.getAllKeys(),
                                            blockEntity.getClass().getName());
                                }
                            } else {
                                showBlockWithData++;
                                if (showBlockFirstState == null) {
                                    showBlockFirstBlocks = blocks.size();
                                    showBlockFirstState = blocks.getCompound(0).getCompound("BlockState");
                                }
                            }
                        }
                    }
                }
            }
        }
        if (missing > 0) {
            this.missingBlockEntityDiagCount++;
            long occurrence = this.missingBlockEntityDiagCount;
            if (occurrence <= 20 || occurrence % 100 == 0) {
                String inPacketList = "n/a";
                int packetTagCount = -1;
                if (packetTags != null) {
                    packetTagCount = packetTags.size();
                    int packedXZ = ((firstZ & 15) << 4) | (firstX & 15);
                    boolean found = false;
                    for (ClientboundLevelChunkPacketData.BlockEntityInfo info : packetTags) {
                        if (info.packedXZ == packedXZ && info.y == firstY) {
                            found = true;
                            break;
                        }
                    }
                    inPacketList = String.valueOf(found);
                }
                Flashback.LOGGER.warn("[Diag] {} ({},{}): {}/{} block-entity states have NO block entity; first missing at {} " +
                                "(packet BE tags={}, first-missing-in-packet-list={}, occurrence {})",
                        context, chunkPos.x, chunkPos.z, missing, hasBlockEntity,
                        new BlockPos(firstX, firstY, firstZ), packetTagCount, inPacketList, occurrence);
            }
        }
        if (packetTags != null && this.chunkApplyDiagCount < 5) {
            this.chunkApplyDiagCount++;
            Flashback.LOGGER.info("[Diag] {} ({},{}): baseline - packet BE tags={}, block-entity states={}, missing={}",
                    context, chunkPos.x, chunkPos.z, packetTags.size(), hasBlockEntity, missing);
        }
        if (showBlockCount > 0 && this.showBlockChunkDiagCount < 60) {
            this.showBlockChunkDiagCount++;
            Flashback.LOGGER.info("[Diag] {} ({},{}): SERVER CHUNK showblock BEs={} withBlocks={} emptyBlocks={} type={} firstBlocks={} firstState={}",
                    context, chunkPos.x, chunkPos.z, showBlockCount, showBlockWithData, emptyShowBlockData,
                    showBlockTypeKey, showBlockFirstBlocks, showBlockFirstState);
        }
    }

    public void logMissingBlockEntities(LevelChunk chunk, String context) {
        this.logMissingBlockEntities(chunk, context, null);
    }

    private void forward(Entity entity, Packet<?> packet) {
        if (entity == null) {
            return;
        }

        ServerChunkCache serverChunkCache = this.level().getChunkSource();
        serverChunkCache.broadcast(entity, packet);
    }

    private void setBlockState(ServerLevel level, BlockPos blockPos, BlockState blockState) {
        LevelChunk levelChunk = level.getChunkAt(blockPos);
        ((LevelChunkExt)levelChunk).flashback$setBlockStateWithoutUpdates(blockPos, blockState);
    }

    public void flushPendingEntities() {
        ServerLevel level = this.level();
        boolean canSpawnLightningBolt = switch (this.replayServer.getEditorState().replayVisuals.overrideWeatherMode) {
            case NONE, THUNDERING -> true;
            case CLEAR, OVERCAST, RAINING, SNOWING -> false;
        };
        for (Entity pendingEntity : this.pendingEntities.values()) {
            if (pendingEntity instanceof LightningBolt && !canSpawnLightningBolt) {
                continue;
            }

            Entity existingEntity = level.getEntity(pendingEntity.getId());
            if (existingEntity != null) {
                if (existingEntity instanceof ServerPlayer existingPlayer) {
                    existingPlayer.connection.disconnect(Component.empty());
                } else if (existingEntity.getType().equals(pendingEntity.getType())) {
                    existingEntity.restoreFrom(pendingEntity);
                    existingEntity.setPos(pendingEntity.getX(), pendingEntity.getY(), pendingEntity.getZ());
                    existingEntity.setXRot(pendingEntity.getXRot());
                    existingEntity.setYRot(pendingEntity.getYRot());
                    existingEntity.setYHeadRot(pendingEntity.getYHeadRot());
                    existingEntity.setDeltaMovement(pendingEntity.getDeltaMovement());
                    existingEntity.hasImpulse = pendingEntity.hasImpulse;
                    if (pendingEntity instanceof LivingEntity pendingLiving) {
                        existingEntity.setYBodyRot(pendingLiving.yBodyRot);
                    }
                    for (SynchedEntityData.DataItem<?> dataItem : pendingEntity.getEntityData().itemsById.values()) {
                        existingEntity.getEntityData().set((EntityDataAccessor) dataItem.getAccessor(), dataItem.getValue());
                    }
                    continue;
                } else {
                    existingEntity.discard();
                }
            }

            ((ServerLevelExt) level).flashback$setCanSpawnEntities(true);
            try {
                level.addFreshEntity(pendingEntity);
                ChunkPos chunkPos = new ChunkPos(pendingEntity.blockPosition());
                level.getChunkSource().addRegionTicket(ReplayServer.ENTITY_LOAD_TICKET, chunkPos, 3, chunkPos);
            } catch (Exception e) {
                Flashback.LOGGER.error("Unable to spawn entity", e);
            }
            ((ServerLevelExt) level).flashback$setCanSpawnEntities(false);
        }
        this.pendingEntities.clear();
    }

    private Entity getEntityOrPending(int entityId) {
        if (this.pendingEntities.containsKey(entityId)) {
            return this.pendingEntities.get(entityId);
        }
        this.flushPendingEntities();
        return this.level().getEntity(entityId);
    }

    public ServerLevel level() {
        return this.replayServer.getLevel(this.currentDimension);
    }

    @Override
    public void handleAddEntity(ClientboundAddEntityPacket clientboundAddEntityPacket) {
        if (Entity.ENTITY_COUNTER.get() <= clientboundAddEntityPacket.getId()) {
            Entity.ENTITY_COUNTER.set(clientboundAddEntityPacket.getId() + 1000);
        }

        if (clientboundAddEntityPacket.id >= ReplayServer.REPLAY_VIEWER_IDS_START && clientboundAddEntityPacket.id <= ReplayServer.REPLAY_VIEWER_IDS_START+128) {
            clientboundAddEntityPacket.id += 128;
        }

        Entity entity = this.createEntityFromPacket(clientboundAddEntityPacket);
        if (entity != null) {
            if (entity instanceof Painting) {
                Direction direction = Direction.from3DDataValue(clientboundAddEntityPacket.getData());
                if (!direction.getAxis().isHorizontal()) {
                    clientboundAddEntityPacket.data = Direction.NORTH.get3DDataValue();
                }
            }
            entity.recreateFromPacket(clientboundAddEntityPacket);
            this.pendingEntities.put(clientboundAddEntityPacket.getId(), entity);
        }
    }

    private ServerPlayer spawnPlayer(ClientboundAddEntityPacket addEntityPacket, GameProfile gameProfile, GameType gameType) {
        this.flushPendingEntities();
        gameProfile.getProperties().removeAll("IsReplayViewer");

        ServerPlayer serverPlayer = new FakePlayer(this.replayServer, this.level(), gameProfile) {
            @Override
            public boolean isSpectator() {
                return false;
            }

            @Override
            public boolean isCreative() {
                return true;
            }
        };

        ServerPlayer existingPlayer = this.replayServer.getPlayerList().getPlayer(serverPlayer.getUUID());
        if (existingPlayer != null) {
            existingPlayer.connection.disconnect(Component.empty());
        }

        Entity existingEntity = this.level().getEntity(serverPlayer.getId());
        if (existingEntity != null) {
            if (existingEntity instanceof ServerPlayer existingPlayer2) {
                existingPlayer2.connection.disconnect(Component.empty());
            } else {
                existingEntity.discard();
            }
        }

        for (ReplayPlayer replayViewer : this.replayServer.getReplayViewers()) {
            if (Objects.equals(replayViewer.lastFirstPersonDataUUID, addEntityPacket.getUUID())) {
                replayViewer.lastFirstPersonDataUUID = null;
            }
        }

        Connection connection = new Connection(PacketFlow.SERVERBOUND) {
            @Override
            public void send(Packet<?> packet, @Nullable PacketSendListener packetSendListener) {}
        };
        EmbeddedChannel embeddedChannel = new EmbeddedChannel(connection);
        serverPlayer.recreateFromPacket(addEntityPacket);
        try {
            this.replayServer.getPlayerList().placeNewPlayer(connection, serverPlayer);
            Flashback.LOGGER.info("[Diag] Replay viewer spawned at {}", serverPlayer.blockPosition());
        } catch (Exception e) {
            Flashback.LOGGER.error("Failed to spawn player", e);
            return null;
        }
        serverPlayer.setGameMode(gameType);

        if (serverPlayer.isRemoved()) {
            Flashback.LOGGER.error("ServerPlayer {} was removed while spawning. Incompatible mod?", serverPlayer.getUUID());
            return null;
        }

        return serverPlayer;
    }

    @Nullable
    private Entity createEntityFromPacket(ClientboundAddEntityPacket packet) {
        EntityType<?> entityType = packet.getType();
        if (entityType == EntityType.PLAYER) {
            PlayerInfo playerInfo = this.playerInfoMap.get(packet.getUUID());
            if (playerInfo == null) {
                return null;
            }

            this.spawnPlayer(packet, playerInfo.getProfile(), playerInfo.getGameMode());
            return null;
        } else {
            return entityType.create(this.level());
        }
    }

    @Override
    public void handleAddExperienceOrb(ClientboundAddExperienceOrbPacket clientboundAddExperienceOrbPacket) {
        double x = clientboundAddExperienceOrbPacket.getX();
        double y = clientboundAddExperienceOrbPacket.getY();
        double z = clientboundAddExperienceOrbPacket.getZ();
        ExperienceOrb entity = new ExperienceOrb(this.level(), x, y, z, clientboundAddExperienceOrbPacket.getValue());
        entity.syncPacketPositionCodec(x, y, z);
        entity.setYRot(0.0f);
        entity.setXRot(0.0f);
        entity.setId(clientboundAddExperienceOrbPacket.getId());
        entity.setDeltaMovement(Vec3.ZERO);

        Entity existingEntity = this.level().getEntity(clientboundAddExperienceOrbPacket.getId());
        if (existingEntity instanceof ExperienceOrb) {
            existingEntity.restoreFrom(entity);
            return;
        } else if (existingEntity instanceof ServerPlayer serverPlayer) {
            serverPlayer.connection.disconnect(Component.empty());
        } else if (existingEntity != null) {
            existingEntity.discard();
        }

        ServerLevel level = this.level();
        ((ServerLevelExt) level).flashback$setCanSpawnEntities(true);
        level.addFreshEntity(entity);
        ((ServerLevelExt) level).flashback$setCanSpawnEntities(false);
    }

    @Override
    public void handleAddObjective(ClientboundSetObjectivePacket clientboundSetObjectivePacket) {
        forward(clientboundSetObjectivePacket);
    }

    @Override
    public void handleAddPlayer(ClientboundAddPlayerPacket clientboundAddPlayerPacket) {
        throw new UnsupportedPacketException(clientboundAddPlayerPacket);
    }

    @Override
    public void handleAnimate(ClientboundAnimatePacket clientboundAnimatePacket) {
        Entity entity = this.level().getEntity(clientboundAnimatePacket.getId());
        forward(entity, clientboundAnimatePacket);
    }

    @Override
    public void handleHurtAnimation(ClientboundHurtAnimationPacket clientboundHurtAnimationPacket) {
        Entity entity = this.level().getEntity(clientboundHurtAnimationPacket.id());
        forward(entity, clientboundHurtAnimationPacket);
    }

    @Override
    public void handleAwardStats(ClientboundAwardStatsPacket clientboundAwardStatsPacket) {
        throw new UnsupportedPacketException(clientboundAwardStatsPacket);
    }

    @Override
    public void handleAddOrRemoveRecipes(ClientboundRecipePacket clientboundRecipePacket) {
        throw new UnsupportedPacketException(clientboundRecipePacket);
    }

    @Override
    public void handleBlockDestruction(ClientboundBlockDestructionPacket clientboundBlockDestructionPacket) {
        forward(clientboundBlockDestructionPacket);
    }

    @Override
    public void handleOpenSignEditor(ClientboundOpenSignEditorPacket clientboundOpenSignEditorPacket) {
        throw new UnsupportedPacketException(clientboundOpenSignEditorPacket);
    }

    @Override
    public void handleBlockEntityData(ClientboundBlockEntityDataPacket clientboundBlockEntityDataPacket) {
        BlockPos blockPos = clientboundBlockEntityDataPacket.getPos();
        BlockState rawState = this.level().getBlockState(blockPos);
        if (rawState.getBlock().getClass().getName().contains("ShowBlock")) {
            CompoundTag packetTag = clientboundBlockEntityDataPacket.getTag();
            ListTag packetBlocks = packetTag == null ? null : packetTag.getList("Blocks", 10);
            Flashback.LOGGER.info("[Diag] BE-DATA packet for showblock at {}: packetType={} tagKeys={} blocks={} firstState={}",
                    blockPos, clientboundBlockEntityDataPacket.getType(),
                    packetTag == null ? null : packetTag.getAllKeys(),
                    packetBlocks == null ? null : packetBlocks.size(),
                    packetBlocks != null && !packetBlocks.isEmpty()
                            ? packetBlocks.getCompound(0).getCompound("BlockState") : null);
        }
        var blockEntityOptional = this.level().getBlockEntity(blockPos, clientboundBlockEntityDataPacket.getType());
        if (blockEntityOptional.isEmpty()) {
            BlockEntity actualBlockEntity = this.level().getBlockEntity(blockPos);
            if (actualBlockEntity != null && actualBlockEntity.getType() != clientboundBlockEntityDataPacket.getType()) {
                clientboundBlockEntityDataPacket.type = actualBlockEntity.getType();
                blockEntityOptional = Optional.of(actualBlockEntity);
            }
        }
        if (blockEntityOptional.isEmpty()) {
            // Distinguish: thread guard (raw null while direct non-null) vs type mismatch (raw non-null) vs state issue
            LevelChunk serverChunk = this.level().hasChunkAt(blockPos) ? this.level().getChunkAt(blockPos) : null;
            BlockEntity directBe = serverChunk != null
                    ? serverChunk.getBlockEntity(blockPos, LevelChunk.EntityCreationType.IMMEDIATE) : null;
            BlockState state = this.level().getBlockState(blockPos);
            BlockEntity rawLevelBe = this.level().getBlockEntity(blockPos);
            Flashback.LOGGER.warn("[Diag] BE-data packet at {} in dimension {}: NO block entity (packet type={}); " +
                            "server-side load skipped, packet still forwarded. chunk loaded={}, block={}, " +
                            "state.hasBlockEntity={}, directChunkBe={} [direct null + hasBE => thread guard mismatch], " +
                            "rawLevelBe={} [raw non-null + empty Optional => type mismatch]",
                    blockPos, this.currentDimension, clientboundBlockEntityDataPacket.getType(),
                    serverChunk != null, state.getBlock(), state.hasBlockEntity(),
                    directBe, rawLevelBe);
        }
        blockEntityOptional.ifPresent(blockEntity -> {
            CompoundTag tag = clientboundBlockEntityDataPacket.getTag();
            if (tag != null) {
                blockEntity.load(tag);
            }

            blockEntity.setChanged();
            BlockState blockState = this.level().getBlockState(blockPos);
            Level level = blockEntity.getLevel();
            if (level != null) {
                level.sendBlockUpdated(blockPos, blockState, blockState, 3);
            }
        });
        forward(clientboundBlockEntityDataPacket);
    }

    @Override
    public void handleBlockEvent(ClientboundBlockEventPacket clientboundBlockEventPacket) {
        BlockPos pos = clientboundBlockEventPacket.getPos();
        this.replayServer.getPlayerList().broadcast(null, pos.getX(), pos.getY(), pos.getZ(),
            64.0, this.level().dimension(), clientboundBlockEventPacket);
    }

    @Override
    public void handleBlockUpdate(ClientboundBlockUpdatePacket clientboundBlockUpdatePacket) {
        this.setBlockState(this.level(), clientboundBlockUpdatePacket.getPos(),
            clientboundBlockUpdatePacket.getBlockState());
        forward(clientboundBlockUpdatePacket);
    }

    @Override
    public void handleSystemChat(ClientboundSystemChatPacket clientboundSystemChatPacket) {
        forward(clientboundSystemChatPacket);
    }

    @Override
    public void handlePlayerChat(ClientboundPlayerChatPacket clientboundPlayerChatPacket) {
        throw new UnsupportedPacketException(clientboundPlayerChatPacket);
    }

    @Override
    public void handleDisguisedChat(ClientboundDisguisedChatPacket clientboundDisguisedChatPacket) {
        forward(clientboundDisguisedChatPacket);
    }

    @Override
    public void handleDeleteChat(ClientboundDeleteChatPacket clientboundDeleteChatPacket) {
        throw new UnsupportedPacketException(clientboundDeleteChatPacket);
    }

    @Override
    public void handleChunkBlocksUpdate(ClientboundSectionBlocksUpdatePacket clientboundSectionBlocksUpdatePacket) {
        ServerLevel level = this.level();
        clientboundSectionBlocksUpdatePacket.runUpdates((blockPos, blockState) -> {
            this.setBlockState(level, blockPos, blockState);
        });
        forward(clientboundSectionBlocksUpdatePacket);
    }

    @Override
    public void handlePlayerInfoUpdate(ClientboundPlayerInfoUpdatePacket clientboundPlayerInfoUpdatePacket) {
        for (ClientboundPlayerInfoUpdatePacket.Entry entry : clientboundPlayerInfoUpdatePacket.newEntries()) {
            GameProfile profile = Objects.requireNonNull(entry.profile());
            // Fill skin texture properties from Mojang so the client can render player skins
            if (!profile.getProperties().containsKey("textures")) {
                try {
                    Minecraft.getInstance().getMinecraftSessionService().fillProfileProperties(profile, true);
                } catch (Exception ignored) {
                }
            }
            PlayerInfo playerInfo = new PlayerInfo(profile, false);
            this.playerInfoMap.putIfAbsent(entry.profileId(), playerInfo);
        }
        forward(clientboundPlayerInfoUpdatePacket);
    }

    @Override
    public void handleMapItemData(ClientboundMapItemDataPacket clientboundMapItemDataPacket) {
        forward(clientboundMapItemDataPacket);

        ServerLevel level = this.level();
        if (level == null) {
            return;
        }

        MapItemSavedData mapItemSavedData = level.getMapData(MapItem.makeKey(clientboundMapItemDataPacket.getMapId()));
        if (mapItemSavedData == null) {
            mapItemSavedData = MapItemSavedData.createForClient(clientboundMapItemDataPacket.getScale(), clientboundMapItemDataPacket.isLocked(), level.dimension());
            level.setMapData(MapItem.makeKey(clientboundMapItemDataPacket.getMapId()), mapItemSavedData);
        }
        clientboundMapItemDataPacket.applyToMap(mapItemSavedData);
    }

    @Override
    public void handleContainerClose(ClientboundContainerClosePacket clientboundContainerClosePacket) {
        forward(clientboundContainerClosePacket);
    }

    @Override
    public void handleContainerContent(ClientboundContainerSetContentPacket clientboundContainerSetContentPacket) {
        forward(clientboundContainerSetContentPacket);
    }

    @Override
    public void handleHorseScreenOpen(ClientboundHorseScreenOpenPacket clientboundHorseScreenOpenPacket) {
        forward(clientboundHorseScreenOpenPacket);
    }

    @Override
    public void handleContainerSetData(ClientboundContainerSetDataPacket clientboundContainerSetDataPacket) {
        forward(clientboundContainerSetDataPacket);
    }

    @Override
    public void handleContainerSetSlot(ClientboundContainerSetSlotPacket clientboundContainerSetSlotPacket) {
        Entity entity = this.level().getEntity(this.localPlayerId);
        if (!(entity instanceof Player player)) {
            return;
        }

        if (clientboundContainerSetSlotPacket.getContainerId() == -2) {
            int slot = clientboundContainerSetSlotPacket.getSlot();
            ItemStack itemStack = clientboundContainerSetSlotPacket.getItem();
            player.getInventory().setItem(slot, itemStack);

            for (ReplayPlayer replayViewer : this.replayServer.getReplayViewers()) {
                if (Objects.equals(replayViewer.lastFirstPersonDataUUID, player.getUUID())) {
                    if (slot >= 0 && slot < replayViewer.lastFirstPersonHotbarItems.length) {
                        replayViewer.lastFirstPersonHotbarItems[slot] = itemStack.copy();
                    }
                    ServerPlayNetworking.send(replayViewer, new FlashbackRemoteSetSlot(player.getId(), slot, itemStack.copy()));
                }
            }
        }
    }

    @Override
    public void handleEntityEvent(ClientboundEntityEventPacket clientboundEntityEventPacket) {
        Entity entity = clientboundEntityEventPacket.getEntity(this.level());
        forward(entity, clientboundEntityEventPacket);
    }

    @Override
    public void handleEntityLinkPacket(ClientboundSetEntityLinkPacket clientboundSetEntityLinkPacket) {
        Entity source = this.level().getEntity(clientboundSetEntityLinkPacket.getSourceId());
        if (source instanceof Mob leashable) {
            if (clientboundSetEntityLinkPacket.getDestId() == 0) {
                leashable.setLeashedTo(null, true);
            } else {
                Entity dest = this.level().getEntity(clientboundSetEntityLinkPacket.getDestId());
                leashable.setLeashedTo(dest, true);
            }
        }
    }

    @Override
    public void handleSetEntityPassengersPacket(ClientboundSetPassengersPacket clientboundSetPassengersPacket) {
        Entity vehicle = this.level().getEntity(clientboundSetPassengersPacket.getVehicle());
        if (vehicle == null) {
            return;
        }
        vehicle.ejectPassengers();
        for (int passengerId : clientboundSetPassengersPacket.getPassengers()) {
            Entity passenger = this.level().getEntity(passengerId);
            if (passenger == null) {
                continue;
            }

            passenger.startRiding(vehicle, true);
        }
    }

    @Override
    public void handleExplosion(ClientboundExplodePacket e) {
        ClientboundExplodePacket withoutKnockback = new ClientboundExplodePacket(e.getX(), e.getY(), e.getZ(),
            e.getPower(), e.getToBlow(), null);
        forward(withoutKnockback);
    }

    @Override
    public void handleGameEvent(ClientboundGameEventPacket clientboundGameEventPacket) {
        ClientboundGameEventPacket.Type type = clientboundGameEventPacket.getEvent();
        ServerLevel level = this.level();
        float floatValue = clientboundGameEventPacket.getParam();
        if (type == ClientboundGameEventPacket.NO_RESPAWN_BLOCK_AVAILABLE) {
            return;
        } else if (type == ClientboundGameEventPacket.START_RAINING) {
            level.getLevelData().setRaining(true);
            level.setRainLevel(0.0f);
        } else if (type == ClientboundGameEventPacket.STOP_RAINING) {
            level.getLevelData().setRaining(false);
            level.setRainLevel(1.0f);
        } else if (type == ClientboundGameEventPacket.CHANGE_GAME_MODE) {
            return;
        } else if (type == ClientboundGameEventPacket.WIN_GAME) {
            return;
        } else if (type == ClientboundGameEventPacket.DEMO_EVENT) {
            return;
        } else if (type == ClientboundGameEventPacket.ARROW_HIT_PLAYER) {
            return;
        } else if (type == ClientboundGameEventPacket.RAIN_LEVEL_CHANGE) {
            level.setRainLevel(floatValue);
        } else if (type == ClientboundGameEventPacket.THUNDER_LEVEL_CHANGE) {
            level.setThunderLevel(floatValue);
        } else if (type == ClientboundGameEventPacket.PUFFER_FISH_STING) {
            return;
        } else if (type == ClientboundGameEventPacket.GUARDIAN_ELDER_EFFECT) {
            return;
        } else if (type == ClientboundGameEventPacket.IMMEDIATE_RESPAWN) {
            return;
        }

        forward(clientboundGameEventPacket);
    }

    @Override
    public void handleLevelChunkWithLight(ClientboundLevelChunkWithLightPacket levelChunkWithLightPacket) {
        int x = levelChunkWithLightPacket.getX();
        int z = levelChunkWithLightPacket.getZ();

        LevelLightEngine levelLightEngine = this.level().getChunkSource().getLightEngine();
        LevelChunk chunk = this.level().getChunk(x, z);

        var chunkData = levelChunkWithLightPacket.getChunkData();

        this.logPacketShowBlocks(levelChunkWithLightPacket, "chunk apply input");
        chunk.replaceWithPacketData(chunkData.getReadBuffer(), chunkData.getHeightmaps(), chunkData.getBlockEntitiesTagsConsumer(x, z));
        this.remapBlockEntityTypes(chunk, chunkData);
        this.logMissingBlockEntities(chunk, "chunk apply", chunkData.blockEntitiesData);

        var lightData = levelChunkWithLightPacket.getLightData();
        this.applyLightData(levelLightEngine, x, z, lightData);

        ChunkPos chunkPos = chunk.getPos();
        ((ServerLevelExt)this.level()).flashback$markChunkAsSendable(chunkPos.toLong());
        for (ReplayPlayer serverPlayer : this.replayServer.getReplayViewers()) {
            if (serverPlayer.trackingChunks.contains(chunkPos.toLong())) {
                serverPlayer.pendingChunks.add(chunkPos.toLong());
            }
        }

        chunk.setUnsaved(true);
        forward(levelChunkWithLightPacket);
    }

    private void applyLightData(LevelLightEngine levelLightEngine, int x, int z, ClientboundLightUpdatePacketData clientboundLightUpdatePacketData) {
        levelLightEngine.retainData(new ChunkPos(x, z), true);

        BitSet skyYMask = clientboundLightUpdatePacketData.getSkyYMask();
        BitSet emptySkyYMask = clientboundLightUpdatePacketData.getEmptySkyYMask();
        Iterator<byte[]> iterator = clientboundLightUpdatePacketData.getSkyUpdates().iterator();
        this.readSectionList(x, z, levelLightEngine, LightLayer.SKY, skyYMask, emptySkyYMask, iterator);

        BitSet blockYMask = clientboundLightUpdatePacketData.getBlockYMask();
        BitSet emptyBlockYMask = clientboundLightUpdatePacketData.getEmptyBlockYMask();
        Iterator<byte[]> iterator2 = clientboundLightUpdatePacketData.getBlockUpdates().iterator();
        this.readSectionList(x, z, levelLightEngine, LightLayer.BLOCK, blockYMask, emptyBlockYMask, iterator2);

        ((ThreadedLevelLightEngineExt)levelLightEngine).flashback$submitPost(x, z, () -> {
            // Initialize light
            LevelChunk chunkAccess = this.level().getChunk(x, z);
            // todo: do we need to do this if replaceWithPacketData already does it?
            chunkAccess.initializeLightSources();
            boolean isLightCorrect = chunkAccess.getStatus().isOrAfter(ChunkStatus.LIGHT) && chunkAccess.isLightCorrect();
            ((ThreadedLevelLightEngine)levelLightEngine).initializeLight(chunkAccess, isLightCorrect).thenRun(() -> {
                // Send light data
                LevelChunk chunkAccess2 = this.level().getChunk(x, z);
                chunkAccess2.setLightCorrect(true);

                ChunkPos chunkPos = new ChunkPos(x, z);
                var lightPacket = new ClientboundLightUpdatePacket(chunkPos, levelLightEngine, null, null);
                for (ReplayPlayer serverPlayer : this.replayServer.getReplayViewers()) {
                    if (serverPlayer.trackingChunks.contains(chunkPos.toLong())) {
                        serverPlayer.connection.send(lightPacket);
                    }
                }
            });
        });
    }

    private void readSectionList(int x, int z, LevelLightEngine levelLightEngine, LightLayer lightLayer, BitSet yMask, BitSet emptyYMask, Iterator<byte[]> iterator) {
        for(int index = 0; index < levelLightEngine.getLightSectionCount(); ++index) {
            int y = levelLightEngine.getMinLightSection() + index;
            boolean hasData = yMask.get(index);
            boolean isEmpty = emptyYMask.get(index);
            if (hasData || isEmpty) {
                levelLightEngine.queueSectionData(lightLayer, SectionPos.of(x, y, z), hasData ? new DataLayer(iterator.next().clone()) : new DataLayer());
            }
        }
    }

    @Override
    public void handleChunksBiomes(ClientboundChunksBiomesPacket clientboundChunksBiomesPacket) {
        List<ChunkAccess> chunks = new ArrayList<>(clientboundChunksBiomesPacket.chunkBiomeData().size());
        for (ClientboundChunksBiomesPacket.ChunkBiomeData chunkBiomeData : clientboundChunksBiomesPacket.chunkBiomeData()) {
            LevelChunk chunk = this.level().getChunk(chunkBiomeData.pos().x, chunkBiomeData.pos().z);
            chunk.replaceBiomes(chunkBiomeData.getReadBuffer());
            chunks.add(chunk);
        }
        this.level().getChunkSource().chunkMap.resendBiomesForChunks(chunks);
    }

    @Override
    public void handleForgetLevelChunk(ClientboundForgetLevelChunkPacket clientboundForgetLevelChunkPacket) {
        throw new UnsupportedPacketException(clientboundForgetLevelChunkPacket);
    }

    @Override
    public void handleLevelEvent(ClientboundLevelEventPacket clientboundLevelEventPacket) {
        if (clientboundLevelEventPacket.isGlobalEvent()) {
            this.replayServer.getPlayerList().broadcastAll(clientboundLevelEventPacket);
        } else {
            BlockPos blockPos = clientboundLevelEventPacket.getPos();
            ResourceKey<Level> dimension = this.level().dimension();
            this.replayServer.getPlayerList().broadcast(null, blockPos.getX(), blockPos.getY(), blockPos.getZ(), 64.0, dimension, clientboundLevelEventPacket);
        }
    }

    @Override
    public void handleLogin(ClientboundLoginPacket clientboundLoginPacket) {
        ServerPlayer localPlayer = null;
        boolean recreatePlayer = false;

        ServerLevel level = this.level();
        if (level != null && level.getEntity(this.localPlayerId) instanceof ServerPlayer serverPlayer) {
            localPlayer = serverPlayer;
            if (this.localPlayerId != clientboundLoginPacket.playerId()) {
                localPlayer.connection.disconnect(Component.empty());
                recreatePlayer = true;
            }
        }

        this.localPlayerId = clientboundLoginPacket.playerId();
        this.ensureWorldCreated(Either.left(clientboundLoginPacket), recreatePlayer ? null : localPlayer, true);

        // Update special world property
        if (this.replayServer.getWorldData() instanceof PrimaryLevelData primaryLevelData) {
            PrimaryLevelData.SpecialWorldProperty specialWorldProperty;
            if (clientboundLoginPacket.isFlat()) {
                specialWorldProperty = PrimaryLevelData.SpecialWorldProperty.FLAT;
            } else if (clientboundLoginPacket.isDebug()) {
                specialWorldProperty = PrimaryLevelData.SpecialWorldProperty.DEBUG;
            } else {
                specialWorldProperty = PrimaryLevelData.SpecialWorldProperty.NONE;
            }
            primaryLevelData.specialWorldProperty = specialWorldProperty;
        }

        if (recreatePlayer) {
            ClientboundAddEntityPacket addEntityPacket = (ClientboundAddEntityPacket) PacketHelper.createAddEntity(localPlayer);
            addEntityPacket.id = clientboundLoginPacket.playerId();
            this.spawnPlayer(addEntityPacket, localPlayer.getGameProfile(), localPlayer.gameMode.getGameModeForPlayer());
        }
    }

    public void handleCreateLocalPlayer(FriendlyByteBuf registryFriendlyByteBuf) {
        UUID uuid = registryFriendlyByteBuf.readUUID();
        ReplayPerspective.setLocalPlayer(uuid);
        double x = registryFriendlyByteBuf.readDouble();
        double y = registryFriendlyByteBuf.readDouble();
        double z = registryFriendlyByteBuf.readDouble();
        float xRot = registryFriendlyByteBuf.readFloat();
        float yRot = registryFriendlyByteBuf.readFloat();
        float yHeadRot = registryFriendlyByteBuf.readFloat();
        double vx = registryFriendlyByteBuf.readDouble();
        double vy = registryFriendlyByteBuf.readDouble();
        double vz = registryFriendlyByteBuf.readDouble();
        Vec3 velocity = new Vec3(vx, vy, vz);

        ClientboundAddEntityPacket addEntityPacket = new ClientboundAddEntityPacket(this.localPlayerId, uuid, x, y, z, xRot, yRot, EntityType.PLAYER, 0, velocity, yHeadRot);
        GameProfile gameProfile = registryFriendlyByteBuf.readGameProfile();
        GameType gameType = GameType.byId(registryFriendlyByteBuf.readVarInt());

        Entity existing = this.localPlayerId == -1 ? null : this.getEntityOrPending(this.localPlayerId);
        if (existing == null) {
            this.spawnPlayer(addEntityPacket, gameProfile, gameType);
        } else {
            existing.moveTo(x, y, z, yRot, xRot);
            existing.setDeltaMovement(velocity);
        }
    }

    private void ensureWorldCreated(Either<ClientboundLoginPacket, ClientboundRespawnPacket> commonPlayerSpawnInfo, Entity localPlayer, boolean forceReset) {
        ResourceKey<Level> dimension = commonPlayerSpawnInfo.map(ClientboundLoginPacket::dimension, ClientboundRespawnPacket::getDimension);

        if (forceReset) {
            this.replayServer.clearReplayTempFolder();
            if (this.currentDimension == dimension) {
                this.replayServer.clearLevel(this.level());
            }
        }

        ServerLevel oldLevel = this.replayServer.getLevel(dimension);

        // Force recreate level if the DimensionType has changed
        Holder.Reference<DimensionType> dim = this.replayServer.registryAccess().registryOrThrow(Registries.DIMENSION_TYPE).getHolder(commonPlayerSpawnInfo.map(ClientboundLoginPacket::dimensionType, ClientboundRespawnPacket::getDimensionType)).get();
        boolean forceRecreate = oldLevel != null && !oldLevel.dimensionType().equals(dim.value());

        if (oldLevel == null || forceRecreate) {
            ServerLevelData serverLevelData = this.replayServer.worldData.overworldData();
            if (dimension != Level.OVERWORLD) {
                serverLevelData = new DerivedLevelData(this.replayServer.worldData, serverLevelData);
            }
            Holder.Reference<Biome> plains = this.replayServer.registryAccess().registryOrThrow(Registries.BIOME).getHolder(Biomes.PLAINS).get();
            LevelStem levelStem = new LevelStem(dim, new EmptyLevelSource(plains));
            var progressListener = this.replayServer.progressListenerFactory.create(2);
            ServerLevel serverLevel = new ServerLevel(this.replayServer, this.replayServer.executor, this.replayServer.storageSource,
                serverLevelData, dimension, levelStem, progressListener,
                false, commonPlayerSpawnInfo.map(ClientboundLoginPacket::seed, ClientboundRespawnPacket::getSeed), List.of(), false, null);
            serverLevel.noSave = true;
            this.replayServer.levels.put(dimension, serverLevel);
            this.replayServer.getPlayerList().addWorldborderListener(serverLevel);

            if (oldLevel != null) {
                this.replayServer.closeLevel(oldLevel);
            }
        }

        ServerLevel newLevel = this.replayServer.getLevel(dimension);
        ((ServerLevelExt) newLevel).flashback$setCanSpawnEntities(false);
        ((ServerLevelExt) newLevel).flashback$setSeedHash(commonPlayerSpawnInfo.map(ClientboundLoginPacket::seed, ClientboundRespawnPacket::getSeed));
        this.replayServer.followLocalPlayerNextTickIfWrongDimension = true;

        if (newLevel != oldLevel) {
            // Move local player and replay viewer
            if (localPlayer != null) {
                localPlayer.teleportTo(newLevel, 0.0, 0.0, 0.0, Set.of(), 0.0f, 0.0f);
            }
            for (ReplayPlayer replayViewer : this.replayServer.getReplayViewers()) {
                replayViewer.teleportTo(newLevel, replayViewer.getX(), replayViewer.getY(), replayViewer.getZ(), Set.of(),
                    replayViewer.getYRot(), replayViewer.getXRot());
                replayViewer.followLocalPlayerNextTick = true;
            }
        }

        // Delete current dimension
        if (this.currentDimension != null && this.currentDimension != dimension) {
            if (this.currentDimension == Level.OVERWORLD) {
                this.replayServer.clearLevel(this.level());
            } else if (this.currentDimension != null) {
                ServerLevel level = this.replayServer.levels.remove(this.currentDimension);
                if (level != null) {
                    this.replayServer.closeLevel(level);
                }
            }
        }

        // Change to new dimension
        this.currentDimension = dimension;
        this.replayServer.spawnLevel = this.currentDimension;
    }

    @Override
    public void handleMoveEntity(ClientboundMoveEntityPacket clientboundMoveEntityPacket) {
        throw new UnsupportedPacketException(clientboundMoveEntityPacket);
//        Entity entity = clientboundMoveEntityPacket.getEntity(this.level());
//        if (entity == null) {
//            return;
//        }
//        if (entity.getId() == this.localPlayerId) {
//            return;
//        }
//
//        if (clientboundMoveEntityPacket.hasPosition()) {
//            VecDeltaCodec vecDeltaCodec = entity.getPositionCodec();
//            Vec3 position = vecDeltaCodec.decode(clientboundMoveEntityPacket.getXa(), clientboundMoveEntityPacket.getYa(), clientboundMoveEntityPacket.getZa());
//            vecDeltaCodec.setBase(position);
//            float yaw = clientboundMoveEntityPacket.hasRotation() ? (float)(clientboundMoveEntityPacket.getyRot() * 360) / 256.0f : entity.lerpTargetYRot();
//            float pitch = clientboundMoveEntityPacket.hasRotation() ? (float)(clientboundMoveEntityPacket.getxRot() * 360) / 256.0f : entity.lerpTargetXRot();
//            entity.moveTo(position.x(), position.y(), position.z(), yaw, pitch);
//        } else if (clientboundMoveEntityPacket.hasRotation()) {
//            float yaw = (float)(clientboundMoveEntityPacket.getyRot() * 360) / 256.0f;
//            float pitch = (float)(clientboundMoveEntityPacket.getxRot() * 360) / 256.0f;
//            entity.setYRot(yaw);
//            entity.setXRot(pitch);
//        }
//
//        entity.setOnGround(clientboundMoveEntityPacket.isOnGround());
    }

    @Override
    public void handleMovePlayer(ClientboundPlayerPositionPacket clientboundPlayerPositionPacket) {
        throw new UnsupportedPacketException(clientboundPlayerPositionPacket);

//        Entity entity = this.level().getEntity(this.localPlayerId);
//        if (entity == null) {
//            return;
//        }
//
//        Set<RelativeMovement> flags = clientboundPlayerPositionPacket.getRelativeArguments();
//
//        double x = entity.getX();
//        double y = entity.getY();
//        double z = entity.getZ();
//        float yaw = entity.getYRot();
//        float pitch = entity.getXRot();
//
//        if (flags.contains(RelativeMovement.X)) {
//            x += clientboundPlayerPositionPacket.getX();
//        } else {
//            x = clientboundPlayerPositionPacket.getX();
//        }
//        if (flags.contains(RelativeMovement.Y)) {
//            y += clientboundPlayerPositionPacket.getY();
//        } else {
//            y = clientboundPlayerPositionPacket.getY();
//        }
//        if (flags.contains(RelativeMovement.Z)) {
//            z += clientboundPlayerPositionPacket.getZ();
//        } else {
//            z = clientboundPlayerPositionPacket.getZ();
//        }
//        if (flags.contains(RelativeMovement.Y_ROT)) {
//            yaw += clientboundPlayerPositionPacket.getYRot();
//        } else {
//            yaw = clientboundPlayerPositionPacket.getYRot();
//        }
//        if (flags.contains(RelativeMovement.X_ROT)) {
//            pitch += clientboundPlayerPositionPacket.getXRot();
//        } else {
//            pitch = clientboundPlayerPositionPacket.getXRot();
//        }
//
//        entity.moveTo(x, y, z, Mth.wrapDegrees(yaw), Mth.wrapDegrees(pitch));
//        entity.setYHeadRot(entity.getYRot());
    }

    @Override
    public void handleParticleEvent(ClientboundLevelParticlesPacket clientboundLevelParticlesPacket) {
        for (ServerPlayer viewer : this.replayServer.getReplayViewers()) {
            boolean overrideLimiter = clientboundLevelParticlesPacket.isOverrideLimiter();
            double x = clientboundLevelParticlesPacket.getX();
            double y = clientboundLevelParticlesPacket.getY();
            double z = clientboundLevelParticlesPacket.getZ();
            this.level().sendParticles(viewer, overrideLimiter, x, y, z, clientboundLevelParticlesPacket);
        }
    }

    @Override
    public void handlePlayerAbilities(ClientboundPlayerAbilitiesPacket clientboundPlayerAbilitiesPacket) {
        throw new UnsupportedPacketException(clientboundPlayerAbilitiesPacket);
    }

    @Override
    public void handlePlayerInfoRemove(ClientboundPlayerInfoRemovePacket clientboundPlayerInfoRemovePacket) {
        for (UUID uuid : clientboundPlayerInfoRemovePacket.profileIds()) {
            this.playerInfoMap.remove(uuid);
        }
        forward(clientboundPlayerInfoRemovePacket);
    }

    @Override
    public void handleRemoveEntities(ClientboundRemoveEntitiesPacket clientboundRemoveEntitiesPacket) {
        clientboundRemoveEntitiesPacket.getEntityIds().forEach(i -> {
            Entity entity = this.level().getEntity(i);
            if (entity != null) {
                if (entity instanceof ServerPlayer serverPlayer) {
                    serverPlayer.connection.disconnect(Component.empty());
                } else {
                    entity.discard();
                }
            }
        });
    }

    @Override
    public void handleRemoveMobEffect(ClientboundRemoveMobEffectPacket clientboundRemoveMobEffectPacket) {
        Entity entity = clientboundRemoveMobEffectPacket.getEntity(this.level());
        if (entity instanceof LivingEntity livingEntity) {
            livingEntity.removeEffect(clientboundRemoveMobEffectPacket.getEffect());
        }
    }

    @Override
    public void handleRespawn(ClientboundRespawnPacket clientboundRespawnPacket) {
        Entity localPlayer = null;
        ServerLevel level = this.level();
        if (level != null) {
            localPlayer = level.getEntity(this.localPlayerId);
        }

        this.ensureWorldCreated(Either.right(clientboundRespawnPacket), localPlayer, false);

        if (localPlayer instanceof ServerPlayer oldServerPlayer) {
            ClientboundAddEntityPacket addEntityPacket = new ClientboundAddEntityPacket(oldServerPlayer.getId(), oldServerPlayer.getUUID(),
                oldServerPlayer.getX(), oldServerPlayer.getY(), oldServerPlayer.getZ(), oldServerPlayer.getXRot(), oldServerPlayer.getYRot(), EntityType.PLAYER,
                0, Vec3.ZERO, oldServerPlayer.getYHeadRot());

            ServerPlayer newServerPlayer = this.spawnPlayer(addEntityPacket, oldServerPlayer.getGameProfile(), oldServerPlayer.gameMode.getGameModeForPlayer());
            if (newServerPlayer == null) {
                return;
            }

            if (clientboundRespawnPacket.shouldKeep((byte)2)) {
                newServerPlayer.setShiftKeyDown(oldServerPlayer.isShiftKeyDown());
                newServerPlayer.setSprinting(oldServerPlayer.isSprinting());

                var oldEntityData = oldServerPlayer.getEntityData().getNonDefaultValues();
                if (oldEntityData != null) {
                    newServerPlayer.getEntityData().assignValues(oldEntityData);
                }
            }

            if (clientboundRespawnPacket.shouldKeep((byte)1)) {
                oldServerPlayer.getAttributes().attributes.values().forEach((attributeInstance) -> {
                    AttributeInstance attributeInstance2 = newServerPlayer.getAttributes().getInstance(attributeInstance.getAttribute());
                    attributeInstance2.replaceFrom(attributeInstance);
                });
            } else {
                newServerPlayer.getAttributes().assignValues(oldServerPlayer.getAttributes());
            }
        }
    }

    @Override
    public void handleRotateMob(ClientboundRotateHeadPacket clientboundRotateHeadPacket) {
        Entity entity = this.getEntityOrPending(clientboundRotateHeadPacket.entityId);
        if (entity == null || entity.getId() == this.localPlayerId) {
            return;
        }

        entity.setYHeadRot(clientboundRotateHeadPacket.getYHeadRot());
    }

    @Override
    public void handleSetCarriedItem(ClientboundSetCarriedItemPacket clientboundSetCarriedItemPacket) {
        if (!Inventory.isHotbarSlot(clientboundSetCarriedItemPacket.getSlot())) {
            return;
        }

        Entity entity = this.level().getEntity(this.localPlayerId);
        if (!(entity instanceof Player player)) {
            return;
        }

        Inventory inventory = player.getInventory();

        if (inventory.selected == clientboundSetCarriedItemPacket.getSlot()) {
            return;
        }

        inventory.selected = clientboundSetCarriedItemPacket.getSlot();

        for (ReplayPlayer replayViewer : this.replayServer.getReplayViewers()) {
            if (Objects.equals(replayViewer.lastFirstPersonDataUUID, player.getUUID())) {
                replayViewer.lastFirstPersonSelectedSlot = inventory.selected;
                ServerPlayNetworking.send(replayViewer, new FlashbackRemoteSelectHotbarSlot(player.getId(), inventory.selected));
            }
        }
    }

    @Override
    public void handleSetDisplayObjective(ClientboundSetDisplayObjectivePacket clientboundSetDisplayObjectivePacket) {
        forward(clientboundSetDisplayObjectivePacket);
    }

    @Override
    public void handleSetEntityData(ClientboundSetEntityDataPacket clientboundSetEntityDataPacket) {
        Entity entity = this.getEntityOrPending(clientboundSetEntityDataPacket.id());
        if (entity == null) {
            return;
        }

        // Note: SynchedEntityData#assignValues isn't used because it doesn't mark the value as dirty

        SynchedEntityData entityData = entity.getEntityData();
        for (SynchedEntityData.DataValue<?> dataValue : clientboundSetEntityDataPacket.packedItems()) {
            SynchedEntityData.DataItem<?> dataItem = entityData.itemsById.get(dataValue.id());
            if (dataItem == null) {
                // Skip data items that don't exist in the current entity
                // This can happen when replays contain data from mods that are no longer installed
                continue;
            }
            entityData.set((EntityDataAccessor) dataItem.getAccessor(), dataValue.value(), true);
        }

        this.forward(entity, clientboundSetEntityDataPacket);
    }

    @Override
    public void handleSetEntityMotion(ClientboundSetEntityMotionPacket clientboundSetEntityMotionPacket) {
        Entity entity = this.getEntityOrPending(clientboundSetEntityMotionPacket.getId());
        if (entity == null) {
            return;
        }

        double motionX = clientboundSetEntityMotionPacket.getXa() / 8000.0;
        double motionY = clientboundSetEntityMotionPacket.getYa() / 8000.0;
        double motionZ = clientboundSetEntityMotionPacket.getZa() / 8000.0;
        entity.setDeltaMovement(motionX, motionY, motionZ);
        entity.hasImpulse = true;
    }

    @Override
    public void handleSetEquipment(ClientboundSetEquipmentPacket clientboundSetEquipmentPacket) {
        Entity entity = this.getEntityOrPending(clientboundSetEquipmentPacket.getEntity());
        if (entity instanceof LivingEntity livingEntity) {
            clientboundSetEquipmentPacket.getSlots().forEach((pair) -> {
                livingEntity.setItemSlot(pair.getFirst(), pair.getSecond());
            });
            forward(entity, clientboundSetEquipmentPacket);
        }
    }

    @Override
    public void handleSetExperience(ClientboundSetExperiencePacket clientboundSetExperiencePacket) {
        Entity entity = this.level().getEntity(this.localPlayerId);
        if (entity instanceof Player player) {
            player.experienceProgress = clientboundSetExperiencePacket.getExperienceProgress();
            player.totalExperience = clientboundSetExperiencePacket.getTotalExperience();
            player.experienceLevel = clientboundSetExperiencePacket.getExperienceLevel();

            for (ReplayPlayer replayViewer : this.replayServer.getReplayViewers()) {
                if (Objects.equals(replayViewer.lastFirstPersonDataUUID, player.getUUID())) {
                    replayViewer.lastFirstPersonExperienceProgress = player.experienceProgress;
                    replayViewer.lastFirstPersonTotalExperience = player.totalExperience;
                    replayViewer.lastFirstPersonExperienceLevel = player.experienceLevel;
                    ServerPlayNetworking.send(replayViewer, new FlashbackRemoteExperience(player.getId(), player.experienceProgress,
                        player.totalExperience, player.experienceLevel));
                }
            }
        }
    }

    @Override
    public void handleSetHealth(ClientboundSetHealthPacket clientboundSetHealthPacket) {
        Entity entity = this.level().getEntity(this.localPlayerId);
        if (entity instanceof Player player) {
            player.setHealth(clientboundSetHealthPacket.getHealth());

            int food = clientboundSetHealthPacket.getFood();
            float saturation = clientboundSetHealthPacket.getSaturation();

            player.getFoodData().setFoodLevel(food);
            player.getFoodData().setSaturation(saturation);

            for (ReplayPlayer replayViewer : this.replayServer.getReplayViewers()) {
                if (Objects.equals(replayViewer.lastFirstPersonDataUUID, player.getUUID())) {
                    replayViewer.lastFirstPersonFoodLevel = food;
                    replayViewer.lastFirstPersonSaturationLevel = saturation;
                    ServerPlayNetworking.send(replayViewer, new FlashbackRemoteFoodData(player.getId(), food, saturation));
                }
            }
        }
    }

    @Override
    public void handleSetPlayerTeamPacket(ClientboundSetPlayerTeamPacket clientboundSetPlayerTeamPacket) {
        forward(clientboundSetPlayerTeamPacket);
    }

    @Override
    public void handleSetScore(ClientboundSetScorePacket clientboundSetScorePacket) {
        forward(clientboundSetScorePacket);
    }

    @Override
    public void handleSetSpawn(ClientboundSetDefaultSpawnPositionPacket clientboundSetDefaultSpawnPositionPacket) {
        this.level().setDefaultSpawnPos(clientboundSetDefaultSpawnPositionPacket.getPos(), clientboundSetDefaultSpawnPositionPacket.getAngle());
    }

    @Override
    public void handleSetTime(ClientboundSetTimePacket clientboundSetTimePacket) {
        boolean updateTime = true;

        long dayTime = clientboundSetTimePacket.getDayTime();
        if (dayTime < 0) {
            dayTime = -dayTime;
            updateTime = false;
        }

        for (ServerLevel level : this.replayServer.getAllLevels()) {
            if (level.getGameRules().getBoolean(GameRules.RULE_DAYLIGHT) != updateTime) {
                level.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(updateTime, this.replayServer);
            }

            level.setDayTime(dayTime);

            if (level.getLevelData() instanceof ServerLevelData serverLevelData) {
                serverLevelData.setGameTime(clientboundSetTimePacket.getGameTime());
            }
        }

        forward(clientboundSetTimePacket);
    }

    @Override
    public void handleSoundEvent(ClientboundSoundPacket clientboundSoundPacket) {
        ResourceKey<Level> dimension = this.level().dimension();
        this.replayServer.getPlayerList().broadcastAll(clientboundSoundPacket, dimension);
    }

    @Override
    public void handleSoundEntityEvent(ClientboundSoundEntityPacket clientboundSoundEntityPacket) {
        Entity entity = this.level().getEntity(clientboundSoundEntityPacket.getId());
        if (entity == null) {
            return;
        }

        ResourceKey<Level> dimension = this.level().dimension();
        this.replayServer.getPlayerList().broadcastAll(clientboundSoundEntityPacket, dimension);
    }

    @Override
    public void handleTakeItemEntity(ClientboundTakeItemEntityPacket clientboundTakeItemEntityPacket) {
        Entity taker = this.level().getEntity(clientboundTakeItemEntityPacket.getPlayerId());
        forward(taker, clientboundTakeItemEntityPacket);

        Entity taken = this.level().getEntity(clientboundTakeItemEntityPacket.getItemId());
        if (taken != null) {
            if (taken instanceof ServerPlayer serverPlayer) {
                serverPlayer.connection.disconnect(Component.empty());
            } else {
                taken.discard();
            }
        }
    }

    @Override
    public void handleTeleportEntity(ClientboundTeleportEntityPacket clientboundTeleportEntityPacket) {
        Entity entity = this.getEntityOrPending(clientboundTeleportEntityPacket.getId());
        if (entity == null) {
            return;
        }

        double x = clientboundTeleportEntityPacket.getX();
        double y = clientboundTeleportEntityPacket.getY();
        double z = clientboundTeleportEntityPacket.getZ();
        float yaw = (float)(clientboundTeleportEntityPacket.getyRot() * 360) / 256.0F;
        float pitch = (float)(clientboundTeleportEntityPacket.getxRot() * 360) / 256.0F;
        entity.moveTo(x, y, z, yaw, pitch);
        entity.setOnGround(clientboundTeleportEntityPacket.isOnGround());
        entity.setYHeadRot(entity.getYRot());
    }

    @Override
    public void handleUpdateAttributes(ClientboundUpdateAttributesPacket clientboundUpdateAttributesPacket) {
        Entity entity = this.getEntityOrPending(clientboundUpdateAttributesPacket.getEntityId());
        if (entity instanceof LivingEntity livingEntity) {
            AttributeMap attributeMap = livingEntity.getAttributes();
            for (ClientboundUpdateAttributesPacket.AttributeSnapshot snapshot : clientboundUpdateAttributesPacket.getValues()) {
                AttributeInstance attributeInstance = attributeMap.getInstance(snapshot.getAttribute());
                if (attributeInstance == null) {
                    continue;
                }

                attributeInstance.setBaseValue(snapshot.getBase());
                attributeInstance.removeModifiers();
                for (AttributeModifier modifier : snapshot.getModifiers()) {
                    attributeInstance.addTransientModifier(modifier);
                }
            }
        }
    }

    @Override
    public void handleUpdateMobEffect(ClientboundUpdateMobEffectPacket clientboundUpdateMobEffectPacket) {
        Entity entity = this.getEntityOrPending(clientboundUpdateMobEffectPacket.getEntityId());
        if (entity instanceof LivingEntity livingEntity) {
            MobEffect holder = clientboundUpdateMobEffectPacket.getEffect();
            MobEffectInstance mobEffectInstance = new MobEffectInstance(holder, clientboundUpdateMobEffectPacket.getEffectDurationTicks(), clientboundUpdateMobEffectPacket.getEffectAmplifier(),
                clientboundUpdateMobEffectPacket.isEffectAmbient(), clientboundUpdateMobEffectPacket.isEffectVisible(), clientboundUpdateMobEffectPacket.effectShowsIcon());

            // TODO astavie: unknown if this is new from 1.21
//            if (!clientboundUpdateMobEffectPacket.shouldBlend()) {
//                mobEffectInstance.skipBlending();
//            }

            livingEntity.forceAddEffect(mobEffectInstance, null);
        }
    }

    @Override
    public void handlePlayerCombatEnd(ClientboundPlayerCombatEndPacket clientboundPlayerCombatEndPacket) {
        throw new UnsupportedPacketException(clientboundPlayerCombatEndPacket);
    }

    @Override
    public void handlePlayerCombatEnter(ClientboundPlayerCombatEnterPacket clientboundPlayerCombatEnterPacket) {
        throw new UnsupportedPacketException(clientboundPlayerCombatEnterPacket);
    }

    @Override
    public void handlePlayerCombatKill(ClientboundPlayerCombatKillPacket clientboundPlayerCombatKillPacket) {
        throw new UnsupportedPacketException(clientboundPlayerCombatKillPacket);
    }

    @Override
    public void handleChangeDifficulty(ClientboundChangeDifficultyPacket clientboundChangeDifficultyPacket) {
        this.replayServer.setDifficultyLocked(clientboundChangeDifficultyPacket.isLocked());
        this.replayServer.setDifficulty(clientboundChangeDifficultyPacket.getDifficulty(), true);
    }

    @Override
    public void handleSetCamera(ClientboundSetCameraPacket clientboundSetCameraPacket) {
        throw new UnsupportedPacketException(clientboundSetCameraPacket);
    }

    @Override
    public void handleInitializeBorder(ClientboundInitializeBorderPacket clientboundInitializeBorderPacket) {
        WorldBorder worldBorder = this.level().getWorldBorder();

        worldBorder.setCenter(clientboundInitializeBorderPacket.getNewCenterX(), clientboundInitializeBorderPacket.getNewCenterZ());
        long lerpTime = clientboundInitializeBorderPacket.getLerpTime();
        if (lerpTime > 0L) {
            worldBorder.lerpSizeBetween(clientboundInitializeBorderPacket.getOldSize(), clientboundInitializeBorderPacket.getNewSize(), lerpTime);
        } else {
            worldBorder.setSize(clientboundInitializeBorderPacket.getNewSize());
        }
        worldBorder.setAbsoluteMaxSize(clientboundInitializeBorderPacket.getNewAbsoluteMaxSize());
        worldBorder.setWarningBlocks(clientboundInitializeBorderPacket.getWarningBlocks());
        worldBorder.setWarningTime(clientboundInitializeBorderPacket.getWarningTime());
    }

    @Override
    public void handleSetBorderLerpSize(ClientboundSetBorderLerpSizePacket clientboundSetBorderLerpSizePacket) {
        WorldBorder worldBorder = this.level().getWorldBorder();

        long lerpTime = clientboundSetBorderLerpSizePacket.getLerpTime();
        if (lerpTime > 0L) {
            worldBorder.lerpSizeBetween(clientboundSetBorderLerpSizePacket.getOldSize(), clientboundSetBorderLerpSizePacket.getNewSize(), lerpTime);
        } else {
            worldBorder.setSize(clientboundSetBorderLerpSizePacket.getNewSize());
        }
    }

    @Override
    public void handleSetBorderSize(ClientboundSetBorderSizePacket clientboundSetBorderSizePacket) {
        WorldBorder worldBorder = this.level().getWorldBorder();
        worldBorder.setSize(clientboundSetBorderSizePacket.getSize());
    }

    @Override
    public void handleSetBorderWarningDelay(ClientboundSetBorderWarningDelayPacket clientboundSetBorderWarningDelayPacket) {
        WorldBorder worldBorder = this.level().getWorldBorder();
        worldBorder.setWarningTime(clientboundSetBorderWarningDelayPacket.getWarningDelay());
    }

    @Override
    public void handleSetBorderWarningDistance(ClientboundSetBorderWarningDistancePacket clientboundSetBorderWarningDistancePacket) {
        WorldBorder worldBorder = this.level().getWorldBorder();
        worldBorder.setWarningBlocks(clientboundSetBorderWarningDistancePacket.getWarningBlocks());
    }

    @Override
    public void handleSetBorderCenter(ClientboundSetBorderCenterPacket clientboundSetBorderCenterPacket) {
        WorldBorder worldBorder = this.level().getWorldBorder();
        worldBorder.setCenter(clientboundSetBorderCenterPacket.getNewCenterX(), clientboundSetBorderCenterPacket.getNewCenterZ());
    }

    @Override
    public void handleTabListCustomisation(ClientboundTabListPacket clientboundTabListPacket) {
        this.replayServer.setTabListCustomization(clientboundTabListPacket.getHeader(),
            clientboundTabListPacket.getFooter());
    }

    @Override
    public void handleBossUpdate(ClientboundBossEventPacket clientboundBossEventPacket) {
        this.replayServer.updateBossBar(clientboundBossEventPacket);
    }

    @Override
    public void handleItemCooldown(ClientboundCooldownPacket clientboundCooldownPacket) {
        throw new UnsupportedPacketException(clientboundCooldownPacket);
    }

    @Override
    public void handleMoveVehicle(ClientboundMoveVehiclePacket clientboundMoveVehiclePacket) {
        Entity player = this.level().getEntity(this.localPlayerId);
        if (player instanceof Player) {
            Entity vehicle = player.getRootVehicle();
            if (vehicle != player) {
                double x = clientboundMoveVehiclePacket.getX();
                double y = clientboundMoveVehiclePacket.getY();
                double z = clientboundMoveVehiclePacket.getZ();
                float yaw = clientboundMoveVehiclePacket.getYRot();
                float pitch = clientboundMoveVehiclePacket.getXRot();
                vehicle.moveTo(x, y, z, yaw, pitch);
            }
        }
    }

    @Override
    public void handleUpdateAdvancementsPacket(ClientboundUpdateAdvancementsPacket clientboundUpdateAdvancementsPacket) {
        throw new UnsupportedPacketException(clientboundUpdateAdvancementsPacket);
    }

    @Override
    public void handleSelectAdvancementsTab(ClientboundSelectAdvancementsTabPacket clientboundSelectAdvancementsTabPacket) {
        throw new UnsupportedPacketException(clientboundSelectAdvancementsTabPacket);
    }

    @Override
    public void handlePlaceRecipe(ClientboundPlaceGhostRecipePacket clientboundPlaceGhostRecipePacket) {
        throw new UnsupportedPacketException(clientboundPlaceGhostRecipePacket);
    }

    @Override
    public void handleCommands(ClientboundCommandsPacket clientboundCommandsPacket) {
        throw new UnsupportedPacketException(clientboundCommandsPacket);
    }

    @Override
    public void handleStopSoundEvent(ClientboundStopSoundPacket clientboundStopSoundPacket) {
        forward(clientboundStopSoundPacket);
    }

    @Override
    public void handleCommandSuggestions(ClientboundCommandSuggestionsPacket clientboundCommandSuggestionsPacket) {
        throw new UnsupportedPacketException(clientboundCommandSuggestionsPacket);
    }

    @Override
    public void handleUpdateRecipes(ClientboundUpdateRecipesPacket clientboundUpdateRecipesPacket) {
        throw new UnsupportedPacketException(clientboundUpdateRecipesPacket);
    }

    @Override
    public void handleLookAt(ClientboundPlayerLookAtPacket clientboundPlayerLookAtPacket) {
        Vec3 position = clientboundPlayerLookAtPacket.getPosition(this.level());
        if (position != null) {
            Entity player = this.level().getEntity(this.localPlayerId);
            if (player instanceof Player) {
                player.lookAt(clientboundPlayerLookAtPacket.getFromAnchor(), position);
            }
        }
    }

    @Override
    public void handleTagQueryPacket(ClientboundTagQueryPacket clientboundTagQueryPacket) {
        throw new UnsupportedPacketException(clientboundTagQueryPacket);
    }

    @Override
    public void handleLightUpdatePacket(ClientboundLightUpdatePacket clientboundLightUpdatePacket) {
        int x = clientboundLightUpdatePacket.getX();
        int z = clientboundLightUpdatePacket.getZ();

        LevelLightEngine levelLightEngine = this.level().getChunkSource().getLightEngine();
        LevelChunk chunk = this.level().getChunk(x, z);

        var lightData = clientboundLightUpdatePacket.getLightData();
        this.applyLightData(levelLightEngine, x, z, lightData);

        chunk.setUnsaved(true);
    }

    @Override
    public void handleOpenBook(ClientboundOpenBookPacket clientboundOpenBookPacket) {
        forward(clientboundOpenBookPacket);
    }

    @Override
    public void handleOpenScreen(ClientboundOpenScreenPacket clientboundOpenScreenPacket) {
        forward(clientboundOpenScreenPacket);
    }

    @Override
    public void handleMerchantOffers(ClientboundMerchantOffersPacket clientboundMerchantOffersPacket) {
        throw new UnsupportedPacketException(clientboundMerchantOffersPacket);
    }

    @Override
    public void handleSetChunkCacheRadius(ClientboundSetChunkCacheRadiusPacket clientboundSetChunkCacheRadiusPacket) {
        throw new UnsupportedPacketException(clientboundSetChunkCacheRadiusPacket);
    }

    @Override
    public void handleSetSimulationDistance(ClientboundSetSimulationDistancePacket clientboundSetSimulationDistancePacket) {
        throw new UnsupportedPacketException(clientboundSetSimulationDistancePacket);
    }

    @Override
    public void handleSetChunkCacheCenter(ClientboundSetChunkCacheCenterPacket clientboundSetChunkCacheCenterPacket) {
        throw new UnsupportedPacketException(clientboundSetChunkCacheCenterPacket);
    }

    @Override
    public void handleBlockChangedAck(ClientboundBlockChangedAckPacket clientboundBlockChangedAckPacket) {
        throw new UnsupportedPacketException(clientboundBlockChangedAckPacket);
    }

    @Override
    public void setActionBarText(ClientboundSetActionBarTextPacket clientboundSetActionBarTextPacket) {
        forward(clientboundSetActionBarTextPacket);
    }

    @Override
    public void setSubtitleText(ClientboundSetSubtitleTextPacket clientboundSetSubtitleTextPacket) {
        forward(clientboundSetSubtitleTextPacket);
    }

    @Override
    public void setTitleText(ClientboundSetTitleTextPacket clientboundSetTitleTextPacket) {
        forward(clientboundSetTitleTextPacket);
    }

    @Override
    public void setTitlesAnimation(ClientboundSetTitlesAnimationPacket clientboundSetTitlesAnimationPacket) {
        forward(clientboundSetTitlesAnimationPacket);
    }

    @Override
    public void handleTitlesClear(ClientboundClearTitlesPacket clientboundClearTitlesPacket) {
        forward(clientboundClearTitlesPacket);
    }

    @Override
    public void handleServerData(ClientboundServerDataPacket clientboundServerDataPacket) {
        forward(clientboundServerDataPacket);
    }

    @Override
    public void handleCustomChatCompletions(ClientboundCustomChatCompletionsPacket clientboundCustomChatCompletionsPacket) {
        throw new UnsupportedPacketException(clientboundCustomChatCompletionsPacket);
    }

    @Override
    public void handleEnabledFeatures(ClientboundUpdateEnabledFeaturesPacket clientboundUpdateEnabledFeaturesPacket) {
        forward(clientboundUpdateEnabledFeaturesPacket);
    }

    @Override
    public void handleBundlePacket(ClientboundBundlePacket clientboundBundlePacket) {
        for (Packet<? super ClientGamePacketListener> subPacket : clientboundBundlePacket.subPackets()) {
            subPacket.handle(this);
        }
    }

    @Override
    public void handleDamageEvent(ClientboundDamageEventPacket clientboundDamageEventPacket) {
        Entity entity = this.level().getEntity(clientboundDamageEventPacket.entityId());
        forward(entity, clientboundDamageEventPacket);
    }

    @Override
    public void handleKeepAlive(ClientboundKeepAlivePacket clientboundKeepAlivePacket) {
        throw new UnsupportedPacketException(clientboundKeepAlivePacket);
    }

    @Override
    public void handlePing(ClientboundPingPacket clientboundPingPacket) {
        throw new UnsupportedPacketException(clientboundPingPacket);
    }

    @Override
    public void handleCustomPayload(ClientboundCustomPayloadPacket clientboundCustomPayloadPacket) {
        ResourceLocation id = clientboundCustomPayloadPacket.getIdentifier();

        if (id.getNamespace().equals("sittingplus")) {
            SittingPlusCompat.track(id, clientboundCustomPayloadPacket.getData());
        }
        
        // Special handling for CustomNPCs packets - forward them directly to replay viewers
        // so the client-side CustomNPCs packet handler can process them (e.g. PacketNpcUpdate
        // for skin/display data, PacketSyncSkin for skin textures, etc.)
        if (id.getNamespace().equals("customnpcs")) {
            forward(clientboundCustomPayloadPacket);
            return;
        }
        
    // TACZ replay support: fire animation triggers + first-person sounds
    if (id.getNamespace().equals("tacz")) {
        if (id.getPath().startsWith("s2c_")) {
            com.moulberry.flashback.compat.tacz.TaczEventInjector.handleTaczEvent(
                id, clientboundCustomPayloadPacket.getData());
        }
        // Skip forwarding s2c_gundraw to the client — TACZ's client-side ServerMessageGunDraw
        // handler fires GunDrawEvent which causes unwanted side effects (sound re-play,
        // third-person animation triggers on the spectating player entity).
        // The draw animation is handled by FirstPersonRenderEvent.tryInit and sound by
        // TaczEventInjector.handleTaczEvent above.
        if (id.getPath().equals("s2c_gundraw")) {
            // Consume any remaining bytes so the replay reader doesn't crash
            clientboundCustomPayloadPacket.getData().skipBytes(
                clientboundCustomPayloadPacket.getData().readableBytes());
            return;
        }
    }
        
        forward(clientboundCustomPayloadPacket);
    }


    @Override
    public void handleDisconnect(ClientboundDisconnectPacket clientboundDisconnectPacket) {
        throw new UnsupportedPacketException(clientboundDisconnectPacket);
    }

    @Override
    public void handleResourcePack(ClientboundResourcePackPacket clientboundResourcePackPacket) {
        this.replayServer.setRemotePack(clientboundResourcePackPacket.getUrl(), clientboundResourcePackPacket.getHash());
    }

    @Override
    public void handleUpdateTags(ClientboundUpdateTagsPacket clientboundUpdateTagsPacket) {
        clientboundUpdateTagsPacket.getTags().forEach(this::updateTagsForRegistry);
        forward(clientboundUpdateTagsPacket);
    }

    private <T> void updateTagsForRegistry(ResourceKey<? extends Registry<? extends T>> resourceKey, TagNetworkSerialization.NetworkPayload networkPayload) {
        if (!networkPayload.isEmpty()) {
            Registry<T> registry = (Registry)this.replayServer.registryAccess().registry(resourceKey).orElseThrow(() -> {
                return new IllegalStateException("Unknown registry " + resourceKey);
            });
            ResourceKey<? extends Registry<T>> resourceKey2 = (ResourceKey<? extends Registry<T>>) resourceKey;
            Map<TagKey<T>, List<Holder<T>>> map = new HashMap();
            Objects.requireNonNull(map);
            TagNetworkSerialization.deserializeTagsFromNetwork(resourceKey2, registry, networkPayload, map::put);
            registry.bindTags(map);
        }
    }

    @Override
    public void onDisconnect(Component component) {
        throw new UnsupportedPacketException(new ClientboundDisconnectPacket(component));
    }

    @Override
    public boolean isAcceptingMessages() {
        return false;
    }

    public void handleExtraDataPacket(ClientboundCustomPayloadPacket cp) {
        FriendlyByteBuf buf = cp.getData();
        int entityId = buf.readVarInt();
        Entity entity = this.getEntityOrPending(entityId);

        if (entity instanceof IEntityAdditionalSpawnData extra) {
            extra.readSpawnData(buf);
        } else {
            PortingLib.LOGGER.error("ExtraSpawnDataEntity spawn data received, but no corresponding entity was found! Entity: [{}]", entity);
        }
    }
}
