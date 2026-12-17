package com.southgrid.demx.agent;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** 简单日志：stdout（由启停脚本重定向到 logs/agent.log）。 */
public final class Log {
    private static final DateTimeFormatter FMT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private Log() {
    }

    private static void print(String level, String msg) {
        System.out.println(FMT.format(Instant.now()) + " [" + level + "] [" + Thread.currentThread().getName() + "] " + msg);
        System.out.flush();
    }

    public static void info(String msg) {
        print("INFO", msg);
    }

    public static void warn(String msg) {
        print("WARN", msg);
    }

    public static void error(String msg) {
        print("ERROR", msg);
    }

    public static void error(String msg, Throwable t) {
        String detail = t == null ? "" : " :: " + t.getClass().getSimpleName() + ": " + t.getMessage();
        print("ERROR", msg + detail);
    }
}
