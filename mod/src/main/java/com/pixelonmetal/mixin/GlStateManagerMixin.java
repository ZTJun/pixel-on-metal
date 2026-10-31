package com.pixelonmetal.mixin;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.pixelonmetal.diag.PomHot;
import com.pixelonmetal.facade.PomFacade;
import com.pixelonmetal.facade.PomStats;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.List;
import java.util.function.Consumer;

/**
 * facade 拦截壳：GlStateManager 必需档方法 → PomFacade 影子状态 + 计数，不碰 GL。
 * 方法名已对照 1.20.1 decomp 逐一手验（gen/check 系多为无下划线名）。
 * 共存期未覆盖方法落到存活 GL，无副作用。
 */
@Mixin(value = GlStateManager.class, remap = false)
public abstract class GlStateManagerMixin {

    // ---- 光栅状态组（P1c：全部落影子态，draw 时烘进 pipeline/dss/encoder）----
    @Inject(method = "_enableBlend", at = @At("HEAD"), cancellable = true)
    private static void pom$enBlend(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.blendEnabled = true; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_disableBlend", at = @At("HEAD"), cancellable = true)
    private static void pom$disBlend(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.blendEnabled = false; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_enableDepthTest", at = @At("HEAD"), cancellable = true)
    private static void pom$enDepth(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.depthTestEnabled = true; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_disableDepthTest", at = @At("HEAD"), cancellable = true)
    private static void pom$disDepth(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.depthTestEnabled = false; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_enableCull", at = @At("HEAD"), cancellable = true)
    private static void pom$enCull(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.cullEnabled = true; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_disableCull", at = @At("HEAD"), cancellable = true)
    private static void pom$disCull(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.cullEnabled = false; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_enableScissorTest", at = @At("HEAD"), cancellable = true)
    private static void pom$enScissor(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.scissorEnabled = true; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_disableScissorTest", at = @At("HEAD"), cancellable = true)
    private static void pom$disScissor(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.scissorEnabled = false; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_enablePolygonOffset", at = @At("HEAD"), cancellable = true)
    private static void pom$enPolyOff(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.polyOffsetEnabled = true; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_disablePolygonOffset", at = @At("HEAD"), cancellable = true)
    private static void pom$disPolyOff(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.polyOffsetEnabled = false; PomHot.hit("stateD"); ci.cancel(); }
    // stencil 无 MTL 直对应（stencilPacked 恒 0）——计数壳保留；按 arity 分组保签名匹配
    @Inject(method = {"_enableStencil", "_disableStencil"},
            at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$rasterMisc0(CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("raster.misc"); ci.cancel(); }
    @Inject(method = "_stencilMask",
            at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$rasterMisc1(int a, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("raster.misc"); ci.cancel(); }
    // I-17：GL_COLOR_LOGIC_OP 影子（gui_text_highlight OR_REVERSE → framebuffer fetch 变体）
    @Inject(method = "_enableColorLogicOp", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$enLogicOp(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.logicOpEnabled = true; PomStats.hit("logicOp.en"); ci.cancel(); }
    @Inject(method = "_disableColorLogicOp", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$disLogicOp(CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.logicOpEnabled = false; PomStats.hit("logicOp.dis"); ci.cancel(); }
    @Inject(method = "_logicOp", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$logicOp(int a, CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.logicOp = a; PomStats.hit("logicOp.set"); ci.cancel(); }
    @Inject(method = "_stencilFunc", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$stencilFunc(int a, int b, int c, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("stencilFunc"); ci.cancel(); }

    @Inject(method = "_depthFunc", at = @At("HEAD"), cancellable = true)
    private static void pom$depthFunc(int a, CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.depthFunc = a; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_blendEquation", at = @At("HEAD"), cancellable = true)
    private static void pom$blendEq(int a, CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.blendEquation = a; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_depthMask", at = @At("HEAD"), cancellable = true)
    private static void pom$depthMask(boolean a, CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.depthMask = a; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_polygonMode", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$polyMode(int a, int b, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("polyMode"); ci.cancel(); }
    @Inject(method = "_blendFunc", at = @At("HEAD"), cancellable = true)
    private static void pom$blendFunc(int s, int d, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.srcRGBFactor = PomFacade.srcAlphaFactor = s;
        PomFacade.dstRGBFactor = PomFacade.dstAlphaFactor = d; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_blendFuncSeparate", at = @At("HEAD"), cancellable = true)
    private static void pom$blendFuncSep(int a, int b, int c, int d, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.srcRGBFactor = a; PomFacade.dstRGBFactor = b;
        PomFacade.srcAlphaFactor = c; PomFacade.dstAlphaFactor = d; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_stencilOp", at = @At("HEAD"), cancellable = true)
    private static void pom$stencilOp(int a, int b, int c, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("stencilOp"); ci.cancel(); }
    @Inject(method = "_polygonOffset", at = @At("HEAD"), cancellable = true)
    private static void pom$polyOff(float a, float b, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.polyFactor = a; PomFacade.polyUnits = b; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_clearColor", at = @At("HEAD"), cancellable = true)
    private static void pom$clearColor(float r, float g, float b, float a, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.clearR = r; PomFacade.clearG = g; PomFacade.clearB = b; PomFacade.clearA = a; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_clearDepth", at = @At("HEAD"), cancellable = true)
    private static void pom$clearDepth(double d, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.clearD = d; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_clearStencil", at = @At("HEAD"), cancellable = true)
    private static void pom$clearStencil(int s, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.clearS = s; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_clear", at = @At("HEAD"), cancellable = true)
    private static void pom$clear(int mask, boolean onError, CallbackInfo ci) { if (!PomFacade.active()) return;
        com.pixelonmetal.facade.PomDrawEngine.requestClear(mask);
        PomStats.hit("clear"); ci.cancel(); }
    @Inject(method = "_colorMask", at = @At("HEAD"), cancellable = true)
    private static void pom$colorMask(boolean r, boolean g, boolean b, boolean a, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.maskR = r; PomFacade.maskG = g; PomFacade.maskB = b; PomFacade.maskA = a; PomHot.hit("stateD"); ci.cancel(); }
    @Inject(method = "_scissorBox", at = @At("HEAD"), cancellable = true)
    private static void pom$scissor(int x, int y, int w, int h, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.scissor[0]=x; PomFacade.scissor[1]=y; PomFacade.scissor[2]=w; PomFacade.scissor[3]=h;
        PomStats.hit("scissor"); PomHot.hit("scis"); ci.cancel();
    }
    @Inject(method = "_viewport", at = @At("HEAD"), cancellable = true)
    private static void pom$viewport(int x, int y, int w, int h, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.viewport[0]=x; PomFacade.viewport[1]=y; PomFacade.viewport[2]=w; PomFacade.viewport[3]=h;
        PomStats.hit("viewport"); PomHot.hit("vp"); ci.cancel();
    }

    // ---- 纹理组 ----
    @Inject(method = "_activeTexture", at = @At("HEAD"), cancellable = true)
    private static void pom$activeTex(int a, CallbackInfo ci) { if (!PomFacade.active()) return; PomFacade.activeTexture = a - 33984; PomStats.hit("activeTex"); PomHot.hit("actTex"); ci.cancel(); }
    @Inject(method = "_bindTexture", at = @At("HEAD"), cancellable = true)
    private static void pom$bindTex(int id, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (PomFacade.activeTexture >= 0 && PomFacade.activeTexture < PomFacade.MAX_TEX_UNITS)
            PomFacade.boundTex[PomFacade.activeTexture] = id;
        PomStats.hit("bindTex"); PomHot.hit("bindTex"); ci.cancel();
    }
    @Inject(method = "_genTexture", at = @At("HEAD"), cancellable = true)
    private static void pom$genTex(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; PomStats.hit("genTex"); cir.setReturnValue(PomFacade.genTex()); }
    @Inject(method = "_genTextures", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$genTexs(int[] ids, CallbackInfo ci) { if (!PomFacade.active()) return;
        for (int i = 0; i < ids.length; i++) ids[i] = PomFacade.genTex();
        PomStats.hit("genTexs"); ci.cancel();
    }
    @Inject(method = "_deleteTexture", at = @At("HEAD"), cancellable = true)
    private static void pom$delTex(int id, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.texDims.remove(id); PomFacade.TEXTURES.release(id);
        PomFacade.dropTexParams(id);
        // GL 语义：删除已绑纹理→绑定点归 0；不清则 id 复用时静默错绑
        for (int u = 0; u < PomFacade.MAX_TEX_UNITS; u++)
            if (PomFacade.boundTex[u] == id) PomFacade.boundTex[u] = 0;
        PomStats.hit("delTex"); PomHot.hit("delTex"); ci.cancel(); }
    @Inject(method = "_texParameter(III)V", at = @At("HEAD"), cancellable = true)
    private static void pom$texParamI(int t, int p, int v, CallbackInfo ci) { if (!PomFacade.active()) return;
        // R7：t=GL target——非 GL_TEXTURE_2D(3553) 的写若落 2D 单元绑 id
        // 即误记影子；影子只有 2D 维，非 2D 计数后丢（仍 cancel 保 facade 所有权）。
        if (t != 3553) { PomHot.hit("txp.non2d"); ci.cancel(); return; }
        int id = PomFacade.activeTexture >= 0 && PomFacade.activeTexture < PomFacade.MAX_TEX_UNITS
                ? PomFacade.boundTex[PomFacade.activeTexture] : 0;
        PomFacade.texParam(id, p, v);
        PomStats.hit("texParamI"); PomHot.hit("texPar"); ci.cancel(); }
    @Inject(method = "_texParameter(IIF)V", at = @At("HEAD"), cancellable = true)
    private static void pom$texParamF(int t, int p, float v, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (t != 3553) { PomHot.hit("txp.non2d"); ci.cancel(); return; }
        int id = PomFacade.activeTexture >= 0 && PomFacade.activeTexture < PomFacade.MAX_TEX_UNITS
                ? PomFacade.boundTex[PomFacade.activeTexture] : 0;
        // float 变体与 int 同路由（GL 语义 float→int 取最近整数）——vanilla
        // LOD_BIAS=0.0F 走此路；原整体吞掉，mod 写非零 lod 参数会丢影子。
        PomFacade.texParam(id, p, Math.round(v));
        PomStats.hit("texParamF"); PomHot.hit("texPar"); ci.cancel(); }
    @Inject(method = "_texImage2D", at = @At("HEAD"), cancellable = true)
    private static void pom$texImage(int target, int level, int internal, int w, int h, int border,
                                     int format, int type, IntBuffer pixels, CallbackInfo ci) { if (!PomFacade.active()) return;
        // R7 同族：非 2D target（cubemap 面/3D）的 dims 误记到 2D 绑 id——
        // 影子只有 2D 维，非 2D 计数后丢（仍 cancel 保 facade 所有权）。
        if (target != 3553) { PomHot.hit("txi.non2d"); ci.cancel(); return; }
        int id = PomFacade.activeTexture >= 0 && PomFacade.activeTexture < PomFacade.MAX_TEX_UNITS
                ? PomFacade.boundTex[PomFacade.activeTexture] : 0;
        if (level == 0 && id != 0) {
            // {w,h,internal,type}——internal/type 供桥后惰性物化（resolveTex）补算 MTL 格式
            PomFacade.texDims.put(id, new int[]{w, h, internal, type});
            PomFacade.materializeTex(id, w, h, internal, type); // P1a 物化；失败静默留影子
        }
        if (pixels != null && id != 0) {
            PomFacade.enqueueTexUpload(id, level, 0, 0, w, h, format, type,
                    MemoryUtil.memAddress(pixels)); // IntBuffer=4Bpp 紧凑行
        }
        PomStats.hit("texImage2D"); PomHot.hit("texImg"); ci.cancel();
    }
    @Inject(method = "_texSubImage2D", at = @At("HEAD"), cancellable = true)
    private static void pom$texSubImage(int target, int level, int x, int y, int w, int h,
                                        int format, int type, long ptr, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (target != 3553) { PomHot.hit("txs.non2d"); ci.cancel(); return; }
        int id = PomFacade.activeTexture >= 0 && PomFacade.activeTexture < PomFacade.MAX_TEX_UNITS
                ? PomFacade.boundTex[PomFacade.activeTexture] : 0;
        PomFacade.enqueueTexUpload(id, level, x, y, w, h, format, type, ptr); // 未物化则静默
        PomStats.hit("texSubImage"); PomHot.hit("texSub"); ci.cancel();
    }
    @Inject(method = "_getTexImage", at = @At("HEAD"), cancellable = true)
    private static void pom$getTexImage(int target, int level, int format, int type, long ptr, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (target != 3553) { PomHot.hit("txg.non2d"); ci.cancel(); return; }
        int id = PomFacade.activeTexture >= 0 && PomFacade.activeTexture < PomFacade.MAX_TEX_UNITS ? PomFacade.boundTex[PomFacade.activeTexture] : 0;
        // P2-M4 真读回：雾色采样/NativeImage.downloadTexture 依赖真实像素，
        // 全零会让 FogRenderer 算出黑雾（远处纯黑）。
        com.pixelonmetal.backend.PomTexture t = PomFacade.resolveTex(id);
        if (t != null && t.handle() != 0 && !t.released()) {
            // I-26：mip 链按 MAX_LEVEL 钳后实体层数可能 <level——Metal blit 校验
            // 越级是 ObjC 异常跨 JNI（进程级）；GL 侧越级=INVALID 不写缓冲，
            // 跳过 native 读回落 zeroReadback 兜底（审计 fca6f90e §3e）。
            int lv = Math.max(0, level);
            if (lv < t.mipLevels()) {
                int tw = Math.max(1, t.width() >> lv), th = Math.max(1, t.height() >> lv);
                int bpp = PomFacade.glFormatBytes(format, type);
                if (PomFacade.readbackTex(t.handle(), lv, 0, 0, tw, th, bpp, tw, th,
                        ptr, false, PomFacade.mtlFormatBytes(t.format()),
                        PomFacade.readbackSwapRB(t.format(), format))) {
                    ci.cancel(); return;
                }
            }
        }
        int[] d = PomFacade.texDims.get(id);
        // P2-M2：按调用方 (level,format,type) 求实需尺寸——恒 level0×4bpp 会对
        // ALPHA/mip>0/1-2bpp 请求 memset 越调用方缓冲区（审计实锤 OOB）。
        int lv = Math.max(0, level);
        long size = d != null
                ? (long) Math.max(1, d[0] >> lv) * Math.max(1, d[1] >> lv)
                        * PomFacade.glFormatBytes(format, type)
                : 0;
        PomFacade.zeroReadback(ptr, size);
        ci.cancel();
    }
    @Inject(method = "_getTexLevelParameter", at = @At("HEAD"), cancellable = true)
    private static void pom$texLevelParam(int target, int level, int pname, CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return;
        if (target != 3553) { PomHot.hit("txl.non2d"); cir.setReturnValue(0); return; }
        int id = PomFacade.activeTexture >= 0 && PomFacade.activeTexture < PomFacade.MAX_TEX_UNITS ? PomFacade.boundTex[PomFacade.activeTexture] : 0;
        int[] d = PomFacade.texDims.get(id);
        int v = switch (pname) {
            case 4096 -> d != null ? Math.max(1, d[0] >> level) : 0;
            case 4097 -> d != null ? Math.max(1, d[1] >> level) : 0;
            default -> 0;
        };
        PomStats.hit("texLevelParam"); cir.setReturnValue(v);
    }
    @Inject(method = "_pixelStore", at = @At("HEAD"), cancellable = true)
    private static void pom$pixelStore(int p, int v, CallbackInfo ci) { if (!PomFacade.active()) return;
        // P1a 上传行距换算影子：3317=UNPACK_ALIGNMENT(0x0CF5) / 3314=UNPACK_ROW_LENGTH
        // 3315=UNPACK_SKIP_ROWS / 3316=UNPACK_SKIP_PIXELS；3333=PACK_ALIGNMENT（readback 侧，不在此管）
        if (p == 3317) PomFacade.unpackAlignment = v;
        else if (p == 3314) PomFacade.unpackRowLength = v;
        else if (p == 3315) PomFacade.unpackSkipRows = v;
        else if (p == 3316) PomFacade.unpackSkipPixels = v;
        PomStats.hit("pixelStore"); PomHot.hit("pixSt"); ci.cancel();
    }
    @Inject(method = "_glCopyTexSubImage2D", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$copyTexSub(CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("copyTexSub"); ci.cancel(); }
    @Inject(method = "_glDrawPixels", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$drawPixels(CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("drawPixels"); ci.cancel(); }

    // ---- buffer/VAO 组（_glMapBuffer 返 ByteBuffer）----
    @Inject(method = "_glBindBuffer", at = @At("HEAD"), cancellable = true)
    private static void pom$bindBuf(int target, int buf, CallbackInfo ci) { if (!PomFacade.active()) return;
        // ELEMENT_ARRAY 绑定随 VAO 走（GL 语义）；ARRAY_BUFFER 绑定是 transient
        // 快照位（vertexAttribPointer 时刻决定 attrib 数据源 buffer）；
        // 其余 target（pixel pack 等）不落影子，防污染 ARRAY 快照
        if (target == 34963) {
            PomFacade.boundBuf[1] = buf;
            PomFacade.vao().indexBuf(buf);
        } else if (target == 34962) {
            PomFacade.boundBuf[0] = buf;
        }
        PomStats.hit("bindBuf"); PomHot.hit("bindBuf"); ci.cancel();
    }
    @Inject(method = "_glBufferData(ILjava/nio/ByteBuffer;I)V", at = @At("HEAD"), cancellable = true)
    private static void pom$bufData(int target, ByteBuffer data, int usage, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (target != 34962 && target != 34963) { PomStats.hit("bufData"); ci.cancel(); return; }
        // P1a：数据形态也走 bufferData——内部 orphan+upload（I-11）
        PomFacade.bufferData(PomFacade.boundBuf[target == 34963 ? 1 : 0],
                data != null ? data.remaining() : 0, data); ci.cancel();
    }
    @Inject(method = "_glBufferData(IJI)V", at = @At("HEAD"), cancellable = true)
    private static void pom$bufDataSize(int target, long size, int usage, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (target != 34962 && target != 34963) { PomStats.hit("bufDataSize"); ci.cancel(); return; }
        PomFacade.bufferData(PomFacade.boundBuf[target == 34963 ? 1 : 0], size); ci.cancel();
    }
    @Inject(method = "_glMapBuffer", at = @At("HEAD"), cancellable = true)
    private static void pom$mapBuf(int target, int flags, CallbackInfoReturnable<ByteBuffer> cir) { if (!PomFacade.active()) return;
        int buf = (target == 34962 || target == 34963)
                ? PomFacade.boundBuf[target == 34963 ? 1 : 0] : 0;
        // P1a：仅 WRITE_ONLY(35001)=invalidate 语义物化 → contents() 直写；READ 等走假映射
        ByteBuffer b = (flags == 35001) ? PomFacade.mapBuffer(buf) : null;
        if (b == null) {
            long size = PomFacade.bufSizes.getOrDefault(buf, 0L);
            // 假映射缓冲必须 native 字节序——NIO 默认 BE，
            // putShort/putInt 按 buffer order 写字节，GL/Metal 均按 native LE 读，
            // BE 缓冲会让 map 上传的 u16 索引全部反序（实测 0,1,2,2→0,256,512,512）。
            b = ByteBuffer.allocateDirect((int) Math.max(4, size))
                    .order(java.nio.ByteOrder.nativeOrder());
            PomFacade.mappedBufs.put(buf, b);   // 假映射：写入在 unmap 时回传上传
        } else {
            PomFacade.mappedReal.add(buf);      // 真 MTL contents：直写即生效
        }
        PomStats.hit("mapBuffer"); PomHot.hit("mapBuf"); cir.setReturnValue(b);
    }
    @Inject(method = "_glUnmapBuffer", at = @At("HEAD"), cancellable = true)
    private static void pom$unmapBuf(int target, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (target == 34962 || target == 34963) {
            int id = PomFacade.boundBuf[target == 34963 ? 1 : 0];
            ByteBuffer fake = PomFacade.mappedBufs.remove(id);
            if (fake != null) {
                fake.clear(); // position=0 limit=capacity——全量回传（未写尾部=零）
                PomFacade.UPLOADS.enqueueBuf(id, 0, fake);
            }
            PomFacade.mappedReal.remove(id); // 真映射无回传，仅摘表
        }
        PomStats.hit("unmapBuffer"); PomHot.hit("unmapBuf"); ci.cancel();
    }
    @Inject(method = "_glDeleteBuffers", at = @At("HEAD"), cancellable = true)
    private static void pom$delBuf(int id, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.delTrace("DELBUF", id); PomFacade.bufSizes.remove(id); PomFacade.BUFFERS.release(id);
        // GL 语义：删除已绑 buffer→绑定点归 0（ELEMENT_ARRAY 归属当前 VAO——记录与影子同步）
        if (PomFacade.boundBuf[0] == id) PomFacade.boundBuf[0] = 0;
        if (PomFacade.boundBuf[1] == id) {
            PomFacade.boundBuf[1] = 0;
            PomFacade.vao().indexBuf(0);
        }
        PomStats.hit("delBuf"); PomHot.hit("delBuf"); ci.cancel(); }
    @Inject(method = "_glGenBuffers", at = @At("HEAD"), cancellable = true)
    private static void pom$genBuf(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; PomStats.hit("genBuf"); cir.setReturnValue(PomFacade.genBuf()); }
    @Inject(method = "_glBindVertexArray", at = @At("HEAD"), cancellable = true)
    private static void pom$bindVao(int id, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.boundVao = id;
        // ELEMENT_ARRAY 影子跟随 VAO 快照（GL 语义）
        PomFacade.boundBuf[1] = PomFacade.vao().indexBuf();
        PomStats.hit("bindVao"); PomHot.hit("bindVao"); ci.cancel(); }
    @Inject(method = "_glDeleteVertexArrays", at = @At("HEAD"), cancellable = true)
    private static void pom$delVao(int id, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomStats.delTrace("DELVAO", id);
        if (PomFacade.boundVao == id) {          // GL 语义：删除已绑 VAO→绑定点归 0
            PomFacade.boundVao = 0;
            PomFacade.boundBuf[1] = PomFacade.vao().indexBuf();
        }
        PomFacade.VAOS.remove(id); PomStats.hit("delVao"); PomHot.hit("delVao"); ci.cancel(); }
    @Inject(method = "_glGenVertexArrays", at = @At("HEAD"), cancellable = true)
    private static void pom$genVao(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; PomStats.hit("genVao"); cir.setReturnValue(PomFacade.genVao()); }

    // ---- FBO 组（gen/check 为无下划线名）----
    @Inject(method = "glGenFramebuffers", at = @At("HEAD"), cancellable = true)
    private static void pom$genFbo(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; PomStats.hit("genFbo"); cir.setReturnValue(PomFacade.genFbo()); }
    @Inject(method = "_glDeleteFramebuffers", at = @At("HEAD"), cancellable = true)
    private static void pom$delFbo(int id, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.delTrace("DELFBO", id);
        // GL 语义：删除已绑 FBO→read/draw 绑定点归 0
        if (PomFacade.readFbo == id) PomFacade.readFbo = 0;
        if (PomFacade.drawFbo == id) PomFacade.drawFbo = 0;
        PomFacade.delFbo(id); PomStats.hit("delFbo"); PomHot.hit("delFbo"); ci.cancel(); }
    @Inject(method = "_glBindFramebuffer", at = @At("HEAD"), cancellable = true)
    private static void pom$bindFbo(int target, int fbo, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (target == 36008) PomFacade.readFbo = fbo;
        else if (target == 36009) PomFacade.drawFbo = fbo;
        else PomFacade.readFbo = PomFacade.drawFbo = fbo;
        PomStats.hit("bindFbo"); PomHot.hit("bindFbo");
        if (fbo == 0) PomStats.hit("bind0"); // I-5：unbindWrite→bind(0) 是否仍在执行
        ci.cancel();
    }
    @Inject(method = "getBoundFramebuffer", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$boundFbo(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; cir.setReturnValue(PomFacade.drawFbo); }
    @Inject(method = "_glFramebufferTexture2D", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$fboTex2D(int target, int attachment, int texTarget, int texture,
                                     int level, CallbackInfo ci) { if (!PomFacade.active()) return;
        // target 36008→readFbo，36160/36009→drawFbo；G4：level 入档，cube-face→slice
        int fbo = target == 36008 ? PomFacade.readFbo : PomFacade.drawFbo;
        int slice = (texTarget >= 34069 && texTarget <= 34074) ? texTarget - 34069 : 0;
        PomFacade.fboAttachTexture(fbo, attachment, texture, level, slice);
        PomStats.hit("fboTex2D"); ci.cancel();
    }
    @Inject(method = "_glFramebufferRenderbuffer", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$fboRb(CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("fboRb"); ci.cancel(); }
    @Inject(method = "glCheckFramebufferStatus", at = @At("HEAD"), cancellable = true)
    private static void pom$fboStatus(int target, CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; PomStats.hit("fboStatus"); cir.setReturnValue(36053); }
    @Inject(method = "_glBlitFrameBuffer", at = @At("HEAD"), cancellable = true)
    private static void pom$blitFbo(int sx0, int sy0, int sx1, int sy1, int dx0, int dy0,
                                    int dx1, int dy1, int mask, int filter, CallbackInfo ci) {
        if (!PomFacade.active()) return;
        com.pixelonmetal.facade.PomDrawEngine.blitFramebuffer(sx0, sy0, sx1, sy1,
                dx0, dy0, dx1, dy1, mask, filter);
        ci.cancel();
    }
    // glGenRenderbuffers 返回 int，由下方 pom$genRb（CallbackInfoReturnable）单独处理，不在此列
    @Inject(method = {"_glBindRenderbuffer", "_glRenderbufferStorage"},
            at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$renderbuffer(CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("renderbuffer"); ci.cancel(); }
    @Inject(method = "glGenRenderbuffers", at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$genRb(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; cir.setReturnValue(PomFacade.genBuf()); }

    // ---- shader 组（gen/check/log 为无下划线名，全假成功）----
    @Inject(method = "glCreateShader", at = @At("HEAD"), cancellable = true)
    private static void pom$createShader(int type, CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; PomStats.hit("createShader"); cir.setReturnValue(PomFacade.genShader()); }
    @Inject(method = "glDeleteShader", at = @At("HEAD"), cancellable = true)
    private static void pom$delShader(int id, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("delShader"); ci.cancel(); }
    @Inject(method = "glShaderSource", at = @At("HEAD"), cancellable = true)
    private static void pom$shaderSrc(int id, List<String> src, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("shaderSrc"); ci.cancel(); }
    @Inject(method = "glCompileShader", at = @At("HEAD"), cancellable = true)
    private static void pom$compile(int id, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("compileShader"); ci.cancel(); }
    @Inject(method = "glGetShaderi", at = @At("HEAD"), cancellable = true)
    private static void pom$getShaderi(int id, int pname, CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; cir.setReturnValue(1); }
    @Inject(method = "glGetShaderInfoLog", at = @At("HEAD"), cancellable = true)
    private static void pom$shaderLog(int id, int len, CallbackInfoReturnable<String> cir) { if (!PomFacade.active()) return; cir.setReturnValue(""); }
    @Inject(method = "glCreateProgram", at = @At("HEAD"), cancellable = true)
    private static void pom$createProg(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; PomStats.hit("createProgram"); cir.setReturnValue(PomFacade.genProgram()); }
    @Inject(method = "glAttachShader", at = @At("HEAD"), cancellable = true)
    private static void pom$attach(int p, int s, CallbackInfo ci) { if (!PomFacade.active()) return; ci.cancel(); }
    @Inject(method = "_glBindAttribLocation", at = @At("HEAD"), cancellable = true)
    private static void pom$bindAttr(int p, int i, CharSequence n, CallbackInfo ci) { if (!PomFacade.active()) return; ci.cancel(); }
    @Inject(method = "glLinkProgram", at = @At("HEAD"), cancellable = true)
    private static void pom$link(int p, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("linkProgram"); ci.cancel(); }
    @Inject(method = "glGetProgrami", at = @At("HEAD"), cancellable = true)
    private static void pom$getProgi(int p, int pname, CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; cir.setReturnValue(1); }
    @Inject(method = "glGetProgramInfoLog", at = @At("HEAD"), cancellable = true)
    private static void pom$progLog(int p, int len, CallbackInfoReturnable<String> cir) { if (!PomFacade.active()) return; cir.setReturnValue(""); }
    @Inject(method = "glDeleteProgram", at = @At("HEAD"), cancellable = true)
    private static void pom$delProg(int p, CallbackInfo ci) { if (!PomFacade.active()) return; ci.cancel(); }
    @Inject(method = "_glUseProgram", at = @At("HEAD"), cancellable = true)
    private static void pom$useProg(int p, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.currentProgram = p; PomStats.hit("useProgram"); PomHot.hit("useProg"); ci.cancel(); }
    @Inject(method = "_glGetUniformLocation", at = @At("HEAD"), cancellable = true)
    private static void pom$uniformLoc(int p, CharSequence n, CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return;
        // P1b：program 未登记（ctor 内 updateLocations 早于 ctor-RETURN build）→ 假 id ≥0，
        // 保证 uniformMap 全量收录、MODEL_VIEW_MATRIX 等字段非 null；
        // 已登记 → sampler→unit / 布局命中→std140 offset / 未命中→-1（vanilla 语义：warn+不入 map）。
        if (com.pixelonmetal.shader.PomPrograms.get(p) == null) {
            cir.setReturnValue(PomFacade.genUniform());
            return;
        }
        cir.setReturnValue(com.pixelonmetal.shader.PomPrograms.uniformLocation(p, n.toString()));
    }
    // 注意：裸名在此 mixin 版本只命中源码序首个重载——FloatBuffer 重载必须显式签名
    @Inject(method = {"_glUniform1i", "_glUniform1", "_glUniform2", "_glUniform3", "_glUniform4",
            "_glUniform1(ILjava/nio/FloatBuffer;)V", "_glUniform2(ILjava/nio/FloatBuffer;)V",
            "_glUniform3(ILjava/nio/FloatBuffer;)V", "_glUniform4(ILjava/nio/FloatBuffer;)V",
            "_glUniformMatrix2", "_glUniformMatrix3", "_glUniformMatrix4"},
            at = @At("HEAD"), cancellable = true, require = 0)
    private static void pom$uniforms(CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("uniforms"); PomHot.hit("uni"); ci.cancel(); }
    @Inject(method = "_glGetAttribLocation", at = @At("HEAD"), cancellable = true)
    private static void pom$attrLoc(int p, CharSequence n, CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return;
        // P1b：已登记 program → attribLoc 真值（VertexFormat 元素序）；未命中/未登记 → -1/0
        com.pixelonmetal.shader.PomProgram prog = com.pixelonmetal.shader.PomPrograms.get(p);
        if (prog != null) {
            Integer loc = prog.attribLoc().get(n.toString());
            cir.setReturnValue(loc != null ? loc : -1);
            return;
        }
        cir.setReturnValue(0);
    }

    // ---- 顶点/绘制 ----
    @Inject(method = "_vertexAttribPointer", at = @At("HEAD"), cancellable = true)
    private static void pom$attrPtr(int i, int size, int type, boolean norm, int stride, long ptr, CallbackInfo ci) { if (!PomFacade.active()) return;
        // GL 语义：attrib 记录调用时刻的 ARRAY_BUFFER 绑定（boundBuf[0] 快照）
        PomFacade.vao().attribPointer(i, size, type, norm, stride, ptr, PomFacade.boundBuf[0]);
        PomStats.hit("attrPtr"); PomHot.hit("attrPtr"); ci.cancel(); }
    @Inject(method = "_vertexAttribIPointer", at = @At("HEAD"), cancellable = true)
    private static void pom$attrIPtr(int i, int size, int type, int stride, long ptr, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.vao().attribIPointer(i, size, type, stride, ptr, PomFacade.boundBuf[0]);
        PomStats.hit("attrIPtr"); PomHot.hit("attrPtr"); ci.cancel(); }
    @Inject(method = "_enableVertexAttribArray", at = @At("HEAD"), cancellable = true)
    private static void pom$attrEnable(int i, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.vao().enableAttrib(i, true); PomStats.hit("attrEnable"); PomHot.hit("attrSw"); ci.cancel(); }
    @Inject(method = "_disableVertexAttribArray", at = @At("HEAD"), cancellable = true)
    private static void pom$attrDisable(int i, CallbackInfo ci) { if (!PomFacade.active()) return;
        PomFacade.vao().enableAttrib(i, false); PomStats.hit("attrDisable"); PomHot.hit("attrSw"); ci.cancel(); }
    @Inject(method = "_drawElements", at = @At("HEAD"), cancellable = true)
    private static void pom$draw(int mode, int count, int type, long offset, CallbackInfo ci) { if (!PomFacade.active()) return;
        // P1c：UBO 下发收进 draw 编排器内部（enc 懒开后走 PomPrograms.flush）
        com.pixelonmetal.facade.PomDrawEngine.drawElements(mode, count, type, offset);
        ci.cancel(); }

    // ---- 查询 ----
    @Inject(method = "_readPixels(IIIIIILjava/nio/ByteBuffer;)V", at = @At("HEAD"), cancellable = true)
    private static void pom$readPixelsBB(int x, int y, int w, int h, int format, int type, ByteBuffer buf, CallbackInfo ci) {
        if (!PomFacade.active()) return;
        // P2-M4：真读回 readFbo 颜色附件（GL 底向原点→行序翻转）。
        if (buf != null && pom$readPixelsReal(x, y, w, h, format, type,
                MemoryUtil.memAddress(buf))) { ci.cancel(); return; }
        if (buf != null) { while (buf.hasRemaining()) buf.put((byte) 0); buf.rewind(); }
        PomStats.hit("readPixels"); PomHot.hit("readPx"); ci.cancel();
    }
    @Inject(method = "_readPixels(IIIIIIJ)V", at = @At("HEAD"), cancellable = true)
    private static void pom$readPixelsRaw(int x, int y, int w, int h, int format, int type, long ptr, CallbackInfo ci) { if (!PomFacade.active()) return;
        if (pom$readPixelsReal(x, y, w, h, format, type, ptr)) { ci.cancel(); return; }
        // P2-M2：按调用方 format/type 求 bpp——恒 4 会对窄格式请求写越界。
        PomFacade.zeroReadback(ptr, (long) w * h * PomFacade.glFormatBytes(format, type)); PomHot.hit("readPx"); ci.cancel();
    }

    /** readPixels 公共实装：readFbo 的 color0 附件 → GPU 读回。
     *  附件 GL 布局（行号=GL y）→ 底向上输出=存储序直读，flipY=false。 */
    private static boolean pom$readPixelsReal(int x, int y, int w, int h,
                                              int format, int type, long ptr) {
        com.pixelonmetal.backend.PomFramebuffer fb = PomFacade.FBOS.lookup(PomFacade.readFbo);
        if (fb == null) return false;
        int texId = (int) fb.colorTex(0);
        com.pixelonmetal.backend.PomTexture t = PomFacade.resolveTex(texId);
        if (t == null || t.handle() == 0 || t.released()) return false;
        int bpp = PomFacade.glFormatBytes(format, type);
        if (x < 0 || y < 0 || x + w > t.width() || y + h > t.height()) return false;
        // R9：GL 请求序 vs MTL 存储序转换（BGRA 存 + RGBA 请求=R/B 换序；
        // 截图 F2 的色偏防护）。异构 bpp 组合在 readbackTex 内判 readbackFmt。
        return PomFacade.readbackTex(t.handle(), 0, x, y, w, h, bpp,
                t.width(), t.height(), ptr, false,
                PomFacade.mtlFormatBytes(t.format()),
                PomFacade.readbackSwapRB(t.format(), format));
    }
    @Inject(method = "_getError", at = @At("HEAD"), cancellable = true)
    private static void pom$getError(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return;
        int e = PomFacade.lastError; PomFacade.lastError = 0; cir.setReturnValue(e);
    }
    @Inject(method = "_getString", at = @At("HEAD"), cancellable = true)
    private static void pom$getString(int pname, CallbackInfoReturnable<String> cir) { if (!PomFacade.active()) return; cir.setReturnValue(PomFacade.getString(pname)); }
    @Inject(method = "_getInteger", at = @At("HEAD"), cancellable = true)
    private static void pom$getInteger(int pname, CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; cir.setReturnValue(PomFacade.getInteger(pname)); }

    // ---- Task 8 补全组（NO_API 前置：GlStateManager 顶层方法全封口）----
    @Inject(method = "_getActiveTexture", at = @At("HEAD"), cancellable = true)
    private static void pom$getActiveTex(CallbackInfoReturnable<Integer> cir) { if (!PomFacade.active()) return; cir.setReturnValue(PomFacade.activeTexture + 33984); }
    @Inject(method = "_deleteTextures", at = @At("HEAD"), cancellable = true)
    private static void pom$delTexs(int[] ids, CallbackInfo ci) {
        if (!PomFacade.active()) return;
        for (int id : ids) {
            PomFacade.texDims.remove(id); PomFacade.TEXTURES.release(id);
            PomFacade.dropTexParams(id);
            for (int u = 0; u < PomFacade.MAX_TEX_UNITS; u++)
                if (PomFacade.boundTex[u] == id) PomFacade.boundTex[u] = 0;
        }
        PomStats.hit("delTexs"); PomHot.add("delTex", ids.length); ci.cancel();
    }
    @Inject(method = "_glDeleteRenderbuffers", at = @At("HEAD"), cancellable = true)
    private static void pom$delRb(int id, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("delRb"); PomHot.hit("delRb"); ci.cancel(); }
    @Inject(method = "glActiveTexture", at = @At("HEAD"), cancellable = true)
    private static void pom$glActiveTex(int t, CallbackInfo ci) { if (!PomFacade.active()) return;
        // 裸 GL 入口同语义：绕 tracker 直改单元（影子=真状态，直调不更新会让 boundTex 写错单元）
        PomFacade.activeTexture = t - 33984; PomStats.hit("glActiveTex"); PomHot.hit("actTex"); ci.cancel(); }
    @Inject(method = "glBlendFuncSeparate", at = @At("HEAD"), cancellable = true)
    private static void pom$glBlendSep(int a, int b, int c, int d, CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("glBlendSep"); ci.cancel(); }
    // diffuse 系列纯 Java：变换矩阵 + RenderSystem.setShaderLights 填充 shaderLightDirections，
    // ShaderInstance.apply → setupShaderLights 读它上 LIGHT0/1_DIRECTION uniform。整吞会留 null → 世界 NPE。
    @Inject(method = {"setupGui3DDiffuseLighting", "setupGuiFlatDiffuseLighting", "setupLevelDiffuseLighting"},
            at = @At("HEAD"), require = 0)
    private static void pom$diffuse(CallbackInfo ci) { if (!PomFacade.active()) return; PomStats.hit("diffuse"); }
    /** _upload 语义复现（P1c 审计 I-1）：pixelStore 临时态→texSubImage→onDone 必走
     *  finally（NativeImage STB buffer 回还）。此前整吞 → unihex 字形上传全丢。 */
    @Inject(method = "upload", at = @At("HEAD"), cancellable = true)
    private static void pom$upload(int level, int xo, int yo, int w, int h, NativeImage.Format fmt,
                                   IntBuffer buf, Consumer<IntBuffer> onDone, CallbackInfo ci) {
        if (!PomFacade.active()) return;
        PomStats.hit("upload");
        PomFacade.unpackRowLength = w;
        PomFacade.unpackSkipPixels = 0;
        PomFacade.unpackSkipRows = 0;
        fmt.setUnpackPixelStoreState(); // → _pixelStore(3317) 走拦截壳写 alignment 影子
        try {
            int unit = PomFacade.activeTexture; // 越界单元防 AIOOBE（≥16/负数安全丢）
            if (unit >= 0 && unit < PomFacade.MAX_TEX_UNITS) {
                PomFacade.enqueueTexUpload(PomFacade.boundTex[unit],
                        level, xo, yo, w, h, fmt.glFormat(), 5121, MemoryUtil.memAddress(buf));
            }
        } finally {
            if (onDone != null) onDone.accept(buf);
        }
        ci.cancel();
    }
}
