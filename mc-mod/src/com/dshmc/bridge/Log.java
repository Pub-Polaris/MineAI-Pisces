package com.dshmc.bridge;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 简单日志：同时写控制台和 %TEMP%/dshmc-bridge.log。
 * 为什么不用 NeoForge 的 Logger：希望 DSH 那边能直接读这个文件排障。
 */
public final class Log {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final Path FILE = Paths.get(System.getProperty("java.io.tmpdir"), "dshmc-bridge.log");

    private Log() {}

    public static void info(String msg) {
        write("INFO", msg);
    }

    public static void warn(String msg) {
        write("WARN", msg);
    }

    public static void error(String msg) {
        write("ERROR", msg);
    }

    public static void error(String msg, Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        write("ERROR", msg + "\n" + sw);
    }

    private static void write(String level, String msg) {
        String line = "[" + LocalDateTime.now().format(TS) + "] " + level + " " + msg;
        System.out.println("[dshmc] " + line);
        try {
            Files.writeString(FILE, line + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
            // 日志失败绝不能影响游戏
        }
    }
}
