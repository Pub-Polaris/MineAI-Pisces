package com.dshmc.server;

import com.dshmc.bridge.Log;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 前方墙面探针（用户方案，独立逻辑线程）：
 *
 * 每 150ms 在**服务端线程**采两份快照：
 *   · 3×3×(2n+1) 的方块区域（focused，用于高度判断，n 默认 3，向上/向下各 n 格）；
 *   · 头部的 16 条射线，每条延伸 16 格（每 0.5 格采一次）。
 * 然后把快照丢给**独立 daemon 线程**做计算（不碰世界，只读快照），算：
 *   · 哪些射线命中实心方块（反射）；
 *   · 朝向 ±45° 的"正面射线组"有几条命中；
 *   · 命中墙体的高度（从命中格向上数到空气）。
 *
 * 判定：正面 ≥5 条射线命中 → 认为面前是墙；墙高 ≥2 → 需要绕行/垫高。
 *
 * 🔴 世界读取绝不能在非服务端线程做（Minecraft 世界不是线程安全的）：
 *    所以"采样"在主线程、"计算"在 worker，worker 只读 int/byte 快照。
 */
public final class WallProbe {

    private WallProbe() {}

    private static final WallProbe INSTANCE = new WallProbe();

    public static WallProbe get() {
        return INSTANCE;
    }

    /** 垂直探测半高：脚部上下各 n 格（3×3×(2n+1)） */
    public static final int N = 3;
    private static final int RAYS = 16;
    private static final int RAY_LEN = 16;
    private static final double RAY_STEP = 0.5;
    private static final int RAY_SAMPLES = (int) (RAY_LEN / RAY_STEP) + 1;
    private static final long INTERVAL_MS = 150;

    public record Result(int frontHits, int totalHits, boolean wallAhead, int wallHeight,
                         double nearestDist, int[] hitDist, long at) {}

    private final AtomicReference<Result> latest = new AtomicReference<>(
            new Result(0, 0, false, 0, -1, new int[RAYS], 0));
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dshmc-wallprobe");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean busy = false;
    private long lastAt = 0;
    private boolean force = false;

    public Result result() {
        return latest.get();
    }

    public boolean wallAhead() {
        Result r = latest.get();
        return r.wallAhead();
    }

    public int wallHeight() {
        return latest.get().wallHeight();
    }

    /** 自检用：下一次 tick 一定采样（不等 150ms） */
    public void forceNext() {
        force = true;
    }

    /** 每 tick 由 FakePlayer 调（内部自己节流 150ms；采样在调用线程=服务端线程） */
    public void tick(ServerPlayer p) {
        if (p == null) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastAt < INTERVAL_MS) return;
        if (busy) return;
        force = false;
        lastAt = now;
        busy = true;
        try {
            ServerLevel level = (ServerLevel) p.level();
            BlockPos feet = p.blockPosition();
            // 1) 3×3×(2n+1) 区域（byte: 0 空气 / 1 实心 / 2 水 / 3 其他）
            int h = 2 * N + 1;
            byte[] region = new byte[3 * h * 3];
            int idx = 0;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -N; dy <= N; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        region[idx++] = classify(ServerActions.idAt(level,
                                feet.offset(dx, dy, dz)));
                    }
                }
            }
            // 2) 头部 16 条射线（每 0.5 格采一个点，最多 16 格）
            double eyeY = p.getY() + 1.62;
            double baseYaw = p.getYRot();
            byte[] raySamples = new byte[RAYS * RAY_SAMPLES];
            for (int r = 0; r < RAYS; r++) {
                // 16 条均匀铺在正前方 ±60° 扇形里（不是全 360°）
                double ang = Math.toRadians(baseYaw - 60 + 120.0 * r / (RAYS - 1));
                double dx = -Math.sin(ang);
                double dz = Math.cos(ang);
                for (int s = 0; s < RAY_SAMPLES; s++) {
                    double dist = s * RAY_STEP;
                    BlockPos pos = BlockPos.containing(p.getX() + dx * dist, eyeY,
                            p.getZ() + dz * dist);
                    raySamples[r * RAY_SAMPLES + s] = classify(ServerActions.idAt(level, pos));
                }
            }
            byte[] ahead = new byte[3 * 6];
            double fdx = -Math.sin(Math.toRadians(baseYaw));
            double fdz = Math.cos(Math.toRadians(baseYaw));
            int ai = 0;
            for (int dist : new int[]{2, 4, 6}) {
                for (int dy = -1; dy <= 4; dy++) {
                    BlockPos pos = BlockPos.containing(p.getX() + fdx * dist,
                            feet.getY() + dy, p.getZ() + fdz * dist);
                    ahead[ai++] = classify(ServerActions.idAt(level, pos));
                }
            }
            final double yaw = baseYaw;
            final int feetY = feet.getY();
            worker.submit(() -> {
                try {
                    latest.set(compute(yaw, feetY, region, raySamples, ahead));
                } catch (Throwable t) {
                    Log.warn("[WALL] 计算失败：" + t);
                } finally {
                    busy = false;
                }
            });
        } catch (Throwable t) {
            busy = false;
            Log.warn("[WALL] 采样失败：" + t);
        }
    }

    private static Result compute(double yaw, int feetY, byte[] region, byte[] rays,
                                  byte[] ahead) {
        int[] hitDist = new int[RAYS];
        java.util.Arrays.fill(hitDist, -1);
        int frontHits = 0;
        int totalHits = 0;
        int minDist = Integer.MAX_VALUE;
        int nearestHitY = feetY;
        for (int r = 0; r < RAYS; r++) {
            double rayYaw = yaw + 360.0 * r / RAYS;
            for (int s = 1; s < RAY_SAMPLES; s++) {
                if (rays[r * RAY_SAMPLES + s] != 1) continue;
                int dist = s;   // 单位是 0.5 格
                hitDist[r] = dist;
                totalHits++;
                // 16 条都在正前方扇形里：命中就算"正面反射"
                frontHits++;
                if (dist < minDist) minDist = dist;
                break;
            }
        }
        int wallHeight = 0;
        if (frontHits >= 5 && ahead != null) {
            // 正前方 2/4/6 格处各采了一条 -1..4 的垂直条带：取"从脚部起连续实心"的最大高度
            for (int col = 0; col < 3; col++) {
                int run = 0;
                for (int i = 0; i < 6; i++) {
                    int dyy = -1 + i;
                    if (dyy < 0) continue;                 // 只看脚部及以上
                    int bi = col * 6 + i;
                    if (bi < ahead.length && ahead[bi] == 1) run++;
                    else break;
                }
                wallHeight = Math.max(wallHeight, run);
            }
        }
        return new Result(frontHits, totalHits, frontHits >= 5, wallHeight,
                minDist == Integer.MAX_VALUE ? -1 : minDist * RAY_STEP, hitDist,
                System.currentTimeMillis());
    }

    private static int index(int dx, int dy, int dz) {
        int h = 2 * N + 1;
        if (dx < -1 || dx > 1 || dz < -1 || dz > 1 || dy < -N || dy > N) return -1;
        int xi = dx + 1;
        int yi = dy + N;
        int zi = dz + 1;
        return (xi * h + yi) * 3 + zi;
    }

    private static byte classify(String id) {
        if (id == null) return 1;
        return switch (id) {
            case "air", "cave_air", "void_air" -> 0;
            case "water", "lava" -> 2;
            default -> 1;
        };
    }

    public String status() {
        Result r = latest.get();
        return "probe front=" + r.frontHits() + "/16 total=" + r.totalHits()
                + " wall=" + (r.wallAhead() ? "yes" : "no")
                + " height=" + r.wallHeight()
                + " nearest=" + (r.nearestDist() < 0 ? "-" : String.format("%.1f", r.nearestDist()))
                + " @" + r.at();
    }
}
