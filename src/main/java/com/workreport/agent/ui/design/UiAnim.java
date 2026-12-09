package com.workreport.agent.ui.design;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.util.registry.Registry;

import javax.swing.*;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

// One shared timer for every micro-animation in the panel.
// Running all tweens through a single 15 ms timer keeps the EDT cost flat instead of adding
// one timer per component, and the timer stops by itself when nothing is animating.
// 面板内所有微动效共用一个 15 ms 定时器：不按组件开 timer，空闲时自动停止，EDT 开销恒定。
public final class UiAnim {

    private UiAnim() {
    }

    private static final int FRAME_MS = 15;

    private static final class Anim {
        private final long startNanos;
        private final int durationMs;
        private final Consumer<Float> step;

        private Anim(int durationMs, Consumer<Float> step) {
            this.startNanos = System.nanoTime();
            this.durationMs = Math.max(1, durationMs);
            this.step = step;
        }
    }

    private static final List<Anim> ACTIVE = new ArrayList<>();
    private static Timer timer;

    // Animate a 0..1 progress value with ease-out easing. Steps run on the EDT.
    // When the IDE's animation switch is off (Settings | Appearance), the sequence jumps straight
    // to its end state: motion is decoration, never the only feedback.
    // 以 ease-out 曲线驱动 0~1 的进度回调，回调在 EDT 上执行。
    // IDE 关闭动画时（设置 | 外观），序列直接跳到终态：动效只是装饰，从不承担唯一反馈。
    public static void animate(int durationMs, Consumer<Float> step) {
        if (step == null) {
            return;
        }
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> animate(durationMs, step));
            return;
        }
        if (reduceMotion()) {
            step.accept(1f);
            return;
        }
        ACTIVE.add(new Anim(durationMs, step));
        if (timer == null) {
            timer = new Timer(FRAME_MS, e -> tick());
            timer.setCoalesce(true);
        }
        if (!timer.isRunning()) {
            timer.start();
        }
    }

    // Cached because a missing key throws on every read: without the cache each animate() call
    // would build a MissingResourceException stack. Only written from the EDT.
    // 缓存结果：key 缺失时每次读取都会抛异常，不缓存的话每次动效都要构造一遍堆栈。只在 EDT 写。
    private static Boolean motionReduced;

    // Application is null in unit tests and in tooling without a platform: animate normally there.
    // 单元测试或无平台环境里 application 为空：按正常动画处理。
    private static boolean reduceMotion() {
        if (ApplicationManager.getApplication() == null) {
            return false;
        }
        if (motionReduced == null) {
            motionReduced = readMotionReduced();
        }
        return motionReduced;
    }

    private static boolean readMotionReduced() {
        try {
            return Registry.is("ide.animation.disable");
        } catch (RuntimeException e) {
            // IntelliJ 2026.1 dropped this key and Registry.is now throws MissingResourceException
            // instead of returning a default. A decorative motion switch must never fail the
            // tool window construction, so treat an unknown key as "animations on".
            // 2026.1 移除了这个 key，Registry.is 不再返回默认值而是抛异常。动效开关只是装饰，
            // 不能因此让工具窗口构造失败：读不到就按「开启动画」处理。
            return false;
        }
    }

    // Convenience for hover fades: `target` 0 or 1, and the setter receives the blended value.
    // 悬停渐变的便捷入口：target 为 0 或 1，setter 收到中间值。
    public static void fade(float from, float target, int durationMs, Consumer<Float> setter) {
        if (setter == null) {
            return;
        }
        animate(durationMs, progress -> setter.accept(from + (target - from) * progress));
    }

    public static void cancelAll() {
        ACTIVE.clear();
        if (timer != null) {
            timer.stop();
        }
    }

    private static void tick() {
        long now = System.nanoTime();
        Iterator<Anim> it = ACTIVE.iterator();
        while (it.hasNext()) {
            Anim anim = it.next();
            float progress = (now - anim.startNanos) / (anim.durationMs * 1_000_000f);
            boolean done = progress >= 1f;
            float eased = easeOut(Math.min(1f, progress));
            try {
                anim.step.accept(eased);
            } catch (RuntimeException ignored) {
                // A disposed component must never take the whole animation loop down.
                // 组件已销毁时不能把整个动画循环带崩。
                done = true;
            }
            if (done) {
                it.remove();
            }
        }
        if (ACTIVE.isEmpty() && timer != null) {
            timer.stop();
        }
    }

    private static float easeOut(float t) {
        float inverse = 1f - t;
        return 1f - inverse * inverse * inverse;
    }
}
