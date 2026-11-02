package com.moulberry.flashback.compat.tacz;

import com.moulberry.flashback.Flashback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Injects TACZ (Timeless and Classics: Zero) gun animation state-machine triggers
 * and first-person sounds into Flashback's replay playback.
 */
public class TaczEventInjector {
    private static final Logger LOGGER = LoggerFactory.getLogger("flashback-tacz");
    private static boolean initialized = false;
    private static boolean taczPresent = false;

    // Cached reflection handles for animation + sounds (resolved once in init())
    private static Method taczGetGunDisplay;
    private static Method taczGetAnimationStateMachine;
    private static Method taczStateMachineTrigger;
    private static Method taczStateMachineIsInitialized;
    private static Method taczStateMachineSetContext;
    private static Method taczStateMachineInitialize;
    private static Method taczGetGunIndex;
    private static Method taczGetCommonGunIndex;
    private static Method taczGetGunData;
    private static Method taczGetAimTime;
    private static Class<?> taczGunDataClass;

    // Cached handles for aim state tick callback (resolved once, reused every tick)
    private static Method aimFromLocalPlayer;
    private static Method aimGetDataHolder;
    private static Field aimIsAimingField;
    private static Field aimProgressField;
    private static Field aimOldProgressField;
    private static Field aimTimestampField;
    private static boolean aimFieldsResolved = false;

    // Aim state + once-only tick registration
    private static volatile Boolean pendingAimState = null;
    private static boolean tickCallbackRegistered = false;
    private static long lastAimChangeTimestamp = -1;
    private static boolean lastAimState = false;

    // Track spectating player to detect player switches during replay
    private static int lastSpectatingPlayerId = -1;

    // Cached handles for reading synced entity data (IS_AIMING_KEY / AIMING_PROGRESS_KEY)
    private static Object syncedEntityDataInstance;
    private static Method syncedEntityDataGet;
    private static Object isAimingKeyInstance;
    private static Object aimingProgressKeyInstance;
    private static boolean syncedAimKeysResolved = false;

    // Cached handles for positioning state reset on weapon switch
    private static boolean positioningFieldsResolved = false;
    private static Field posCurrentViewIndex;
    private static Field posOldViewIndex;
    private static Field posOldAimingViewMatrix;
    private static Field posSwitchViewDynamics;
    private static Field posShootTimeStamp;
    private static Field posJumpingSwayProgress;
    private static Field posJumpingTimeStamp;
    private static Field posLastOnGround;
    // SecondOrderDynamics internal state fields (for drift correction)
    private static Field dynPy;
    private static Field dynPyd;
    private static Field dynPx;
    private static Field dynTarget;
    private static boolean dynamicsFieldsResolved = false;
    // Static dynamics instances in FirstPersonRenderGunEvent
    private static Field posAimingDynamics;
    private static Field posRefitOpeningDynamics;
    private static Field posJumpingDynamics;

    // Thread-safe queue for animation triggers: packet thread enqueues, render thread dequeues
    private static final java.util.concurrent.ConcurrentLinkedQueue<Runnable> pendingRunnables = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private TaczEventInjector() {}

    public static void init() {
        if (initialized) return;
        initialized = true;
        try {
            Class<?> taczTimelessApi = Class.forName("com.tacz.guns.api.TimelessAPI");
            taczGetGunDisplay = taczTimelessApi.getMethod("getGunDisplay", ItemStack.class);

            Class<?> gunDisplay = Class.forName("com.tacz.guns.client.resource.GunDisplayInstance");
            taczGetAnimationStateMachine = gunDisplay.getMethod("getAnimationStateMachine");

            Class<?> stateMachine = Class.forName("com.tacz.guns.api.client.animation.statemachine.AnimationStateMachine");
            taczStateMachineTrigger = stateMachine.getMethod("trigger", String.class);
            taczStateMachineIsInitialized = stateMachine.getMethod("isInitialized");
            taczStateMachineSetContext = stateMachine.getMethod("setContext", Class.forName("com.tacz.guns.api.client.animation.statemachine.AnimationStateContext"));
            taczStateMachineInitialize = stateMachine.getMethod("initialize");

            taczPresent = true;
        } catch (Exception e) {
            LOGGER.warn("TACZ not present (animation reflection failed): {}", e.toString());
            taczPresent = false;
        }

        try {
            Class<?> taczTimelessApi = Class.forName("com.tacz.guns.api.TimelessAPI");
            taczGetGunIndex = taczTimelessApi.getMethod("getClientGunIndex", ResourceLocation.class);
            taczGetCommonGunIndex = taczTimelessApi.getMethod("getCommonGunIndex", ResourceLocation.class);
            Class<?> commonGunIndexClass = Class.forName("com.tacz.guns.resource.index.CommonGunIndex");
            taczGetGunData = commonGunIndexClass.getMethod("getGunData");
            taczGunDataClass = Class.forName("com.tacz.guns.resource.pojo.data.gun.GunData");
            taczGetAimTime = taczGunDataClass.getMethod("getAimTime");
        } catch (Exception e) {
            LOGGER.warn("TACZ not present (sound reflection failed): {}", e.toString());
        }
    }

    public static boolean isTaczPresent() {
        init();
        return taczPresent;
    }

    private static int debugCounter = 0;

    public static void handleTaczEvent(ResourceLocation id, FriendlyByteBuf buf) {
        init();
        if (!taczPresent || buf == null) return;

        String path = id.getPath();
        if (debugCounter++ % 20 == 0) {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            net.minecraft.world.entity.player.Player vp = Flashback.getSpectatingPlayer();
            double ex = vp != null ? vp.getX() : 0;
            double ey = vp != null ? vp.getY() : 0;
            double ez = vp != null ? vp.getZ() : 0;
            float xrot = vp != null ? vp.getXRot() : 0;
            float yrot = vp != null ? vp.getYRot() : 0;
            float xrotO = vp != null ? vp.xRotO : 0;
            float yrotO = vp != null ? vp.yRotO : 0;
            boolean empty = vp != null ? vp.getMainHandItem().isEmpty() : true;
            String mainHand = vp != null ? vp.getMainHandItem().getItem().getClass().getSimpleName() : "null";
            String keepItem = "unknown";
            try {
                Class<?> kirClass = Class.forName("com.tacz.guns.api.client.other.KeepingItemRenderer");
                Object renderer = kirClass.getMethod("getRenderer").invoke(null);
                if (renderer != null) {
                    Object item = renderer.getClass().getMethod("getCurrentItem").invoke(renderer);
                    keepItem = item != null ? ((net.minecraft.world.item.ItemStack) item).getItem().getClass().getSimpleName() : "empty";
                } else { keepItem = "no_renderer"; }
            } catch (Exception e) { keepItem = "err:" + e.getMessage(); }
            LOGGER.info("[TACZ-DBG] packet={} entityPos=({},{},{}) xRot={} yRot={} xRotO={} yRotO={} mainHand={}({}) keepItem={} camEntity={} level={}",
                    path, String.format("%.2f", ex), String.format("%.2f", ey), String.format("%.2f", ez),
                    String.format("%.1f", xrot), String.format("%.1f", yrot),
                    String.format("%.1f", xrotO), String.format("%.1f", yrotO),
                    mainHand, empty, keepItem,
                    mc.cameraEntity != null ? mc.cameraEntity.getId() : -1,
                    mc.level != null);
        }

        // Handle aim state packet
        if (path.equals("s2c_gun_aim")) {
            handleAimEvent(buf);
            return;
        }

        // For all other TACZ packets, ensure the aim tick callback is registered.
        // This handles the case where aim state arrives via s2c_update_entity_data
        // instead of a dedicated s2c_gun_aim packet.
        registerAimTickCallbackIfNeeded();

        // Skip s2c_gundraw animation here — forward() sends this packet to the client
        // where TACZ's own ServerMessageGunDraw handler fires GunDrawEvent, which
        // triggers the draw animation via PlayerAnimator. Triggering it here too causes
        // a double-draw. Sound is NOT handled by TACZ's GunDrawEvent, so we still
        // play it below.

        String animInput = mapToAnimationInput(path);
        boolean skipAnimation = path.equals("s2c_gundraw");
        if (animInput == null && !skipAnimation) return;

        int entityId;
        ItemStack gunItem;
        try {
            buf.markReaderIndex();
            entityId = buf.readVarInt();
            gunItem = readGunItemForEvent(buf, path);
            buf.resetReaderIndex();
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to read packet '{}': {}", path, e.toString());
            return;
        }

        if (gunItem == null || gunItem.isEmpty()) {
            LOGGER.warn("TaczEventInjector: gunItem is empty for '{}' (entityId={})", path, entityId);
            return;
        }

        LOGGER.debug("TaczEventInjector: processing '{}' entityId={} gun={}", path, entityId, gunItem);
        if (!skipAnimation) {
            triggerAnimation(gunItem, animInput);
        }

        // Reset positioning state on weapon switch to prevent stale scope/sway interpolation
        if (path.equals("s2c_gundraw")) {
            resetPositioningState();
        }

        // Resolve the shooter and play the sound on the render thread. Entity spawn
        // packets are processed there, so looking entities up from the replay (server)
        // thread can race and miss entities that do exist — and SoundManager should
        // only be used from the render thread anyway. pendingRunnables is drained by
        // the aim tick callback registered above.
        int soundEntityId = entityId;
        ItemStack soundGunItem = gunItem.copy();
        String soundPath = path;
        pendingRunnables.add(() -> {
            if (!Flashback.isInReplay()) return;
            LivingEntity listener = resolveListener(soundEntityId);
            if (listener != null) {
                playSoundForEvent(soundPath, soundGunItem, listener);
            }
        });
    }

    /**
     * Handle the s2c_gun_aim packet during replay.
     * Stores the aim state and registers a tick callback that re-applies it
     * AFTER tickAimingProgress() has run (which would otherwise reset it).
     */
    private static void handleAimEvent(FriendlyByteBuf buf) {
        try {
            buf.markReaderIndex();
            boolean isAiming = buf.readBoolean();
            buf.resetReaderIndex();
            pendingAimState = isAiming;
            lastAimChangeTimestamp = System.currentTimeMillis();
            lastAimState = isAiming;
            registerAimTickCallbackIfNeeded();
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to handle aim event: {}", e.toString());
        }
    }

    /**
     * Register the aim tick callback if not already registered.
     * During replay, there is no s2c_gun_aim packet (aim is C2S only).
     * Instead, the aim state is synced via s2c_update_entity_data packets
     * which update TACZ's SyncedEntityData. We read from there each tick
     * and bridge to LocalPlayerDataHolder for first-person rendering.
     */
    private static void registerAimTickCallbackIfNeeded() {
        if (tickCallbackRegistered) return;
        tickCallbackRegistered = true;

        try {
            resolveSyncedAimKeys();
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to resolve synced aim keys: {}", e.toString());
        }

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) return;

            // Process any queued runnables (animation triggers, etc.) on the render thread
            processPendingRunnables();

            try {
                if (!aimFieldsResolved) {
                    resolveAimFields(client);
                }
                if (aimIsAimingField == null) return;

                // Read aim state from the SPECTATING player entity (not the local player),
                // because during replay the local player holds nothing — the spectating player
                // is the one whose aim state is synced via s2c_update_entity_data packets.
                net.minecraft.world.entity.player.Player viewPlayer = Flashback.getSpectatingPlayer();
                if (viewPlayer == null) return;

                // Reset positioning dynamics when spectating player changes (prevents drift)
                int viewPlayerId = viewPlayer.getId();
                if (viewPlayerId != lastSpectatingPlayerId) {
                    lastSpectatingPlayerId = viewPlayerId;
                    resetPositioningState();
                }

                if (!aimFieldsResolved) return;
                Boolean syncedAiming = readSyncedAimState(viewPlayer);

                // Read aim progress too for diagnostics
                float syncedProgress = -1f;
                if (syncedAimKeysResolved && syncedEntityDataInstance != null && aimingProgressKeyInstance != null) {
                    try {
                        Object pResult = syncedEntityDataGet.invoke(syncedEntityDataInstance, viewPlayer, aimingProgressKeyInstance);
                        if (pResult instanceof Float f) syncedProgress = f;
                        else if (pResult instanceof Double d) syncedProgress = d.floatValue();
                        else if (pResult instanceof Byte b) syncedProgress = (b & 0xFF) / 255f;
                        else if (pResult instanceof Short s) syncedProgress = (s & 0xFFFF) / 255f;
                        else if (pResult instanceof Integer i) syncedProgress = i / 255f;
                    } catch (Exception ignored) {}
                }

                // Read current dataHolder progress for diagnostics
                float currentProgress = -1f;
                boolean currentState = false;
                try {
                    Object gunOp = aimFromLocalPlayer.invoke(null, client.player);
                    if (gunOp != null) {
                        Object dh = aimGetDataHolder.invoke(gunOp);
                        if (dh != null) {
                            currentProgress = aimProgressField.getFloat(dh);
                            currentState = aimIsAimingField.getBoolean(dh);
                        }
                    }
                } catch (Exception ignored) {}

                Boolean state = pendingAimState;
                if (syncedAiming != null) {
                    state = syncedAiming;
                }

                if (state == null) return;

                if (debugCounter++ % 20 == 0) {
                    // Read dynamics state for diagnostics
                    resolvePositioningFields();
                    float aimDynPy = 0f, aimDynPyd = 0f, jumpDynPy = 0f, refitDynPy = 0f;
                    float shootAge = -1f, jumpAge = -1f;
                    float switchViewPy = 0f;
                    try {
                        if (dynamicsFieldsResolved) {
                            if (posAimingDynamics != null) {
                                Object dyn = posAimingDynamics.get(null);
                                if (dyn != null) { aimDynPy = dynPy.getFloat(dyn); aimDynPyd = dynPyd.getFloat(dyn); }
                            }
                            if (posJumpingDynamics != null) {
                                Object dyn = posJumpingDynamics.get(null);
                                if (dyn != null) jumpDynPy = dynPy.getFloat(dyn);
                            }
                            if (posRefitOpeningDynamics != null) {
                                Object dyn = posRefitOpeningDynamics.get(null);
                                if (dyn != null) refitDynPy = dynPy.getFloat(dyn);
                            }
                            if (posSwitchViewDynamics != null) {
                                Object dyn = posSwitchViewDynamics.get(null);
                                if (dyn != null) switchViewPy = dynPy.getFloat(dyn);
                            }
                            long now = System.currentTimeMillis();
                            if (posShootTimeStamp != null) {
                                long ts = posShootTimeStamp.getLong(null);
                                shootAge = ts > 0 ? (now - ts) / 1000f : -1f;
                            }
                            if (posJumpingTimeStamp != null) {
                                long ts = posJumpingTimeStamp.getLong(null);
                                jumpAge = ts > 0 ? (now - ts) / 1000f : -1f;
                            }
                        }
                    } catch (Exception ignored) {}
                    LOGGER.debug("[TACZ-AIM] pending={} synced={} aim={}({}) progress={}(synced={}) aimDyn=({},{}) jumpDyn={} refitDyn={} switchDyn={} shootAge={}s jumpAge={}s gameTick={}",
                            pendingAimState, syncedAiming,
                            currentState, viewPlayer.getId(),
                            String.format("%.3f", currentProgress),
                            String.format("%.3f", syncedProgress),
                            String.format("%.3f", aimDynPy), String.format("%.3f", aimDynPyd),
                            String.format("%.3f", jumpDynPy),
                            String.format("%.3f", refitDynPy),
                            String.format("%.3f", switchViewPy),
                            shootAge < 0 ? "none" : String.format("%.1f", shootAge),
                            jumpAge < 0 ? "none" : String.format("%.1f", jumpAge),
                            client.level != null ? client.level.getGameTime() : -1);
                }

                Object gunOperator = aimFromLocalPlayer.invoke(null, client.player);
                if (gunOperator == null) return;

                Object dataHolder = aimGetDataHolder.invoke(gunOperator);
                if (dataHolder == null) return;

                aimIsAimingField.setBoolean(dataHolder, state);

                // During replay, TACZ's own tickAimingProgress() computes clientAimingProgress
                // using System.currentTimeMillis() deltas which are unreliable in replay.
                // When not aiming, force progress to 0 to prevent drift.
                if (!state) {
                    aimProgressField.setFloat(dataHolder, 0f);
                    aimOldProgressField.set(null, 0f);

                    // Also force the dynamics target to 0 so the SecondOrderDynamics
                    // converges to 0 instead of lingering at the old aim value.
                    resolvePositioningFields();
                    setDynamicsTarget(posAimingDynamics, 0f);
                }
            } catch (Exception e) {
                LOGGER.warn("TaczEventInjector: failed to apply aim state in tick: {}", e.toString());
            }
        });
    }

    /** Resolve reflection handles ONCE and cache them for all subsequent ticks. */
    private static void resolveAimFields(net.minecraft.client.Minecraft mc) {
        try {
            Class<?> gunOperatorClass = Class.forName("com.tacz.guns.api.client.gameplay.IClientPlayerGunOperator");
            aimFromLocalPlayer = gunOperatorClass.getMethod("fromLocalPlayer", mc.player.getClass());
            aimGetDataHolder = gunOperatorClass.getMethod("getDataHolder");

            Object gunOperator = aimFromLocalPlayer.invoke(null, mc.player);
            if (gunOperator == null) return;
            Object dataHolder = aimGetDataHolder.invoke(gunOperator);
            if (dataHolder == null) return;

            aimIsAimingField = dataHolder.getClass().getField("clientIsAiming");
            aimProgressField = dataHolder.getClass().getField("clientAimingProgress");
            aimOldProgressField = Class.forName("com.tacz.guns.client.gameplay.LocalPlayerDataHolder")
                    .getDeclaredField("oldAimingProgress");
            aimOldProgressField.setAccessible(true);
            aimTimestampField = dataHolder.getClass().getField("clientAimingTimestamp");
            aimFieldsResolved = true;
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to resolve aim fields: {}", e.toString());
        }
    }

    /** Resolve TACZ synced entity data keys for IS_AIMING and AIMING_PROGRESS. */
    private static void resolveSyncedAimKeys() {
        try {
            Class<?> syncedEntityDataClass = Class.forName("com.tacz.guns.entity.sync.core.SyncedEntityData");
            syncedEntityDataInstance = syncedEntityDataClass.getMethod("instance").invoke(null);
            // Find get(Entity, SyncedDataKey) by name+parameter count to avoid
            // Class.forName("net.minecraft.world.entity.Entity") which fails
            // in production Fabric due to intermediary class names.
            for (java.lang.reflect.Method m : syncedEntityDataClass.getMethods()) {
                if (m.getName().equals("get") && m.getParameterCount() == 2) {
                    syncedEntityDataGet = m;
                    break;
                }
            }
            if (syncedEntityDataGet == null) {
                throw new NoSuchMethodException("SyncedEntityData.get(Entity, SyncedDataKey)");
            }

            Class<?> modSyncedEntityDataClass = Class.forName("com.tacz.guns.entity.sync.ModSyncedEntityData");
            isAimingKeyInstance = modSyncedEntityDataClass.getField("IS_AIMING_KEY").get(null);
            aimingProgressKeyInstance = modSyncedEntityDataClass.getField("AIMING_PROGRESS_KEY").get(null);
            syncedAimKeysResolved = true;
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to resolve synced aim keys: {}", e.toString());
        }
    }

    /**
     * Read the current aim state from TACZ's synced entity data.
     * Returns true if the entity is aiming, false if not, null if unavailable.
     */
    private static Boolean readSyncedAimState(net.minecraft.world.entity.LivingEntity entity) {
        if (!syncedAimKeysResolved || syncedEntityDataInstance == null || isAimingKeyInstance == null) return null;
        try {
            Object result = syncedEntityDataGet.invoke(syncedEntityDataInstance, entity, isAimingKeyInstance);
            if (result instanceof Boolean b) return b;
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to read synced aim state: {}", e.toString());
        }
        return null;
    }

    /**
     * Resolves the entity a gun sound should be played on.
     *
     * <p>If the shooter isn't spawned on this client (typically because they are far
     * outside entity tracking range), this returns {@code null} so no sound is played —
     * matching vanilla TACZ, whose client-side handlers skip these events entirely.
     * Previously this fell back to the spectated/local player, which played distant
     * shots at the viewer's own position at full volume no matter how far away the
     * shooter actually was. The only fallback kept is for entities that are known to
     * be at the camera (the spectated player or local player themselves), which covers
     * lookup races without misattributing other players' shots.
     */
    private static LivingEntity resolveListener(int entityId) {
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.level != null) {
            var entity = mc.level.getEntity(entityId);
            if (entity instanceof LivingEntity le) return le;
        }
        var spectating = Flashback.getSpectatingPlayer();
        if (spectating != null && spectating.getId() == entityId) return spectating;
        if (mc.player != null && mc.player.getId() == entityId) return mc.player;
        return null;
    }

    private static String mapToAnimationInput(String path) {
        if (path.equals("s2c_gun_shoot"))      return "shoot";
        if (path.equals("s2c_gun_reload"))     return "reload";
        if (path.equals("s2c_gundraw"))        return "draw";
        if (path.equals("s2c_gun_melee"))      return "bayonet_muzzle";
        if (path.equals("s2c_gunfire_select")) return "fire_select";
        if (path.equals("s2c_gunfire"))        return "shoot";
        return null;
    }

    private static ItemStack readGunItemForEvent(FriendlyByteBuf buf, String path) {
        return switch (path) {
            // s2c_gundraw has TWO ItemStacks after entityId: previousGunItem + currentGunItem
            // We skip the previousGunItem and return the currentGunItem
            case "s2c_gundraw" -> {
                buf.readItem(); // skip previousGunItem
                yield buf.readItem(); // return currentGunItem
            }
            // All other gun events have: entityId (already consumed) + single ItemStack
            case "s2c_gun_shoot", "s2c_gun_reload", "s2c_gun_melee",
                 "s2c_gunfire_select", "s2c_gunfire" -> buf.readItem();
            default -> ItemStack.EMPTY;
        };
    }

    private static void triggerAnimation(ItemStack gunItem, String animInput) {
        if (taczGetGunDisplay == null || taczStateMachineTrigger == null) return;
        if (gunItem == null || gunItem.isEmpty()) return;

        // Queue the trigger for execution on the render thread to avoid
        // ConcurrentModificationException when DiscreteTrackArray is being iterated
        // by animationStateMachine.update() on the render thread.
        ItemStack itemCopy = gunItem.copy();
        pendingRunnables.add(() -> doTriggerAnimation(itemCopy, animInput));
    }

    /**
     * Process queued runnables on the render thread.
     * Called from the client tick callback.
     */
    private static void processPendingRunnables() {
        Runnable r;
        while ((r = pendingRunnables.poll()) != null) {
            try { r.run(); } catch (Exception e) { LOGGER.warn("TaczEventInjector: queued runnable failed: {}", e.toString()); }
        }
    }

    private static void doTriggerAnimation(ItemStack gunItem, String animInput) {
        if (taczGetGunDisplay == null || taczStateMachineTrigger == null) return;
        if (gunItem == null || gunItem.isEmpty()) return;

        try {
            Object displayOpt = taczGetGunDisplay.invoke(null, gunItem);
            if (displayOpt == null) return;
            Object display = displayOpt.getClass().getMethod("orElse", Object.class).invoke(displayOpt, (Object) null);
            if (display == null) return;

            Object stateMachine = taczGetAnimationStateMachine.invoke(display);
            if (stateMachine == null) return;

            // Auto-initialize the state machine if it hasn't been initialized yet
            // (packets may arrive before the first render initializes it)
            if (taczStateMachineIsInitialized != null && !(boolean) taczStateMachineIsInitialized.invoke(stateMachine)) {
                ensureStateMachineInitialized(stateMachine, gunItem);
            }

            taczStateMachineTrigger.invoke(stateMachine, animInput);
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to trigger animation '{}': {}", animInput, e.toString());
        }
    }

    private static void ensureStateMachineInitialized(Object stateMachine, ItemStack gunItem) {
        try {
            if (taczStateMachineSetContext == null || taczStateMachineInitialize == null) return;

            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            net.minecraft.world.entity.player.Player player = mc.player;
            if (player == null) return;

            // Create GunAnimationStateContext via reflection
            Class<?> contextClass = Class.forName("com.tacz.guns.client.animation.statemachine.GunAnimationStateContext");
            Object context = contextClass.getDeclaredConstructor().newInstance();
            if (context == null) return;

            // Set fields: currentGunItem, partialTicks
            try {
                java.lang.reflect.Field gunItemField = contextClass.getField("currentGunItem");
                gunItemField.set(context, gunItem);
            } catch (NoSuchFieldException e) {
                // Try alternate names
                for (java.lang.reflect.Field f : contextClass.getDeclaredFields()) {
                    if (f.getType() == ItemStack.class) {
                        f.setAccessible(true);
                        f.set(context, gunItem);
                        break;
                    }
                }
            }

            taczStateMachineSetContext.invoke(stateMachine, context);
            taczStateMachineInitialize.invoke(stateMachine);
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to auto-init state machine: {}", e.toString());
        }
    }

    private static void playSoundForEvent(String path, ItemStack gunItem, LivingEntity player) {
        if (taczGetGunIndex == null || taczGetGunDisplay == null) return;
        if (gunItem == null || gunItem.isEmpty() || player == null) return;

        try {
            // getGunId is an instance method on IGun — get the IGun from the item
            Class<?> taczIGunClass = Class.forName("com.tacz.guns.api.item.IGun");
            Method iGunGetGunId = taczIGunClass.getMethod("getGunId", ItemStack.class);
            Object iGunInstance = taczIGunClass.getMethod("getIGunOrNull", ItemStack.class).invoke(null, gunItem);
            if (iGunInstance == null) return;
            ResourceLocation gunId = (ResourceLocation) iGunGetGunId.invoke(iGunInstance, gunItem);
            if (gunId == null) return;

            // getClientGunIndex returns Optional<ClientGunIndex> — unwrap it
            Object gunIndexOpt = taczGetGunIndex.invoke(null, gunId);
            if (gunIndexOpt == null) return;
            Object gunIndex = gunIndexOpt.getClass().getMethod("orElse", Object.class).invoke(gunIndexOpt, (Object) null);
            if (gunIndex == null) return;

            Class<?> soundPlayManager = Class.forName("com.tacz.guns.client.sound.SoundPlayManager");
            Class<?> livingEntityClass = LivingEntity.class;
            Class<?> gunDisplayInstanceClass = Class.forName("com.tacz.guns.client.resource.GunDisplayInstance");

            Object displayOpt2 = taczGetGunDisplay.invoke(null, gunItem);
            if (displayOpt2 == null) return;
            Object display = displayOpt2.getClass().getMethod("orElse", Object.class).invoke(displayOpt2, (Object) null);
            if (display == null) return;

            switch (path) {
                case "s2c_gun_shoot", "s2c_gunfire" -> {
                    Method getGunData = gunIndex.getClass().getMethod("getGunData");
                    Object gunData = getGunData.invoke(gunIndex);
                    if (gunData == null) return;
                    Method playShootSound = soundPlayManager.getMethod("playShootSound",
                            livingEntityClass, gunDisplayInstanceClass, taczGunDataClass);
                    playShootSound.invoke(null, player, display, gunData);
                }
                case "s2c_gun_reload" -> {
                    Method playReloadSound = soundPlayManager.getMethod("playReloadSound",
                            livingEntityClass, gunDisplayInstanceClass, boolean.class);
                    playReloadSound.invoke(null, player, display, false);
                }
                case "s2c_gundraw" -> {
                    Method playDrawSound = soundPlayManager.getMethod("playDrawSound",
                            livingEntityClass, gunDisplayInstanceClass);
                    playDrawSound.invoke(null, player, display);
                }
                case "s2c_gun_melee" -> {
                    Method playMeleeSound = soundPlayManager.getMethod("playMeleeBayonetSound",
                            livingEntityClass, gunDisplayInstanceClass);
                    playMeleeSound.invoke(null, player, display);
                }
                case "s2c_gunfire_select" -> {
                    Method playFireSelectSound = soundPlayManager.getMethod("playFireSelectSound",
                            livingEntityClass, gunDisplayInstanceClass);
                    playFireSelectSound.invoke(null, player, display);
                }
            }
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to play sound for event '{}': {}", path, e.toString());
        }
    }

    private static void resetPositioningState() {
        resolvePositioningFields();
        try {
            if (posCurrentViewIndex != null) posCurrentViewIndex.set(null, -1);
            if (posOldViewIndex != null) posOldViewIndex.set(null, 0f);
            if (posOldAimingViewMatrix != null) posOldAimingViewMatrix.set(null, null);
            if (posSwitchViewDynamics != null) posSwitchViewDynamics.set(null, null);
            if (posShootTimeStamp != null) posShootTimeStamp.set(null, -1L);
            if (posJumpingSwayProgress != null) posJumpingSwayProgress.set(null, 0f);
            if (posJumpingTimeStamp != null) posJumpingTimeStamp.set(null, -1L);
            if (posLastOnGround != null) posLastOnGround.set(null, false);
            resetDynamicsField(posAimingDynamics);
            resetDynamicsField(posRefitOpeningDynamics);
            resetDynamicsField(posJumpingDynamics);
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to reset positioning state: {}", e.toString());
        }
    }

    private static void resetDynamicsField(Field dynamicsField) {
        if (!dynamicsFieldsResolved || dynamicsField == null) return;
        try {
            Object dynamics = dynamicsField.get(null);
            if (dynamics == null) return;
            dynPy.set(dynamics, 0f);
            dynPyd.set(dynamics, 0f);
            dynPx.set(dynamics, 0f);
            dynTarget.set(dynamics, 0f);
        } catch (Exception e) {
            // Silently ignore - field may not exist in this TACZ version
        }
    }

    private static void setDynamicsTarget(Field dynamicsField, float target) {
        if (!dynamicsFieldsResolved || dynamicsField == null) return;
        try {
            Object dynamics = dynamicsField.get(null);
            if (dynamics == null) return;
            dynTarget.set(dynamics, target);
        } catch (Exception e) {
            // Silently ignore
        }
    }

    /**
     * Lightly settle the aiming dynamics when aim has been inactive for a while.
     * Unlike resetPositioningState() which resets everything (causing a snap),
     * this just dampens the velocity to prevent slow drift.
     */
    private static void settleAimingDynamics() {
        resolvePositioningFields();
        if (!dynamicsFieldsResolved || posAimingDynamics == null) return;
        try {
            Object dynamics = posAimingDynamics.get(null);
            if (dynamics == null) return;
            float py = dynPy.getFloat(dynamics);
            float pyd = dynPyd.getFloat(dynamics);
            // If the dynamics are nearly settled (close to 0 with low velocity), snap to 0
            if (Math.abs(py) < 0.05f && Math.abs(pyd) < 0.1f) {
                dynPy.set(dynamics, 0f);
                dynPyd.set(dynamics, 0f);
                dynPx.set(dynamics, 0f);
                dynTarget.set(dynamics, 0f);
            }
        } catch (Exception e) {
            // Silently ignore
        }
    }

    private static void resolvePositioningFields() {
        if (positioningFieldsResolved) return;
        positioningFieldsResolved = true;
        try {
            Class<?> fprgClass = Class.forName("com.tacz.guns.client.event.FirstPersonRenderGunEvent");
            posCurrentViewIndex = fprgClass.getDeclaredField("currentViewIndex");
            posCurrentViewIndex.setAccessible(true);
            posOldViewIndex = fprgClass.getDeclaredField("oldViewIndex");
            posOldViewIndex.setAccessible(true);
            posOldAimingViewMatrix = fprgClass.getDeclaredField("oldAimingViewMatrix");
            posOldAimingViewMatrix.setAccessible(true);
            posSwitchViewDynamics = fprgClass.getDeclaredField("SWITCH_VIEW_DYNAMICS");
            posSwitchViewDynamics.setAccessible(true);
            posShootTimeStamp = fprgClass.getDeclaredField("shootTimeStamp");
            posShootTimeStamp.setAccessible(true);
            posJumpingSwayProgress = fprgClass.getDeclaredField("jumpingSwayProgress");
            posJumpingSwayProgress.setAccessible(true);
            posJumpingTimeStamp = fprgClass.getDeclaredField("jumpingTimeStamp");
            posJumpingTimeStamp.setAccessible(true);
            posLastOnGround = fprgClass.getDeclaredField("lastOnGround");
            posLastOnGround.setAccessible(true);
            posAimingDynamics = fprgClass.getDeclaredField("AIMING_DYNAMICS");
            posAimingDynamics.setAccessible(true);
            posRefitOpeningDynamics = fprgClass.getDeclaredField("REFIT_OPENING_DYNAMICS");
            posRefitOpeningDynamics.setAccessible(true);
            posJumpingDynamics = fprgClass.getDeclaredField("JUMPING_DYNAMICS");
            posJumpingDynamics.setAccessible(true);
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to resolve positioning fields: {}", e.toString());
        }
        try {
            Class<?> dynClass = Class.forName("com.tacz.guns.util.math.SecondOrderDynamics");
            dynPy = dynClass.getDeclaredField("py");
            dynPy.setAccessible(true);
            dynPyd = dynClass.getDeclaredField("pyd");
            dynPyd.setAccessible(true);
            dynPx = dynClass.getDeclaredField("px");
            dynPx.setAccessible(true);
            dynTarget = dynClass.getDeclaredField("target");
            dynTarget.setAccessible(true);
            dynamicsFieldsResolved = true;
        } catch (Exception e) {
            LOGGER.warn("TaczEventInjector: failed to resolve SecondOrderDynamics fields: {}", e.toString());
        }
    }
}