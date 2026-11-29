package com.dshmc.config;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 游戏内配置界面（F9 或 `/dshmcgui`）。
 *
 * 全部用**原版控件**：
 *   数值 → {@link AbstractSliderButton}；开关 → {@link CycleButton#onOffBuilder}；
 *   枚举 → {@link CycleButton}；标题/分区 → {@link StringWidget}。
 *
 * 🔴 内容比一屏高，必须能滚。
 *    以前没有滚动，底部「决策机」那一组直接画到「完成」按钮上面，叠成一团
 *    （用户截图里能看到）。这里用**裁剪 + 偏移**实现：
 *      · 控件位置 = 基准 y + scroll
 *      · 渲染时 enableScissor 只画可视区
 *      · 滚轮改 scroll，钳在 [最小, 0]
 */
public class ConfigScreen extends Screen {

    private final Screen parent;

    private static final int W = 260;
    private static final int H = 20;
    private static final int GAP = 3;
    private static final int TOP = 30;
    private static final int BOTTOM_PAD = 52;
    private static final int SCROLL_STEP = 24;

    /** 可滚动的内容：控件 + 它的基准 y */
    private record Row(AbstractWidget widget, int baseY) {}

    private final List<Row> rows = new ArrayList<>();
    private double scroll = 0;
    private int contentHeight = 0;

    public ConfigScreen(Screen parent) {
        super(Component.translatable("dshmc.config.title"));
        this.parent = parent;
    }

    @Override
    public boolean isPauseScreen() {
        return true;
    }

    /** 可视区高度 */
    private int viewHeight() {
        return Math.max(40, this.height - TOP - BOTTOM_PAD);
    }

    @Override
    protected void init() {
        rows.clear();
        int cx = this.width / 2;
        int x = cx - W / 2;
        int y = 0;

        y = header("dshmc.config.section.behavior", x, y);
        y = intSlider(x, y, "dshmc.config.digRadius", 4, 48, 1,
                () -> UserConfig.get().behavior.digRadius,
                v -> UserConfig.get().behavior.digRadius = v);
        y = doubleSlider(x, y, "dshmc.config.reach", 2.0, 6.0, 0.5,
                () -> UserConfig.get().behavior.reach,
                v -> UserConfig.get().behavior.reach = v);
        y = intSlider(x, y, "dshmc.config.allowDigBelow", 0, 8, 1,
                () -> UserConfig.get().behavior.allowDigBelow,
                v -> UserConfig.get().behavior.allowDigBelow = v);
        y = onOff(x, y, "dshmc.config.sprint",
                () -> UserConfig.get().behavior.sprint, v -> UserConfig.get().behavior.sprint = v);
        y = onOff(x, y, "dshmc.config.autoRespawn",
                () -> UserConfig.get().behavior.autoRespawn, v -> UserConfig.get().behavior.autoRespawn = v);
        y = onOff(x, y, "dshmc.config.selfDefense",
                () -> UserConfig.get().behavior.selfDefense, v -> UserConfig.get().behavior.selfDefense = v);
        y = onOff(x, y, "dshmc.config.narrate",
                () -> UserConfig.get().behavior.narrate, v -> UserConfig.get().behavior.narrate = v);

        y += 6;
        y = header("dshmc.config.section.brain", x, y);
        y = onOff(x, y, "dshmc.config.brainEnabled",
                () -> UserConfig.get().brain.enabled, v -> UserConfig.get().brain.enabled = v);
        y = cycle(x, y, "dshmc.config.brainOwner",
                () -> UserConfig.get().brain.owner, v -> UserConfig.get().brain.owner = v,
                new String[] { "ingame", "dsh" });
        y = intSlider(x, y, "dshmc.config.tickMs", 100, 2000, 100,
                () -> UserConfig.get().brain.tickMs, v -> UserConfig.get().brain.tickMs = v);
        y = intSlider(x, y, "dshmc.config.failLimit", 1, 20, 1,
                () -> UserConfig.get().brain.failLimit, v -> UserConfig.get().brain.failLimit = v);

        y += 6;
        y = header("dshmc.config.section.debug", x, y);
        y = onOff(x, y, "dshmc.config.logGiveUp",
                () -> UserConfig.get().debug.logGiveUp, v -> UserConfig.get().debug.logGiveUp = v);
        y = onOff(x, y, "dshmc.config.dumpDecisions",
                () -> UserConfig.get().debug.dumpDecisions, v -> UserConfig.get().debug.dumpDecisions = v);

        // 🔴 「完成」必须放在**可滚动内容里**，不能用固定底部坐标。
        //    因为 render 里 super.render 被 enableScissor 裁在可视区内，
        //    固定在底部的按钮落在裁剪区外 —— 会被整个剪掉（实测：按钮不见了）。
        y += 8;
        Button done = Button.builder(Component.translatable("gui.done"), b -> this.onClose())
                .bounds(cx - 100, y, 200, H)
                .build();
        add(done, y);
        y += H;

        contentHeight = y;

        // 初始滚动：内容比可视区高就允许，否则回 0
        scroll = clampScroll(scroll);
        applyScroll();
    }

    /* --------------------------------------------------------- 滚动 --- */

    private double maxScroll() {
        return Math.min(0, viewHeight() - contentHeight);
    }

    private double clampScroll(double s) {
        return Math.max(maxScroll(), Math.min(0, s));
    }

    /** 把每个控件挪到 基准y + scroll，并按是否可见决定是否参与渲染 */
    private void applyScroll() {
        int top = TOP;
        int bottom = TOP + viewHeight();
        for (Row r : rows) {
            int yy = top + r.baseY + (int) Math.round(scroll);
            r.widget.setY(yy);
            // 完全在视区外的控件不渲染（也避免它们吃掉鼠标事件）
            r.widget.visible = yy + r.widget.getHeight() > top - 4 && yy < bottom + 4;
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (maxScroll() < 0) {
            scroll = clampScroll(scroll + scrollY * SCROLL_STEP);
            applyScroll();
            return true;
        }
        return false;
    }

    /* ----------------------------------------------------- 原生控件工厂 --- */

    private void add(AbstractWidget w, int baseY) {
        rows.add(new Row(w, baseY));
        this.addRenderableWidget(w);
    }

    private int header(String key, int x, int y) {
        StringWidget w = new StringWidget(x, y, W, 14, Component.translatable(key), this.font);
        w.setY(y);
        add(w, y);
        return y + 16;
    }

    private int intSlider(int x, int y, String key, int lo, int hi, int step,
                          java.util.function.IntSupplier get, java.util.function.IntConsumer set) {
        add(new IntSlider(x, y, W, H, key, lo, hi, step, get.getAsInt(), v -> {
            set.accept(v);
            UserConfig.get().markDirty();
        }), y);
        return y + H + GAP;
    }

    private int doubleSlider(int x, int y, String key, double lo, double hi, double step,
                             java.util.function.DoubleSupplier get, java.util.function.DoubleConsumer set) {
        add(new DoubleSlider(x, y, W, H, key, lo, hi, step, get.getAsDouble(), v -> {
            set.accept(v);
            UserConfig.get().markDirty();
        }), y);
        return y + H + GAP;
    }

    private int onOff(int x, int y, String key,
                      java.util.function.BooleanSupplier get, java.util.function.Consumer<Boolean> set) {
        CycleButton<Boolean> b = CycleButton.onOffBuilder(get.getAsBoolean())
                .create(x, y, W, H, Component.translatable(key), (btn, val) -> {
                    set.accept(val);
                    UserConfig.get().markDirty();
                });
        add(b, y);
        return y + H + GAP;
    }

    private int cycle(int x, int y, String key,
                      java.util.function.Supplier<String> get, java.util.function.Consumer<String> set,
                      String[] values) {
        var builder = CycleButton.<String>builder(v -> Component.literal(v)).withValues(values);
        String cur = get.get();
        for (String v : values) {
            if (v.equals(cur)) {
                builder.withInitialValue(v);
                break;
            }
        }
        CycleButton<String> b = builder.create(x, y, W, H, Component.translatable(key), (btn, val) -> {
            set.accept(val);
            UserConfig.get().markDirty();
        });
        add(b, y);
        return y + H + GAP;
    }

    /* --------------------------------------------------------- 渲染 --- */

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(g, mouseX, mouseY, partialTick);
        g.drawCenteredString(this.font, this.title, this.width / 2, 10, 0xFFFFFF);

        int top = TOP;
        int bottom = TOP + viewHeight();
        // 只画可视区内的控件
        g.enableScissor(0, top, this.width, bottom);
        super.render(g, mouseX, mouseY, partialTick);
        g.disableScissor();

        // 滚动条（内容超出时才画）
        if (maxScroll() < 0) {
            int trackX = this.width / 2 + W / 2 + 8;
            int trackH = viewHeight();
            int barH = Math.max(20, (int) ((double) trackH * trackH / contentHeight));
            double t = (double) scroll / maxScroll();
            int barY = top + (int) ((trackH - barH) * t);
            g.fill(trackX, top, trackX + 3, bottom, 0x40FFFFFF);
            g.fill(trackX, barY, trackX + 3, barY + barH, 0xC0FFFFFF);
        }

        g.drawCenteredString(this.font, Component.translatable("dshmc.config.hint"),
                this.width / 2, this.height - 44, 0x808080);
    }

    @Override
    public void onClose() {
        UserConfig.get().saveNow();
        if (this.minecraft != null) this.minecraft.setScreen(this.parent);
    }

    /* --------------------------------------------------- 两个滑条实现 --- */

    static class IntSlider extends AbstractSliderButton {
        private final String key;
        private final int lo;
        private final int hi;
        private final int step;
        private final java.util.function.IntConsumer onChange;

        IntSlider(int x, int y, int w, int h, String key, int lo, int hi, int step,
                  int value, java.util.function.IntConsumer onChange) {
            super(x, y, w, h, Component.empty(), toSlider(value, lo, hi));
            this.key = key;
            this.lo = lo;
            this.hi = hi;
            this.step = step;
            this.onChange = onChange;
            this.updateMessage();
        }

        private static double toSlider(int value, int lo, int hi) {
            if (hi <= lo) return 0;
            return (double) (value - lo) / (double) (hi - lo);
        }

        int getInt() {
            int raw = lo + (int) Math.round(this.value * (hi - lo));
            int snapped = lo + Math.round((float) (raw - lo) / step) * step;
            return Math.max(lo, Math.min(hi, snapped));
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable(key).append(Component.literal(": " + getInt())));
        }

        @Override
        protected void applyValue() {
            onChange.accept(getInt());
        }
    }

    static class DoubleSlider extends AbstractSliderButton {
        private final String key;
        private final double lo;
        private final double hi;
        private final double step;
        private final java.util.function.DoubleConsumer onChange;

        DoubleSlider(int x, int y, int w, int h, String key, double lo, double hi, double step,
                     double value, java.util.function.DoubleConsumer onChange) {
            super(x, y, w, h, Component.empty(), (value - lo) / (hi - lo));
            this.key = key;
            this.lo = lo;
            this.hi = hi;
            this.step = step;
            this.onChange = onChange;
            this.updateMessage();
        }

        double getDouble() {
            double raw = lo + this.value * (hi - lo);
            double snapped = Math.round(raw / step) * step;
            return Math.max(lo, Math.min(hi, snapped));
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable(key)
                    .append(Component.literal(": " + String.format("%.1f", getDouble()))));
        }

        @Override
        protected void applyValue() {
            onChange.accept(getDouble());
        }
    }
}
