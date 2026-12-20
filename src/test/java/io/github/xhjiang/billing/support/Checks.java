package io.github.xhjiang.billing.support;

import java.math.BigDecimal;

/** 供纯 JDK 入口和 JUnit 契约测试共用。 */
public final class Checks {
    private Checks() {}

    public static void expect(Class<? extends RuntimeException> expected, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            if (expected.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError("没有抛出 " + expected.getName());
    }

    public static void eq(BigDecimal actual, String expected) {
        check(actual.compareTo(new BigDecimal(expected)) == 0, "期望 " + expected + "，实得 " + actual);
    }

    public static void check(boolean condition, String error) {
        if (!condition) {
            throw new AssertionError(error);
        }
    }
}
