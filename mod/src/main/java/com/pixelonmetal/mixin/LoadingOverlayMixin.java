package com.pixelonmetal.mixin;

import com.pixelonmetal.diag.PomReload;
import com.pixelonmetal.diag.PomState;
import com.pixelonmetal.mixin.access.FontInvoker;
import com.pixelonmetal.mixin.access.FontSetAccessor;
import com.pixelonmetal.mixin.access.GuiGraphicsInvoker;
import com.pixelonmetal.mixin.access.MinecraftFontAccessor;
import com.pixelonmetal.mixin.access.SimpleReloadInstanceAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.font.FontSet;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraft.server.packs.resources.SimpleReloadInstance;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * P2d 加载进度可见性（双通道）：
 *  日志侧（HEAD）：render 帧驱动读 getActualProgress()，按
 *   「百分比变化 且 ≥500ms 间隔」双门槛节流 → LOADPHASE prog 标记。
 *  画面侧（TAIL）：进度条上方居中叠「pom reload NN% <在跑监听器>」——
 *   vanilla 只画聚合条不暴露阶段名；preparingListeners 快照给出
 *   当前卡住的监听器（即红屏期用户真正想看的"在干什么"）。
 *  字体就绪探针：FontManager 构造期即 bake minecraft:missing
 *  FontSet 兜底（MissingGlyphProvider），存储未 apply 前
 *  getFontSet 恒落回它——此时 drawString 画出的是豆腐块，
 *  故 name==missing 时直接不画（即字体载入前静默跳过）。
 */
@Mixin(LoadingOverlay.class)
public abstract class LoadingOverlayMixin {

    // 仓库既有 shadow 范式：字段名用 prod SRG 名直中，aliases 供 dev
    // （Mojmap）环境命中——不靠 refmap 字段重命名（@Shadow reload 的
    // refmap 值在 prod 实测定位失败）。
    @Shadow(aliases = "reload") @Final private ReloadInstance f_96164_;
    @Shadow(aliases = "minecraft") @Final private Minecraft f_96163_;
    // <init> 永不重命名，ctor 对 remap 天然免疫（static 静态工厂是雷）
    @SuppressWarnings("deprecation")
    private static final ResourceLocation MISSING_FONT =
            new ResourceLocation("minecraft", "missing");
    @SuppressWarnings("deprecation")
    private static final ResourceLocation DEFAULT_FONT =
            new ResourceLocation("minecraft", "default");
    private static long pom$lastMark = -1;
    private static int pom$lastPct = -1;

    // handler 体内 MC 方法一律走 access 包的 invoker/accessor 桥（仓库
    // 惯例：直调不走 refmap，prod NoSuchMethodError 实证×2）；
    // ReloadInstance 为接口目标、@Invoker 生 invokevirtual 致 ICCE，
    // 故接口成员走 PomReload 反射双名（PomPackIds 同款，已实证）。
    private float pom$pct() {
        return PomReload.actualProgress(f_96164_) * 100f;
    }

    @Inject(method = "render", at = @At("HEAD"))
    private void pom$loadPhaseProg(GuiGraphics g, int mx, int my, float pt,
                                   CallbackInfo ci) {
        int pct = Math.round(pom$pct());
        long now = System.currentTimeMillis();
        if (pct < pom$lastPct) { pom$lastPct = -1; pom$lastMark = -1; } // 二次 reload 重置
        if (pct == pom$lastPct || now - pom$lastMark < 500) return;
        pom$lastPct = pct;
        pom$lastMark = now;
        PomState.markKV("LOADPHASE", "prog=" + pct + "%");
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void pom$loadPhaseText(GuiGraphics g, int mx, int my, float pt,
                                   CallbackInfo ci) {
        if (PomReload.isDone(f_96164_)) return; // 完成后交给 vanilla fade-out
        Font font = ((MinecraftFontAccessor) f_96163_).pom$font();
        if (font == null) return;
        FontSet set = ((FontInvoker) font).pom$getFontSet(DEFAULT_FONT);
        if (set == null
                || MISSING_FONT.equals(((FontSetAccessor) set).pom$getName())) {
            return;                                      // 字体未载——画了也是豆腐块
        }
        int pct = Math.round(pom$pct());
        String names = pom$preparingNames();
        String text = "pom reload " + pct + "%"
                + (names.isEmpty() ? "" : "  " + names);
        GuiGraphicsInvoker gi = (GuiGraphicsInvoker) g;
        int barY = (int) (gi.pom$guiHeight() * 0.8325);   // vanilla 进度条行（eud L102）
        gi.pom$drawCentered(font, text, gi.pom$guiWidth() / 2, barY - 16, 0xFFAAAAAA);
    }

    /** 仍在 prepare 阶段的监听器名（前 2 个 + "+N"），容器并发改错帧容错。 */
    private String pom$preparingNames() {
        if (!(f_96164_ instanceof SimpleReloadInstance)) return "";
        try {
            Set<PreparableReloadListener> prep =
                    ((SimpleReloadInstanceAccessor) f_96164_).pom$getPreparing();
            if (prep == null || prep.isEmpty()) return "";
            List<String> names = new ArrayList<>(prep.size());
            for (PreparableReloadListener l : prep) {
                names.add(PomReload.listenerName(l));
            }
            String head = String.join("+",
                    names.subList(0, Math.min(2, names.size())));
            return names.size() > 2 ? head + "+" + (names.size() - 2) : head;
        } catch (RuntimeException e) {                   // HashSet 并发迭代 CME 容错
            return "";
        }
    }
}
