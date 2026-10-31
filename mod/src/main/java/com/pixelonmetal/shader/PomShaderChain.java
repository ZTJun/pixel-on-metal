package com.pixelonmetal.shader;

import com.pixelonmetal.bridge.PomBridge;
import com.pixelonmetal.diag.PomState;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;
import org.lwjgl.util.spvc.SpvcReflectedResource;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.util.shaderc.Shaderc.*;
import static org.lwjgl.util.spvc.Spvc.*;

/**
 * 编译链：变换后 GLSL → SPIR-V（lwjgl-shaderc）→ MSL（lwjgl-spvc）→
 * 桥就绪后 pomLibCreate/pomFnCreate("main0") 懒物化（spec 风险7：ctor 可早于 bridge READY）。
 * spvc 选项照抄 MU spirvToMsl：platform=macOS、MSL 4.0、DECORATION_BINDING、
 * TEXTURE_BUFFER_NATIVE、FLIP_VERTEX_Y、POINT_SIZE_BUILTIN=false（vanilla 无 point 拓扑），
 * 外加 FIXUP_DEPTH_CONVENTION（R6 clip-z）。
 * 资源映射不用隐式 decoration——每资源走 spvc_msl_add_resource_binding 显式映射（R7/I-6）。
 * stage 缓存键=变换后 GLSL 全文——同名共享源跨 ShaderInstance 天然去重（ehx.a.c() 同构）。
 */
public final class PomShaderChain {
    private PomShaderChain() {}

    /** 单 stage 编译产物：msl 恒有；lib/fn 待桥 READY 物化（0=未物化/-1=失败）。 */
    public static final class Stage {
        public final String glsl;
        public final String msl;
        public final boolean vertex;
        private long lib, fn;
        private int refs;
        private boolean dead;

        Stage(String glsl, String msl, boolean vertex) {
            this.glsl = glsl; this.msl = msl; this.vertex = vertex;
        }

        /** @return fn 句柄；桥未 READY 返 0（调用方按未物化跳过），失败返 -1。 */
        public synchronized long function() {
            if (fn != 0) return fn;
            if (dead || PomBridge.state() != PomBridge.State.READY) return 0;
            long t0 = com.pixelonmetal.facade.PomStall.begin();
            lib = PomBridge.pomLibCreate(PomBridge.device(), msl);
            com.pixelonmetal.facade.PomStall.end(t0, "lib");
            if (lib == 0) {
                dead = true;
                PomState.markKV("SHADER_LIB_FAIL", PomBridge.pomLastErrorMessage());
                return -1;
            }
            t0 = com.pixelonmetal.facade.PomStall.begin();
            fn = PomBridge.pomFnCreate(lib, "main0"); // SPIRV-Cross MSL 入口名恒 main0
            com.pixelonmetal.facade.PomStall.end(t0, "fn");
            if (fn == 0) {
                dead = true;
                PomState.markKV("SHADER_FN_FAIL", PomBridge.pomLastErrorMessage());
                PomBridge.pomRelease(lib);
                lib = 0;
                return -1;
            }
            return fn;
        }

        public synchronized void addRef() { refs++; }

        /** 引用归零释放 lib/fn 并摘除 CACHE（B-2：僵尸残留会让 F3+T 重载
         *  命中 dead stage → function() 恒 0 永远无法物化）。 */
        public synchronized void release() {
            // B2：dead stage 到零引用时也必须摘除——旧写法 `|| dead` 会把
            // 失败 stage 永留 CACHE，重载/重建同 GLSL 命中僵尸 → 永久 drawSkip。
            if (--refs > 0) return;
            dead = true;
            synchronized (PomShaderChain.class) { CACHE.remove(glsl, this); }
            if (fn != 0) { PomBridge.pomRelease(fn); fn = 0; }
            if (lib != 0) { PomBridge.pomRelease(lib); lib = 0; }
        }

        public boolean isVertex() { return vertex; }
    }

    private static final Map<String, Stage> CACHE = new HashMap<>();
    private static long shadercCompiler = 0, shadercOptions = 0;

    private static volatile boolean nativesChecked;

    /** prod -all.jar 内嵌 LWJGL natives（/natives/lwjgl/*.dylib，jarJar 任务注入）：
     *  抽取到 tmpdir + System.load（直绑 JNI 可用）+ **逐库
     *  Configuration.{SHADERC,SPVC}_LIBRARY_NAME=抽取后绝对路径**——后者是 prod
     *  必需：LWJGL Library.loadNative 的资源探测期望 classpath bundled 布局
     *  （macos/arm64/org/lwjgl/…）或根裸名，jar 内 /natives/lwjgl/ 均不匹配；
     *  loadedLibraryNames 记 canonical path 也不认裸 dlopen 镜像——不设 *_LIBRARY_NAME
     *  则 Shaderc.<clinit> 必抛 UnsatisfiedLinkError、shader 链静默全灭
     *  （external-audit-java D1 实证）。绝对路径配置优先于一切探测，零副作用。
     *  dev 下资源不存在 → 全程 no-op。 */
    private static void ensureNatives() {
        if (nativesChecked) return;
        nativesChecked = true;
        Path dir = null;
        String[] libs = {"libshaderc.dylib", "libspirv-cross.dylib"};
        String[] paths = new String[libs.length];
        for (int i = 0; i < libs.length; i++) {
            try (InputStream in = PomShaderChain.class.getResourceAsStream(
                    "/natives/lwjgl/" + libs[i])) {
                if (in == null) continue;
                if (dir == null) {
                    dir = Path.of(System.getProperty("java.io.tmpdir"),
                            "pom-" + ProcessHandle.current().pid());
                    Files.createDirectories(dir);
                }
                Path out = dir.resolve(libs[i]);
                Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                out.toFile().setExecutable(true);
                paths[i] = out.toAbsolutePath().toString();
                System.load(paths[i]);
            } catch (Throwable t) {
                PomState.markKV("NATIVES_FAIL", libs[i] + " " + t);
            }
        }
        try {
            if (paths[0] != null)
                org.lwjgl.system.Configuration.SHADERC_LIBRARY_NAME.set(paths[0]);
            if (paths[1] != null)
                org.lwjgl.system.Configuration.SPVC_LIBRARY_NAME.set(paths[1]);
        } catch (Throwable t) {
            PomState.markKV("NATIVES_FAIL", "library_name " + t);
        }
    }

    /** 全链入口：GLSL→spv→msl→缓存 Stage（引用计数 +1）。失败返 null（已记 PomState）。 */
    public static synchronized Stage compile(String glsl, boolean vertex, String dbgName,
                                             List<PomGlslTransform.ResBind> binds) {
        ensureNatives(); // 必须先于 shaderc_compiler_initialize 的 Shaderc.<clinit>
        Stage hit = CACHE.get(glsl);
        if (hit != null) { hit.addRef(); return hit; }
        try {
            ByteBuffer spv = toSpirv(glsl, vertex, dbgName);
            if (spv == null) return null;
            String msl;
            try {
                msl = toMsl(spv, binds, dbgName);
            } finally {
                MemoryUtil.memFree(spv);
            }
            if (msl == null) return null;
            Stage s = new Stage(glsl, msl, vertex);
            s.addRef();
            CACHE.put(glsl, s);
            return s;
        } catch (Throwable t) {
            PomState.markKV("SHADER_CHAIN_FAIL", dbgName + " " + t);
            return null;
        }
    }

    public static synchronized void release(Stage s) { if (s != null) s.release(); }

    private static boolean initShaderc() {
        if (shadercCompiler != 0) return true;
        shadercCompiler = shaderc_compiler_initialize();
        if (shadercCompiler == 0) return false;
        shadercOptions = shaderc_compile_options_initialize();
        if (shadercOptions == 0) return false;
        shaderc_compile_options_set_source_language(shadercOptions, shaderc_source_language_glsl);
        shaderc_compile_options_set_target_env(shadercOptions,
                shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_0);
        shaderc_compile_options_set_target_spirv(shadercOptions, shaderc_spirv_version_1_0);
        shaderc_compile_options_set_auto_map_locations(shadercOptions, true);
        // P2d #3 钉死：optimization=performance（SPIR-V 方言不随默认值漂移；
        // 语义不变，SPVC 输入质量稳定）
        shaderc_compile_options_set_optimization_level(shadercOptions,
                shaderc_optimization_level_performance);
        return true;
    }

    private static ByteBuffer toSpirv(String glsl, boolean vertex, String dbgName) {
        if (!initShaderc()) {
            PomState.markKV("SHADERC_FAIL", "init");
            return null;
        }
        long result = shaderc_compile_into_spv(shadercCompiler, glsl,
                vertex ? shaderc_glsl_vertex_shader : shaderc_glsl_fragment_shader,
                dbgName, "main", shadercOptions);
        if (result == 0) {
            PomState.markKV("SHADERC_FAIL", dbgName + " null-result");
            return null;
        }
        try {
            if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
                PomState.markKV("SHADERC_FAIL", dbgName + " " + shaderc_result_get_error_message(result));
                return null;
            }
            ByteBuffer bytes = shaderc_result_get_bytes(result);
            ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining());
            copy.put(bytes);
            copy.flip();
            return copy;
        } finally {
            shaderc_result_release(result);
        }
    }

    /** SPV→MSL：FIXUP_DEPTH_CONVENTION 必设（R6 clip-z epilogue 自动改写）。 */
    private static String toMsl(ByteBuffer spirv, List<PomGlslTransform.ResBind> binds, String dbgName) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer words = spirv.asIntBuffer();
            if (words.remaining() < 5 || words.get(0) != 0x07230203) {
                PomState.markKV("SPVC_FAIL", dbgName + " bad-spirv magic");
                return null;
            }
            PointerBuffer pContext = stack.mallocPointer(1);
            if (spvc_context_create(pContext) != SPVC_SUCCESS) return null;
            long context = pContext.get(0);
            try {
                PointerBuffer pIr = stack.mallocPointer(1);
                check(context, spvc_context_parse_spirv(context, words, words.remaining(), pIr),
                        dbgName, "parse_spirv");

                PointerBuffer pCompiler = stack.mallocPointer(1);
                check(context, spvc_context_create_compiler(context, SPVC_BACKEND_MSL,
                        pIr.get(0), SPVC_CAPTURE_MODE_COPY, pCompiler), dbgName, "create_compiler");
                long compiler = pCompiler.get(0);

                PointerBuffer pOptions = stack.mallocPointer(1);
                check(context, spvc_compiler_create_compiler_options(compiler, pOptions),
                        dbgName, "create_options");
                long options = pOptions.get(0);
                check(context, spvc_compiler_options_set_uint(options,
                        SPVC_COMPILER_OPTION_MSL_PLATFORM, SPVC_MSL_PLATFORM_MACOS), dbgName, "platform");
                check(context, spvc_compiler_options_set_uint(options,
                        SPVC_COMPILER_OPTION_MSL_VERSION, 30000), dbgName, "msl_version"); // MSL 3.0：SPVC 十进制编码 major*10000（spirv_cross_c.h）；P2 域锁定 Metal 3
                check(context, spvc_compiler_options_set_bool(options,
                        SPVC_COMPILER_OPTION_MSL_ENABLE_DECORATION_BINDING, true), dbgName, "deco_bind");
                check(context, spvc_compiler_options_set_bool(options,
                        SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE, true), dbgName, "tex_buf");
                check(context, spvc_compiler_options_set_bool(options,
                        SPVC_COMPILER_OPTION_FLIP_VERTEX_Y, true), dbgName, "flip_y");
                check(context, spvc_compiler_options_set_bool(options,
                        SPVC_COMPILER_OPTION_FIXUP_DEPTH_CONVENTION, true), dbgName, "fixup_z");
                check(context, spvc_compiler_options_set_bool(options,
                        SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_BUILTIN, false), dbgName, "point_size");
                check(context, spvc_compiler_install_compiler_options(compiler, options),
                        dbgName, "install_options");

                remapBindings(stack, context, compiler, binds, dbgName);

                PointerBuffer pSource = stack.mallocPointer(1);
                check(context, spvc_compiler_compile(compiler, pSource), dbgName, "compile");
                return MemoryUtil.memUTF8(pSource.get(0));
            } finally {
                spvc_context_destroy(context);
            }
        }
    }

    /** (stage,set,binding)→MSL index 显式映射：UBO→buffer29，samplerK→texture/sampler unit。 */
    private static void remapBindings(MemoryStack stack, long context, long compiler,
                                      List<PomGlslTransform.ResBind> binds, String dbgName) {
        Map<Integer, PomGlslTransform.ResBind> byBinding = new HashMap<>();
        for (PomGlslTransform.ResBind b : binds) byBinding.put(b.binding(), b);
        PointerBuffer pResources = stack.mallocPointer(1);
        check(context, spvc_compiler_create_shader_resources(compiler, pResources), dbgName, "resources");
        long resources = pResources.get(0);
        int stage = spvc_compiler_get_execution_model(compiler);
        PointerBuffer pList = stack.mallocPointer(1), pCount = stack.mallocPointer(1);
        for (int type : new int[]{SPVC_RESOURCE_TYPE_UNIFORM_BUFFER, SPVC_RESOURCE_TYPE_SAMPLED_IMAGE,
                SPVC_RESOURCE_TYPE_SEPARATE_IMAGE, SPVC_RESOURCE_TYPE_SEPARATE_SAMPLERS}) {
            check(context, spvc_resources_get_resource_list_for_type(resources, type, pList, pCount),
                    dbgName, "res_list_" + type);
            int count = (int) pCount.get(0);
            if (count == 0) continue;
            SpvcReflectedResource.Buffer list = SpvcReflectedResource.create(pList.get(0), count);
            for (int i = 0; i < count; i++) {
                int binding = spvc_compiler_get_decoration(compiler, list.get(i).id(), Spv.SpvDecorationBinding);
                PomGlslTransform.ResBind rb = byBinding.get(binding);
                if (rb == null) continue; // 未映射资源：decoration binding 兜底
                SpvcMslResourceBinding msl = SpvcMslResourceBinding.malloc(stack);
                spvc_msl_resource_binding_init(msl);
                msl.stage(stage)
                        .desc_set(spvc_compiler_get_decoration(compiler, list.get(i).id(), Spv.SpvDecorationDescriptorSet))
                        .binding(binding)
                        .msl_buffer(rb.buf()).msl_texture(rb.tex()).msl_sampler(rb.smp());
                check(context, spvc_compiler_msl_add_resource_binding(compiler, msl),
                        dbgName, "bind_" + binding);
            }
        }
    }

    private static void check(long context, int result, String dbgName, String stage) {
        if (result != SPVC_SUCCESS) {
            String err = context != 0 ? spvc_context_get_last_error_string(context) : "ctx";
            PomState.markKV("SPVC_FAIL", dbgName + " " + stage + " rc=" + result + " " + err);
            throw new IllegalStateException("spvc " + stage + " rc=" + result);
        }
    }
}
