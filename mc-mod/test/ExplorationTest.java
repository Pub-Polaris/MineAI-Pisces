import com.dshmc.brain.Exploration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;

/** Exploration（T2 探索记忆）单测：区块去重 / 路标环形 / JSON v1 往返 / 坏文件恢复。 */
public final class ExplorationTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("exploration-test-");
        try {
            run(tmp);
        } finally {
            cleanup(tmp);
            System.out.println("Exploration: " + pass + " passed / " + fail + " failed");
            if (fail > 0) System.exit(1);
        }
    }

    private static void run(Path tmp) throws Exception {
        Exploration e = Exploration.get();
        Path missing = tmp.resolve("missing").resolve("exploration.json");

        /* ---------- 空状态 / 单例 ---------- */
        Exploration got = Exploration.load(missing);
        t("get() 是单例", got == Exploration.get(), "load != get");
        t("上限常量 16", Exploration.MAX_WAYPOINTS == 16,
                String.valueOf(Exploration.MAX_WAYPOINTS));
        t("文件不存在 -> visitedCount 0", e.visitedCount() == 0,
                String.valueOf(e.visitedCount()));
        t("文件不存在 -> 没路标", e.recentWaypoints(8).isEmpty(),
                String.valueOf(e.recentWaypoints(8)));

        /* ---------- chunkKey / 区块去重 ---------- */
        t("chunkKey 相邻不撞", Exploration.chunkKey(0, 0) != Exploration.chunkKey(0, 1),
                Exploration.chunkKey(0, 0) + " / " + Exploration.chunkKey(0, 1));
        t("chunkKey 跨轴不撞", Exploration.chunkKey(1, 0) != Exploration.chunkKey(0, 1),
                Exploration.chunkKey(1, 0) + " / " + Exploration.chunkKey(0, 1));
        t("chunkKey 负数不撞", Exploration.chunkKey(-1, -1) != Exploration.chunkKey(1, 1),
                Exploration.chunkKey(-1, -1) + " / " + Exploration.chunkKey(1, 1));
        t("chunkKey 稳定", Exploration.chunkKey(-3, 7) == Exploration.chunkKey(-3, 7),
                String.valueOf(Exploration.chunkKey(-3, 7)));
        t("未访问区块 false", !e.isVisited(0, 0), "isVisited(0,0)=true");

        e.noteChunk(0, 0);
        e.noteChunk(0, 0);
        t("重复记同一区块去重", e.visitedCount() == 1, String.valueOf(e.visitedCount()));
        t("去重后仍算访问过", e.isVisited(0, 0), "isVisited(0,0)=false");
        e.noteChunk(-2, 5);
        e.noteChunk(3, 4);
        t("不同区块各记一次", e.visitedCount() == 3, String.valueOf(e.visitedCount()));
        t("负坐标区块可见", e.isVisited(-2, 5), "isVisited(-2,5)=false");

        /* ---------- visitedSample ---------- */
        t("visitedSample(0) 空", e.visitedSample(0).isEmpty(),
                String.valueOf(e.visitedSample(0)));
        t("visitedSample(2) 两条", e.visitedSample(2).size() == 2,
                String.valueOf(e.visitedSample(2).size()));
        t("visitedSample 超量返回全部", e.visitedSample(99).size() == 3,
                String.valueOf(e.visitedSample(99).size()));
        List<Long> sample = e.visitedSample(99);
        t("visitedSample 不重复", new HashSet<>(sample).size() == sample.size(),
                String.valueOf(sample));
        t("visitedSample 含 chunkKey", sample.contains(Exploration.chunkKey(0, 0))
                        && sample.contains(Exploration.chunkKey(-2, 5))
                        && sample.contains(Exploration.chunkKey(3, 4)),
                String.valueOf(sample));

        /* ---------- 路标：格式 / 顺序 ---------- */
        e.noteWaypoint(1, 2, "a");
        e.noteWaypoint(3, 4, "b");
        e.noteWaypoint(5, 6, "c");
        List<String> w3 = e.recentWaypoints(3);
        t("路标格式 name@x,z", w3.size() == 3 && "a@1,2".equals(w3.get(0)),
                String.valueOf(w3));
        t("路标从旧到新", w3.equals(List.of("a@1,2", "b@3,4", "c@5,6")),
                String.valueOf(w3));
        t("recentWaypoints(2) 取最近两条",
                e.recentWaypoints(2).equals(List.of("b@3,4", "c@5,6")),
                String.valueOf(e.recentWaypoints(2)));
        t("recentWaypoints(0) 空", e.recentWaypoints(0).isEmpty(),
                String.valueOf(e.recentWaypoints(0)));
        t("recentWaypoints 负数空", e.recentWaypoints(-1).isEmpty(),
                String.valueOf(e.recentWaypoints(-1)));

        /* ---------- 路标：环形上限 16 ---------- */
        for (int k = 3; k < 20; k++) e.noteWaypoint(k, k + 1, "w" + k);
        List<String> ring = e.recentWaypoints(99);
        t("路标环形上限 16", ring.size() == 16, String.valueOf(ring.size()));
        t("环形淘汰最旧", ring.get(0).equals("w4@4,5"), ring.get(0));
        t("环形最新在末尾", ring.get(15).equals("w19@19,20"), ring.get(15));

        /* ---------- save / load 往返 ---------- */
        Path dir = tmp.resolve("nested").resolve("dshmc");
        Path file = dir.resolve("exploration.json");
        e.save(file);
        t("save 自动建父目录", Files.isRegularFile(file), "不存在 " + file);
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        t("落盘是 JSON v1", raw.startsWith("{\"v\":1,"),
                raw.substring(0, Math.min(40, raw.length())));
        t("落盘含 waypoints 字段", raw.contains("\"waypoints\":["),
                raw.substring(0, Math.min(40, raw.length())));

        Exploration reloaded = Exploration.load(file);
        t("load 返回单例", reloaded == Exploration.get(), "load != get()");
        t("往返 visitedCount 一致", reloaded.visitedCount() == 3,
                String.valueOf(reloaded.visitedCount()));
        t("往返 区块顺序一致",
                reloaded.visitedSample(99).equals(List.of(Exploration.chunkKey(0, 0),
                        Exploration.chunkKey(-2, 5), Exploration.chunkKey(3, 4))),
                String.valueOf(reloaded.visitedSample(99)));
        t("往返 路标一致", reloaded.recentWaypoints(99).equals(ring),
                String.valueOf(reloaded.recentWaypoints(99)));
        t("往返 isVisited 可见", reloaded.isVisited(3, 4), "isVisited(3,4)=false");

        /* ---------- 手写 JSON（外部写入）也能读 ---------- */
        Path manual = tmp.resolve("manual").resolve("exploration.json");
        Files.createDirectories(manual.getParent());
        Files.writeString(manual, "{\"v\":1,\"chunks\":[" + Exploration.chunkKey(3, 4) + "],"
                + "\"waypoints\":[{\"x\":7,\"z\":8,\"name\":\"home\",\"t\":42}]}",
                StandardCharsets.UTF_8);
        Exploration.load(manual);
        t("手写 JSON 可读区块", e.visitedCount() == 1 && e.isVisited(3, 4),
                String.valueOf(e.visitedCount()));
        t("手写 JSON 可读路标", e.recentWaypoints(5).equals(List.of("home@7,8")),
                String.valueOf(e.recentWaypoints(5)));

        /* ---------- 文件不存在 -> 清空（状态替换） ---------- */
        Exploration.load(missing);
        t("再 load 缺失文件会清空状态",
                e.visitedCount() == 0 && e.recentWaypoints(9).isEmpty(),
                e.visitedCount() + " / " + e.recentWaypoints(9));

        /* ---------- 坏 JSON：空状态 + 改名 .bad-<millis> ---------- */
        Path bad = tmp.resolve("bad").resolve("exploration.json");
        Files.createDirectories(bad.getParent());
        Files.writeString(bad, "{\"v\":1,\"chunks\":[1,2", StandardCharsets.UTF_8);
        boolean threw = false;
        try {
            Exploration.load(bad);
        } catch (Throwable x) {
            threw = true;
        }
        t("坏 JSON 不抛异常", !threw, "抛了异常");
        t("坏 JSON -> 空状态", e.visitedCount() == 0 && e.recentWaypoints(9).isEmpty(),
                e.visitedCount() + " / " + e.recentWaypoints(9));
        t("坏文件已移走", !Files.exists(bad), "原文件还在");
        t("留下 .bad-<millis> 文件", countBad(bad.getParent()) == 1,
                String.valueOf(countBad(bad.getParent())));

        Path bad2 = tmp.resolve("bad2").resolve("exploration.json");
        Files.createDirectories(bad2.getParent());
        Files.writeString(bad2, "not json at all", StandardCharsets.UTF_8);
        Exploration.load(bad2);
        t("非 JSON 文本 -> 空状态", e.visitedCount() == 0,
                String.valueOf(e.visitedCount()));
        t("非 JSON 文本已改名", !Files.exists(bad2) && countBad(bad2.getParent()) == 1,
                String.valueOf(countBad(bad2.getParent())));

        Path bad3 = tmp.resolve("bad3").resolve("exploration.json");
        Files.createDirectories(bad3.getParent());
        Files.writeString(bad3, "{\"v\":2,\"chunks\":[],\"waypoints\":[]}",
                StandardCharsets.UTF_8);
        Exploration.load(bad3);
        t("版本 v2 视为坏文件", e.visitedCount() == 0 && !Files.exists(bad3),
                String.valueOf(e.visitedCount()));

        /* ---------- 空名字回落 ---------- */
        e.noteWaypoint(9, 9, "  ");
        t("空名字回落 waypoint", e.recentWaypoints(1).equals(List.of("waypoint@9,9")),
                String.valueOf(e.recentWaypoints(1)));

        /* ---------- 名字里的 JSON 特殊字符可往返 ---------- */
        Exploration.load(missing);
        e.noteWaypoint(1, 2, "a\"b\\c");
        Path esc = tmp.resolve("esc").resolve("exploration.json");
        e.save(esc);
        Exploration.load(esc);
        t("名字含引号/反斜杠可往返",
                e.recentWaypoints(1).equals(List.of("a\"b\\c@1,2")),
                String.valueOf(e.recentWaypoints(1)));
    }

    private static long countBad(Path dir) throws Exception {
        try (Stream<Path> st = Files.list(dir)) {
            return st.filter(p -> p.getFileName().toString().startsWith("exploration.json.bad-"))
                    .count();
        }
    }

    private static void cleanup(Path root) {
        try (Stream<Path> st = Files.walk(root)) {
            st.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // 临时目录清理失败不影响测试结论
                }
            });
        } catch (Exception ignored) {
            // 同上
        }
    }

    private static void t(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("    FAIL " + name + "  (got " + detail + ")");
        }
    }

    private ExplorationTest() {}
}
