package com.example.auratrainer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.MathHelper;
import net.minecraft.util.Vec3;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

public class AuraTrainer {
    private static final long LOG_PERIOD_NANOS = 5_000_000_000L;
    private static final Logger LOGGER = LogManager.getLogger("AuraTrainer");

    private final Minecraft mc = Minecraft.getMinecraft();

    // Три независимых таймера: смена цели (мс), поворот (тики), CPS (нс).
    private final TargetSwitcher<EntityLivingBase> switcher = new TargetSwitcher<EntityLivingBase>();
    private final RotationGate rotationGate = new RotationGate();
    private final CpsScheduler cpsScheduler = new CpsScheduler(new Random());
    final AttackStats stats = new AttackStats();

    /** {yaw, pitch} для текущей попытки или null */
    private volatile float[] offset;
    private float attemptProgress;
    private long clientTick;
    private long nextLogNanos;
    private long loggedAttacks;

    public EntityLivingBase getTarget() {
        return switcher.get();
    }

    public void toggle() {
        if (mc.thePlayer == null || mc.theWorld == null) {
            return;
        }
        if (AuraConfig.enabled) {
            disable();
        } else {
            // Клиентский мод: работает и в одиночном мире, и при подключении к серверу.
            stats.reset();
            loggedAttacks = 0L;
            AuraConfig.enabled = true;
        }
    }

    private void disable() {
        AuraConfig.enabled = false;
        reset();
    }

    private void reset() {
        switcher.reset();
        rotationGate.reset();
        cpsScheduler.reset();
        offset = null;
        attemptProgress = 0.0F;
    }

    private boolean canRun(EntityPlayerSP player) {
        return AuraConfig.enabled && player != null && mc.theWorld != null
                && !player.isSpectator() && !player.isDead && player.getHealth() > 0.0F;
    }

    /** Раз в тик (20 Гц): выбор цели и поворот камеры. Удары здесь не выполняются. */
    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        EntityPlayerSP player = mc.thePlayer;
        if (!canRun(player)) {
            reset();
            return;
        }
        if (mc.currentScreen != null) {
            return;
        }

        clientTick++;
        long now = System.nanoTime();
        updateTarget(player, now);
        logDiagnostics(now);

        EntityLivingBase target = switcher.get();
        if (target == null) {
            return;
        }

        attemptProgress += AuraConfig.CPS.get() / 20.0F;
        if (attemptProgress >= 1.0F) {
            attemptProgress -= 1.0F;
            applyRandomOffset();
        }

        double aimError = aimAt(player, target);
        Vec3 from = player.getPositionEyes(1.0F);
        Vec3 to = target.getPositionEyes(1.0F);
        rotationGate.update(clientTick, to.xCoord - from.xCoord, to.yCoord - from.yCoord,
                to.zCoord - from.zCoord, aimError);
    }

    /**
     * Раз в кадр: удары по CPS. Тики идут каждые 50 мс и не могут дать интервал
     * 76.9 или 66.7 мс; кадры идут чаще. Вызывается в клиентском потоке.
     */
    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        EntityPlayerSP player = mc.thePlayer;
        if (!canRun(player)) {
            return;
        }
        float cps = AuraConfig.CPS.get();
        boolean inconsistent = AuraConfig.inconsistentCps;
        stats.configure(cps, inconsistent);

        AttackStats.Block block = checkAttack(player);
        if (block != AttackStats.Block.NONE) {
            stats.blocked(block);
            return;
        }
        long now = System.nanoTime();
        if (cpsScheduler.poll(now, cps, inconsistent)) {
            // В 1.8.9 у атаки нет кулдауна: вызов сразу отправляет пакет.
            mc.playerController.attackEntity(player, switcher.get());
            player.swingItem();
            stats.attack(now);
        }
    }

    /** Можно ли бить прямо сейчас (без учёта CPS). */
    private AttackStats.Block checkAttack(EntityPlayerSP player) {
        if (mc.currentScreen != null || mc.playerController == null) {
            return AttackStats.Block.SCREEN_OPEN;
        }
        EntityLivingBase target = switcher.get();
        if (target == null) {
            return AttackStats.Block.NO_TARGET;
        }
        // Повторная проверка: между тиками цель могли добавить в друзья.
        if (!isValidTarget(player, target)) {
            return AttackStats.Block.TARGET_INVALID;
        }
        if (!rotationGate.isReady(clientTick)) {
            return AttackStats.Block.ROTATION_WAIT;
        }
        return AttackStats.Block.NONE;
    }

    private void updateTarget(EntityPlayerSP player, long now) {
        EntityLivingBase current = switcher.get();
        boolean valid = isValidTarget(player, current);
        EntityLivingBase closest = findTarget(player);
        if (switcher.update(now,
                valid, valid ? player.getDistanceToEntity(current) : 0.0D,
                closest, closest == null ? 0.0D : player.getDistanceToEntity(closest))) {
            rotationGate.onTargetChanged(clientTick);
        }
    }

    /** Единственное правило «кого можно атаковать»: для выбора и для удара. */
    private boolean isValidTarget(EntityPlayerSP player, Entity entity) {
        // Player-only targeting: mobs and all other living entities are ignored.
        if (!(entity instanceof EntityPlayer) || entity == player) {
            return false;
        }
        EntityPlayer other = (EntityPlayer) entity;
        return !other.isDead && other.getHealth() > 0.0F
                && mc.theWorld.getEntityByID(other.getEntityId()) == other
                && player.getDistanceToEntity(other) <= AuraConfig.RANGE.get()
                && !FriendManager.containsPlayer(other);
    }

    private EntityLivingBase findTarget(EntityPlayerSP player) {
        double bestDistanceSq = Double.MAX_VALUE;
        EntityLivingBase best = null;
        for (Entity entity : mc.theWorld.loadedEntityList) {
            if (!isValidTarget(player, entity)) {
                continue;
            }
            double distanceSq = player.getDistanceSqToEntity(entity);
            if (distanceSq < bestDistanceSq) {
                bestDistanceSq = distanceSq;
                best = (EntityLivingBase) entity;
            }
        }
        return best;
    }

    private void logDiagnostics(long now) {
        if (now - nextLogNanos < 0L || stats.totalAttacks() == loggedAttacks) {
            return;
        }
        nextLogNanos = now + LOG_PERIOD_NANOS;
        loggedAttacks = stats.totalAttacks();
        LOGGER.info("Set CPS {} ({}). {}. {}. {}", AuraConfig.CPS.format(),
                AuraConfig.inconsistentCps ? "Inconsistent" : "Stable",
                stats.cpsLine(), stats.intervalLine(), stats.blockLine());
    }

    private void applyRandomOffset() {
        offset = null;
        float chance = AuraConfig.MISS_CHANCE.get();
        if (chance <= 0.0F) {
            return;
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (random.nextDouble() >= chance / 100.0D) {
            return;
        }
        float yaw = (float) (random.nextDouble() * 2.0D - 1.0D) * AuraConfig.YAW_OFFSET.get();
        float pitch = (float) (random.nextDouble() * 2.0D - 1.0D) * AuraConfig.PITCH_OFFSET.get();
        offset = new float[]{yaw, pitch};
    }

    /** Поворачивает камеру; возвращает, сколько градусов ещё осталось до цели. */
    private double aimAt(EntityPlayerSP player, EntityLivingBase entity) {
        Vec3 from = player.getPositionEyes(1.0F);
        Vec3 to = entity.getPositionEyes(1.0F);
        double dx = to.xCoord - from.xCoord;
        double dy = to.yCoord - from.yCoord;
        double dz = to.zCoord - from.zCoord;

        float targetYaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90.0F;
        float targetPitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        float exactYaw = targetYaw;
        float exactPitch = targetPitch;

        float[] current = offset;
        if (current != null) {
            targetYaw += current[0];
            targetPitch += current[1];
        }
        targetPitch = MathHelper.clamp_float(targetPitch, -90.0F, 90.0F);

        float maxYaw = AuraConfig.MAX_YAW_STEP.get();
        float maxPitch = AuraConfig.MAX_PITCH_STEP.get();
        float deltaYaw = MathHelper.clamp_float(
                MathHelper.wrapAngleTo180_float(targetYaw - player.rotationYaw), -maxYaw, maxYaw);
        float deltaPitch = MathHelper.clamp_float(targetPitch - player.rotationPitch, -maxPitch, maxPitch);

        float smoothing = AuraConfig.SMOOTHING.get();
        player.rotationYaw += deltaYaw * smoothing;
        player.rotationPitch = MathHelper.clamp_float(
                player.rotationPitch + deltaPitch * smoothing, -90.0F, 90.0F);

        double yawError = MathHelper.wrapAngleTo180_float(exactYaw - player.rotationYaw);
        double pitchError = exactPitch - player.rotationPitch;
        return Math.sqrt(yawError * yawError + pitchError * pitchError);
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        // Только клиентский мир: сервер сам выгружает измерения во время игры
        if (event.world.isRemote) {
            disable();
        }
    }

    @SubscribeEvent
    public void onDisconnect(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
        // Приходит из сетевого потока: только флаг, состояние сбросит клиентский тик.
        AuraConfig.enabled = false;
    }
}
