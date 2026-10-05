package com.moulberry.flashback.io;

import com.mojang.blaze3d.platform.NativeImage;
import com.moulberry.flashback.CachedChunkPacket;
import com.moulberry.flashback.Flashback;
import com.moulberry.flashback.SneakyThrow;
import com.moulberry.flashback.TempFolderProvider;
import com.moulberry.flashback.action.ActionCameraType;
import com.moulberry.flashback.action.ActionGamePacket;
import com.moulberry.flashback.action.ActionLevelChunkCached;
import com.moulberry.flashback.playback.ReplayServer;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.ResourceLocation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

public class AsyncReplaySaver {

    // Unbounded on purpose: a bounded queue makes submit() block the render thread once the
    // saver falls behind (e.g. while serializing a big snapshot), freezing the game. Instead we
    // let the backlog grow and warn about it (see submit below).
    private final LinkedBlockingQueue<Consumer<ReplayWriter>> tasks = new LinkedBlockingQueue<>();
    // LinkedBlockingQueue#size() is O(queue length); track the backlog with a counter instead
    private final AtomicInteger pendingTasks = new AtomicInteger(0);
    private final AtomicInteger nextBacklogWarn = new AtomicInteger(2048);
    private final AtomicReference<Throwable> error = new AtomicReference<>(null);
    private final AtomicBoolean shouldStop = new AtomicBoolean(false);
    private final AtomicBoolean hasStopped = new AtomicBoolean(false);

    private final Path recordFolder;

    public AsyncReplaySaver() {
        this.recordFolder = TempFolderProvider.createTemp(TempFolderProvider.TempFolderType.RECORDING, UUID.randomUUID());

        ReplayWriter replayWriter = new ReplayWriter();
        new Thread(() -> {
            while (true) {
                try {
                    Consumer<ReplayWriter> task = this.tasks.poll(10, TimeUnit.MILLISECONDS);

                    if (task == null) {
                        if (this.shouldStop.get()) {
                            this.hasStopped.set(true);
                            return;
                        } else {
                            continue;
                        }
                    }

                    this.pendingTasks.decrementAndGet();

                    long taskStart = System.nanoTime();
                    task.accept(replayWriter);
                    long taskElapsedMs = (System.nanoTime() - taskStart) / 1_000_000;
                    if (taskElapsedMs > 1000) {
                        Flashback.LOGGER.warn("[Flashback Record] Replay saver task took {}ms - this stalls snapshotting and chunk cache writes",
                                taskElapsedMs);
                    }
                } catch (Throwable t) {
                    this.error.set(t);
                    this.hasStopped.set(true);
                    return;
                }
            }
        }).start();
    }

    public void submit(Consumer<ReplayWriter> consumer) {
        this.checkForError();

        if (this.hasStopped.get()) {
            throw new IllegalStateException("Cannot submit task to AsyncReplayWriter that has already stopped");
        }

        this.tasks.offer(consumer);
        int backlog = this.pendingTasks.incrementAndGet();

        int warnThreshold = this.nextBacklogWarn.get();
        if (backlog >= warnThreshold) {
            Flashback.LOGGER.warn("[Flashback Record] Replay saver backlog is {} tasks - saving is falling behind recording",
                    backlog);
            this.nextBacklogWarn.compareAndSet(warnThreshold, warnThreshold * 2);
        } else if (backlog <= warnThreshold / 8) {
            this.nextBacklogWarn.compareAndSet(warnThreshold, 2048);
        }
    }

    private final Int2ObjectMap<List<CachedChunkPacket>> cachedChunkPackets = new Int2ObjectOpenHashMap<>();
    private int totalWrittenChunkPackets = 0;

    private static final ResourceLocation SITTINGPLUS_START_SIT = new ResourceLocation("sittingplus", "start_sit");
    private static final ResourceLocation SITTINGPLUS_STOP_SIT = new ResourceLocation("sittingplus", "stop_sit");

    /**
     * Players that have started sitting at some point during this recording, mapped to the animation
     * they are currently playing (absent when they are no longer sitting).
     *
     * <p>Only touched from the AsyncReplaySaver writer thread, so that it always agrees with the order
     * packets were written to the replay in.
     */
    private final Set<UUID> knownSittingPlayers = new HashSet<>();
    private final Map<UUID, ResourceLocation> currentSittingStates = new LinkedHashMap<>();

    public void writeGamePackets(List<Packet<? super ClientGamePacketListener>> packets) {
        List<Packet<? super ClientGamePacketListener>> packetCopy = new ArrayList<>(packets);
        this.submit(writer -> {
            FriendlyByteBuf chunkCacheOutput = null;
            int lastChunkCacheIndex = -1;

            FriendlyByteBuf customPayloadTempBuffer = null;

            for (Packet<? super ClientGamePacketListener> packet : packetCopy) {
                if (packet instanceof ClientboundLevelChunkWithLightPacket levelChunkPacket) {
                    int index = -1;

                    CachedChunkPacket cachedChunkPacket = new CachedChunkPacket(levelChunkPacket, -1);
                    int hashCode = cachedChunkPacket.hashCode();

                    boolean add = true;

                    List<CachedChunkPacket> cached = this.cachedChunkPackets.get(hashCode);
                    if (cached == null) {
                        cached = new ArrayList<>();
                        this.cachedChunkPackets.put(hashCode, cached);
                    } else {
                        for (CachedChunkPacket existingChunkPacket : cached) {
                            if (existingChunkPacket.equals(cachedChunkPacket)) {
                                add = false;
                                index = existingChunkPacket.index;
                                break;
                            }
                        }
                    }

                    if (add) {
                        index = this.totalWrittenChunkPackets;
                        this.totalWrittenChunkPackets += 1;

                        // Write chunk cache file if necessary
                        int cacheIndex = index / ReplayServer.CHUNK_CACHE_SIZE;
                        if (lastChunkCacheIndex >= 0 && cacheIndex != lastChunkCacheIndex) {
                            this.writeChunkCacheFile(chunkCacheOutput, lastChunkCacheIndex);
                            chunkCacheOutput = null;
                        }
                        lastChunkCacheIndex = cacheIndex;

                        // Create new chunk cache output buffer if necessary
                        if (chunkCacheOutput == null) {
                            chunkCacheOutput = new FriendlyByteBuf(Unpooled.buffer());
                        }

                        // Write placeholder value for size
                        int startWriterIndex = chunkCacheOutput.writerIndex();
                        chunkCacheOutput.writeInt(-1);

                        // Write chunk packet (may fail if mods provide invalid data like null block entity types)
                        try {
                            chunkCacheOutput.writeVarInt(ConnectionProtocol.PLAY.getPacketId(PacketFlow.CLIENTBOUND, packet));
                            packet.write(chunkCacheOutput);
                        } catch (Exception e) {
                            // Roll back the chunk output buffer on failure
                            chunkCacheOutput.writerIndex(startWriterIndex);
                            Flashback.LOGGER.warn("Failed to serialize chunk packet for replay, skipping: {}", e.getMessage());
                            continue;
                        }
                        int endWriterIndex = chunkCacheOutput.writerIndex();

                        // Write real size value
                        int size = endWriterIndex - startWriterIndex - 4;
                        chunkCacheOutput.writerIndex(startWriterIndex);
                        chunkCacheOutput.writeInt(size);
                        chunkCacheOutput.writerIndex(endWriterIndex);

                        // Add to list so that this chunk can be reused
                        cachedChunkPacket.index = index;
                        cached.add(cachedChunkPacket);
                    }

                    writer.startAction(ActionLevelChunkCached.INSTANCE);
                    writer.friendlyByteBuf().writeVarInt(index);
                    writer.finishAction(ActionLevelChunkCached.INSTANCE);

                    continue;
                }

                customPayloadTempBuffer = writeGamePacket(writer, packet, customPayloadTempBuffer);
            }

            if (lastChunkCacheIndex >= 0) {
                writeChunkCacheFile(chunkCacheOutput, lastChunkCacheIndex);
            }
        });
    }

    private FriendlyByteBuf writeGamePacket(ReplayWriter writer, Packet<? super ClientGamePacketListener> packet, FriendlyByteBuf customPayloadTempBuffer) {
        if (packet instanceof ClientboundBundlePacket bp) {
            for (Packet<ClientGamePacketListener> child : bp.subPackets()) {
                customPayloadTempBuffer = this.writeGamePacket(writer, child, customPayloadTempBuffer);
            }
            return customPayloadTempBuffer;
        }

        // Record custom payload packets from supported mods (e.g., CustomNPCs, TACZ)
        if (packet instanceof ClientboundCustomPayloadPacket cp) {
            String modId = cp.getIdentifier().getNamespace();
            this.trackSittingState(cp);
            // Record custom packets from mods we want to support
            if (modId.equals("customnpcs") || modId.equals("noppes") || modId.equals("tacz") || modId.equals("ic_ip") || modId.equals("mtr") || modId.equals("mtrsteamloco") || modId.equals("sittingplus")) {
                writer.startAction(ActionGamePacket.INSTANCE);
                var buf = writer.friendlyByteBuf();
                int packetId = ConnectionProtocol.PLAY.getPacketId(PacketFlow.CLIENTBOUND, packet);
                if (modId.equals("sittingplus")) {
                    Flashback.LOGGER.info("[Flashback Record] Saving sittingplus payload to replay: {}", cp.getIdentifier());
                }
                Flashback.LOGGER.debug("[Flashback Record] Saving {} custom payload to replay: {} (packetId={})", modId, cp.getIdentifier(), packetId);
                buf.writeVarInt(packetId);
                packet.write(buf);
                writer.finishAction(ActionGamePacket.INSTANCE);
            }
            return customPayloadTempBuffer;
        }

        int packetId = ConnectionProtocol.PLAY.getPacketId(PacketFlow.CLIENTBOUND, packet);
        if (packetId == -1) {
            Flashback.LOGGER.error("Could not get packet id of packet {}!", packet.getClass());
            return customPayloadTempBuffer;
        }

        writer.startAction(ActionGamePacket.INSTANCE);
        var buf = writer.friendlyByteBuf();
        buf.writeVarInt(packetId);
        packet.write(buf);
        writer.finishAction(ActionGamePacket.INSTANCE);
        return customPayloadTempBuffer;
    }

    /**
     * Keeps track of who is currently sitting so the state can be written into snapshots.
     * Without this, seeking into a replay chunk that starts after a player sat down would
     * leave them standing, because start_sit/stop_sit are one-shot packets that only exist
     * in the action stream at the moment they happened.
     */
    private void trackSittingState(ClientboundCustomPayloadPacket packet) {
        ResourceLocation identifier = packet.getIdentifier();
        if (!identifier.getNamespace().equals("sittingplus")) {
            return;
        }

        try {
            // getData() returns a copy, so this doesn't consume the packet's payload
            FriendlyByteBuf data = packet.getData();
            if (identifier.getPath().equals("start_sit")) {
                UUID player = data.readUUID();
                ResourceLocation animation = data.readResourceLocation();
                this.currentSittingStates.put(player, animation);
                this.knownSittingPlayers.add(player);
            } else if (identifier.getPath().equals("stop_sit")) {
                this.currentSittingStates.remove(data.readUUID());
            }
        } catch (Exception e) {
            Flashback.LOGGER.debug("Failed to track SittingPlus state for {}: {}", identifier, e.getMessage());
        }
    }

    private static void writeCustomPayload(ReplayWriter writer, ResourceLocation identifier, FriendlyByteBuf data) {
        ClientboundCustomPayloadPacket packet = new ClientboundCustomPayloadPacket(identifier, data);
        int packetId = ConnectionProtocol.PLAY.getPacketId(PacketFlow.CLIENTBOUND, packet);
        if (packetId == -1) {
            Flashback.LOGGER.error("Could not get packet id of custom payload packet {}!", identifier);
            return;
        }

        writer.startAction(ActionGamePacket.INSTANCE);
        FriendlyByteBuf buf = writer.friendlyByteBuf();
        buf.writeVarInt(packetId);
        packet.write(buf);
        writer.finishAction(ActionGamePacket.INSTANCE);
    }

    /**
     * Writes the current SittingPlus state into the replay, so that jumping to this point
     * restores who is sitting and on what. Everyone known to have sat gets a stop_sit first,
     * which clears any stale animation left over from before the jump, followed by a start_sit
     * for everyone currently sitting.
     *
     * <p>Must be submitted between {@code ReplayWriter#startSnapshot} and
     * {@code ReplayWriter#endSnapshot} (or immediately after the snapshot's packets) so that it
     * is part of the state restored when seeking.
     */
    public void writeSittingStates() {
        this.submit(writer -> {
            List<UUID> knownPlayers = new ArrayList<>(this.knownSittingPlayers);
            Map<UUID, ResourceLocation> sittingPlayers = new LinkedHashMap<>(this.currentSittingStates);

            if (!knownPlayers.isEmpty()) {
                Flashback.LOGGER.info("[Flashback Record] Writing sitting state to snapshot: {} known, {} currently sitting",
                        knownPlayers.size(), sittingPlayers.size());
            }

            for (UUID player : knownPlayers) {
                FriendlyByteBuf data = new FriendlyByteBuf(Unpooled.buffer());
                data.writeUUID(player);
                writeCustomPayload(writer, SITTINGPLUS_STOP_SIT, data);
            }

            for (Map.Entry<UUID, ResourceLocation> entry : sittingPlayers.entrySet()) {
                FriendlyByteBuf data = new FriendlyByteBuf(Unpooled.buffer());
                data.writeUUID(entry.getKey());
                data.writeResourceLocation(entry.getValue());
                writeCustomPayload(writer, SITTINGPLUS_START_SIT, data);
            }
        });
    }

    /**
     * Writes the recording player's camera perspective (an ordinal of {@code CameraType}) into
     * the replay, so that watching that player back switches perspective the same way they did.
     *
     * <p>Called both when the perspective changes and for every snapshot, so that seeking restores
     * the value. Must be submitted between {@code ReplayWriter#startSnapshot} and
     * {@code ReplayWriter#endSnapshot} for the snapshot case.
     */
    public void writeCameraType(int cameraType) {
        if (cameraType < 0) {
            return;
        }

        this.submit(writer -> {
            writer.startAction(ActionCameraType.INSTANCE);
            writer.friendlyByteBuf().writeVarInt(cameraType);
            writer.finishAction(ActionCameraType.INSTANCE);
        });
    }

    private void writeChunkCacheFile(FriendlyByteBuf chunkCacheOutput, int index) {
        if (chunkCacheOutput == null || chunkCacheOutput.writerIndex() == 0) {
            return;
        }


        try {
            byte[] bytes = new byte[chunkCacheOutput.writerIndex()];
            chunkCacheOutput.getBytes(0, bytes);

            Path levelChunkCachePath = this.recordFolder.resolve("level_chunk_caches").resolve(""+index);
            Files.createDirectories(levelChunkCachePath.getParent());
            // No StandardOpenOption.SYNC here: fsyncing up to tens of MB of chunk caches
            // stalls the saver thread and lets the task backlog grow.
            Files.write(levelChunkCachePath, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            SneakyThrow.sneakyThrow(e);
        }
    }

    public void writeIcon(NativeImage nativeImage) {
        int width = nativeImage.getWidth();
        int height = nativeImage.getHeight();
        int x = 0;
        int y = 0;

        if (width > height) {
            x = (width - height) / 2;
            width = height;
        } else {
            y = (height - width) / 2;
            height = width;
        }

        try (NativeImage scaledImage = new NativeImage(64, 64, false);){
            nativeImage.resizeSubRectTo(x, y, width, height, scaledImage);
            scaledImage.writeToFile(this.recordFolder.resolve("icon.png"));
        } catch (IOException e) {
            Flashback.LOGGER.warn("Couldn't save screenshot", e);
        } finally {
            nativeImage.close();
        }
    }

    public void writeReplayChunk(String chunkName, String metadata) {
        this.submit(writer -> {
            try {
                Path chunkFile = this.recordFolder.resolve(chunkName);
                Files.write(chunkFile, writer.popBytes());

                Path metaFile = this.recordFolder.resolve("metadata.json");
                if (Files.exists(metaFile)) {
                    Files.move(metaFile, this.recordFolder.resolve("metadata.json.old"), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                }

                Files.writeString(metaFile, metadata);
            } catch (IOException e) {
                SneakyThrow.sneakyThrow(e);
            }
        });
    }

    private void waitForTasks() {
        checkForError();

        if (this.hasStopped.get()) {
            throw new IllegalStateException("Cannot wait for tasks on AsyncReplayWriter that has already stopped");
        }

        while (!this.tasks.isEmpty()) {
            checkForError();
            LockSupport.parkNanos("waiting for async replay writer to finish tasks", 100000L);
        }
    }

    public Path finish() {
        this.waitForTasks();

        this.shouldStop.set(true);

        while (!this.hasStopped.get()) {
            checkForError();
            LockSupport.parkNanos("waiting for async replay writer to stop", 100000L);
        }

        checkForError();

        return this.recordFolder;
    }

    private void checkForError() {
        Throwable t = error.get();
        if (t != null) {
            SneakyThrow.sneakyThrow(t);
        }
    }
}
