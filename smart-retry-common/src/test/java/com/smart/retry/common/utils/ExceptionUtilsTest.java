package com.smart.retry.common.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ExceptionUtils.createConciseStackTraceMessage 的日志格式契约。
 *
 * <p>唯一调用方 DefaultInnovation 在 finally 里把它写进 retryTask.setAttribute，
 * 这是线上排障时唯一能拿到的异常摘要。三个维度此前零覆盖：
 * 堆栈截断深度、cause 链上限、null 入参。
 */
class ExceptionUtilsTest {

    /**
     * 造一个调用栈深度确定的异常：this 深度可数，不吃任何线程池帧。
     */
    private static IllegalStateException throwWithDepth(int depth) {
        return build(depth);
    }

    private static IllegalStateException build(int depth) {
        if (depth <= 0) {
            return new IllegalStateException("boom");
        }
        return build(depth - 1);
    }

    @Test
    void nullThrowableProducesEmptyString() {
        // DefaultInnovation 在 throwable 仍为 null 的成功路径上也会调用它，
        // 若这里从返回 "" 改成返回 "null: null"，setAttribute 会写入无意义内容
        assertEquals("", ExceptionUtils.createConciseStackTraceMessage(null));
    }

    @Test
    void shallowStackTraceIsPrintedInFullWithoutMoreHint() {
        // 用自定义 StackTraceElement 精确控制帧数，摆脱 JUnit/反射带来的环境帧
        Exception e = new IllegalStateException("boom");
        e.setStackTrace(new StackTraceElement[]{
                frame("Alpha", "one"),
                frame("Alpha", "two")
        });
        String out = ExceptionUtils.createConciseStackTraceMessage(e);
        assertTrue(out.startsWith("java.lang.IllegalStateException: boom" + "\n"), out);
        assertEquals(2, countFrames(out));
        // 2 帧低于 MAX_STACK_DEPTH，不应出现任何截断提示
        assertEquals(0, countMoreHints(out));
    }

    @Test
    void exactlyAtMaxDepthIsPrintedInFull() {
        // 边界：正好 6 帧等于 MAX_STACK_DEPTH，仍是全量打印、无提示
        StackTraceElement[] frames = new StackTraceElement[6];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = frame("Boundary", "m" + i);
        }
        Exception e = new IllegalStateException("boundary");
        e.setStackTrace(frames);
        String out = ExceptionUtils.createConciseStackTraceMessage(e);
        assertEquals(6, countFrames(out));
        assertEquals(0, countMoreHints(out));
    }

    @Test
    void oneFrameBeyondMaxDepthEmitsMoreHint() {
        // 边界另一侧：7 帧，只打印 6 帧并提示 "... 1 more"
        StackTraceElement[] frames = new StackTraceElement[7];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = frame("Boundary", "m" + i);
        }
        Exception e = new IllegalStateException("one-past");
        e.setStackTrace(frames);
        String out = ExceptionUtils.createConciseStackTraceMessage(e);
        assertEquals(6, countFrames(out));
        assertEquals(1, countMoreHints(out));
    }

    @Test
    void emptyStackTraceStillRendersExceptionLine() {
        // 无栈帧（JIT 省略 Fast Throw 场景）不应抛异常，只输出异常行
        Exception e = new IllegalStateException("no-frames");
        e.setStackTrace(new StackTraceElement[0]);
        String out = ExceptionUtils.createConciseStackTraceMessage(e);
        assertTrue(out.startsWith("java.lang.IllegalStateException: no-frames" + "\n"), out);
        assertEquals(0, countFrames(out));
        assertEquals(0, countMoreHints(out));
    }

    @Test
    void deepStackTraceIsTruncatedAtSixFramesWithMoreHint() {
        // 12 层递归，真实栈远超 MAX_STACK_DEPTH=6
        String out = ExceptionUtils.createConciseStackTraceMessage(throwWithDepth(12));
        assertEquals(6, countFrames(out));
        // 截断提示形如 "	... <剩余帧数> more"，剩余帧数随运行环境变化，
        // 只锁住「有提示且提示的帧数与总帧数自洽」这一契约
        assertTrue(countMoreHints(out) == 1, out);
        assertTrue(out.matches("(?s).*\\t\\.\\.\\. \\d+ more.*"), out);
    }

    @Test
    void causeChainIsCappedAtTwelveLevels() {
        // 15 层 cause：首行 1 层 + while 里 depth<12 的 12 层 = 13 个异常段
        Throwable root = new RuntimeException("root");
        Throwable current = root;
        for (int i = 1; i <= 15; i++) {
            current = new RuntimeException("level-" + i, current);
        }
        String out = ExceptionUtils.createConciseStackTraceMessage(current);
        assertEquals(13, countExceptionSegments(out));
        assertTrue(out.contains("Caused by: "));
    }

    @Test
    void causeChainShortOfLimitIsFullyPrinted() {
        // 3 层 cause，未触上限时全部打印，不多不少
        Throwable leaf = new RuntimeException("leaf");
        Throwable current = leaf;
        for (int i = 1; i <= 3; i++) {
            current = new RuntimeException("c" + i, current);
        }
        String out = ExceptionUtils.createConciseStackTraceMessage(current);
        assertEquals(4, countExceptionSegments(out));
    }

    @Test
    void eachCauseGetsItsOwnTruncatedStackTrace() {
        // cause 段同样受 MAX_STACK_DEPTH 约束，不是只截断最外层
        Throwable deepCause = throwWithDepth(12);
        RuntimeException wrapper = new RuntimeException("wrapper", deepCause);
        String out = ExceptionUtils.createConciseStackTraceMessage(wrapper);
        assertTrue(out.contains("Caused by: "));
        assertEquals(2, countMoreHints(out));
    }

    @Test
    void messageWithNullMessageStillRendersTypeAndFrames() {
        // getMessage() 为 null 时会拼接出 "null"，不应抛 NPE 或丢堆栈
        String out = ExceptionUtils.createConciseStackTraceMessage(new RuntimeException());
        assertTrue(out.startsWith("java.lang.RuntimeException: null" + "\n"), out);
        assertTrue(countFrames(out) > 0);
    }

    private static StackTraceElement frame(String className, String methodName) {
        return new StackTraceElement(className, methodName, "Fake.java", 1);
    }

    private static int countFrames(String out) {
        int count = 0;
        for (String line : out.split("\n")) {
            if (line.startsWith("\t" + "at ")) {
                count++;
            }
        }
        return count;
    }

    private static int countMoreHints(String out) {
        int count = 0;
        for (String line : out.split("\n")) {
            if (line.startsWith("\t" + "... ")) {
                count++;
            }
        }
        return count;
    }

    private static int countExceptionSegments(String out) {
        int count = 1;
        for (String line : out.split("\n")) {
            if (line.startsWith("Caused by: ")) {
                count++;
            }
        }
        return count;
    }
}