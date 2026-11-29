import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 热重载 agent —— 改完代码不用重启游戏。
 *
 * 为什么自己写：
 *   Remold / JBR 解决的是**结构性变更**（加字段、改继承、mixin 重织入）。
 *   我们的改动绝大多数是方法体，原版 HotSpot 的 JVMTI redefineClasses 本来就支持 ——
 *   缺的只是一个触发它的东西。为了这点需求去换 JDK 不划算。
 *
 * 用法：
 *   -javaagent:hotswap-agent.jar=<类文件目录>
 *   配合 -XX:+AllowRedefinitionToAddDeleteMethods（允许新增/删除方法）
 *
 * 工作方式：每 400ms 扫一遍目录，发现 .class 变了就读新字节码 → redefineClasses。
 *
 * 🔴 必须用 getAllLoadedClasses() 按**类名**找，不能用 Class.forName：
 *    Minecraft 的 mod 类由 ModLauncher 的 TransformingClassLoader 加载，
 *    agent 自己的加载器看不见它们，forName 会 NoClassDefFoundError。
 *
 * 覆盖范围：
 *   ✅ 改方法体
 *   ✅ 加/删方法（要开 AllowRedefinitionToAddDeleteMethods）
 *   ❌ 加字段、改父类/接口、改字段类型 —— 会抛异常并提示重启
 */
public final class HotSwapAgent {

    /** 目录根 */
    private static Path root;
    /** 文件的 修改时间+大小，用来判断"变了没有" */
    private static final Map<String, Long> SEEN = new HashMap<>();
    /** 上一轮定义失败的类，下一轮再试（比如当时还没加载） */
    private static final Map<String, Long> RETRY = new HashMap<>();

    private static Instrumentation inst;

    public static void premain(String args, Instrumentation instrumentation) {
        inst = instrumentation;
        if (args == null || args.isBlank()) {
            System.out.println("[hotswap] 没给目录参数，禁用");
            return;
        }
        root = Paths.get(args.trim());
        if (!Files.isDirectory(root)) {
            System.out.println("[hotswap] 目录不存在: " + root + "，禁用");
            return;
        }
        System.out.println("[hotswap] 已启动，监视 " + root.toAbsolutePath() + "（可重定义=" + instrumentation.isRetransformClassesSupported() + "）");
        // 先做一次快照，避免启动瞬间把全部文件当成"刚改过"
        snapshot();
        Thread t = new Thread(HotSwapAgent::loop, "dshmc-hotswap");
        t.setDaemon(true);
        t.start();
    }

    private static void loop() {
        while (true) {
            try {
                Thread.sleep(400);
                scanAndReload();
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                System.out.println("[hotswap] 扫描异常: " + t);
            }
        }
    }

    private static void snapshot() {
        try (Stream<Path> s = Files.walk(root)) {
            s.filter(p -> p.toString().endsWith(".class")).forEach(p -> SEEN.put(rel(p), stamp(p)));
        } catch (IOException ignored) {
        }
    }

    private static void scanAndReload() {
        try (Stream<Path> s = Files.walk(root)) {
            s.filter(p -> p.toString().endsWith(".class")).forEach(HotSwapAgent::maybeReload);
        } catch (IOException ignored) {
        }
    }

    private static void maybeReload(Path file) {
        String rel = rel(file);
        long now = stamp(file);
        Long prev = SEEN.get(rel);
        if (prev != null && prev == now) return;
        SEEN.put(rel, now);
        // 第一次见到（agent 启动之后新增的类）不动，只当快照
        if (prev == null) return;
        reload(classNameOf(rel), file);
    }

    private static void reload(String className, Path file) {
        Instrumentation inst = instrumentation();
        if (inst == null) return;
        // 从**所有已加载类**里按名字找（不走 forName）
        Class<?> target = null;
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().equals(className)) {
                target = c;
                break;
            }
        }
        if (target == null) {
            // 还没加载（比如 ServerCraft 要到真正合成时才装载）。
            // 🔴 不能每轮都重试：实测日志被 "类还没加载" 刷屏（每 400ms 一条）。
            //    只提示一次，之后等下次文件再变才重新尝试。
            if (!RETRY.containsKey(className)) {
                RETRY.put(className, System.currentTimeMillis());
                System.out.println("[hotswap] 类还没加载，跳过（下次改这个文件时会再试）: " + className);
            }
            return;
        }
        if (!inst.isModifiableClass(target)) {
            System.out.println("[hotswap] 不可重定义: " + className);
            return;
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            inst.redefineClasses(new ClassDefinition(target, bytes));
            RETRY.remove(className);
            System.out.println("[hotswap] ✅ 已热更 " + className);
        } catch (UnmodifiableClassException e) {
            System.out.println("[hotswap] ❌ 不可修改: " + className + " (" + e + ")");
        } catch (Exception e) {
            // 最常见：加了字段 / 改了签名 —— 这种必须重启
            String msg = String.valueOf(e.getMessage());
            System.out.println("[hotswap] ❌ 重定义失败 " + className + " -> 需要重启：" + msg);
        }
    }

    /* --------------------------------------------------------- 帮助 --- */

    private static Instrumentation instrumentation() {
        return inst;
    }

    private static String rel(Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }

    /** 文件路径 -> 类名：com/dshmc/X.class -> com.dshmc.X */
    private static String classNameOf(String rel) {
        return rel.substring(0, rel.length() - ".class".length()).replace('/', '.');
    }

    private static long stamp(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis() * 31 + Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }
}
