// SPDX-License-Identifier: GPL-3.0-or-later
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeSet;

import org.lwjgl.PointerBuffer;
import org.lwjgl.Version;
import org.lwjgl.glfw.Callbacks;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.glfw.GLFWVulkan;
import org.lwjgl.opengl.GL;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkExtensionProperties;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.glfw.GLFWNativeWayland.*;
import static org.lwjgl.opengl.GL32C.*;

/** Standalone guest diagnostic. No launcher, account, world or application state. */
public final class WindowProbe {
    private static String stage = "runtime";
    private static int error;

    private static void field(String name, Object value) {
        System.out.println("OE_WINDOW " + name + "=" + String.valueOf(value).replaceAll("[\\r\\n]", " "));
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException(stage);
    }

    // Instance extensions alone do not establish a working Vulkan device or swapchain.
    private static void extensions() {
        Set<String> available = new TreeSet<>();
        Set<String> required = new TreeSet<>();
        try {
            PointerBuffer names = GLFWVulkan.glfwGetRequiredInstanceExtensions();
            if (names != null) {
                while (names.hasRemaining()) required.add(names.getStringUTF8());
            }
            int[] count = new int[1];
            require(VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, count, null) == 0);
            require(count[0] > 0 && count[0] <= 1024);
            try (VkExtensionProperties.Buffer items = VkExtensionProperties.calloc(count[0])) {
                require(VK10.vkEnumerateInstanceExtensionProperties((ByteBuffer) null, count, items) == 0);
                for (int i = 0; i < count[0]; i++) available.add(items.get(i).extensionNameString());
            }
        } catch (RuntimeException | LinkageError e) {
            field("vkQueryError", e.getClass().getSimpleName());
        }
        field("vkRequired", String.join(",", required));
        field("vkAvailable", String.join(",", available));
        field("vkWaylandExtensions", required.contains("VK_KHR_wayland_surface")
                && required.contains("VK_KHR_surface") && available.containsAll(required));
    }

    private static long window(boolean strict) {
        glfwDefaultWindowHints();
        glfwWindowHint(GLFW_CLIENT_API, GLFW_OPENGL_API);
        glfwWindowHint(GLFW_CONTEXT_CREATION_API, GLFW_EGL_CONTEXT_API);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, strict ? 2 : 0);
        if (strict) glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
        glfwWindowHint(GLFW_DECORATED, GLFW_FALSE);
        glfwWindowHint(GLFW_RESIZABLE, GLFW_FALSE);
        error = 0;
        return glfwCreateWindow(960, 540, "Orchestella GL probe", 0, 0);
    }

    private static void mappings() throws Exception {
        Set<String> pending = new TreeSet<>(Set.of("liblwjgl.so", "libglfw.so", "liblwjgl_opengl.so"));
        for (String line : Files.readAllLines(Path.of("/proc/self/maps"))) {
            String[] cols = line.split("\\s+", 6);
            if (cols.length != 6 || !cols[1].contains("x") || !cols[5].startsWith("/")) continue;
            Path path = Path.of(cols[5]);
            String name = path.getFileName().toString();
            if (!pending.contains(name)) continue;
            if (!Files.getAttribute(path, "unix:ino").toString().equals(cols[4])) continue;
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path));
            field(name, HexFormat.of().formatHex(digest));
            pending.remove(name);
        }
        field("mapped", pending.isEmpty());
    }

    // Compare the advertised strings with Mesa 25.0.7's desktop 3.2 checks.
    // A name alone cannot prove functionality. Never infer a higher GL version here.
    private static void diagnose31() {
        Set<String> absent = new TreeSet<>(Set.of("GL_ARB_depth_clamp",
                "GL_ARB_draw_elements_base_vertex", "GL_ARB_fragment_coord_conventions",
                "GL_EXT_provoking_vertex", "GL_ARB_seamless_cube_map", "GL_ARB_sync",
                "GL_ARB_texture_multisample", "GL_EXT_vertex_array_bgra"));
        int count = glGetInteger(GL_NUM_EXTENSIONS);
        for (int i = 0; i < count; i++) absent.remove(glGetStringi(GL_EXTENSIONS, i));
        field("mesa32NotListed", String.join(",", absent));
    }

    static final class Input {
        boolean down, up, left, right, scroll, relative, released, captured;
        boolean leftDown, rightDown, focused, interruptedCapture, cursorRestored;
        int focusLoss, focusRegain;
        double x, y;

        private void resetSequence() {
            down = up = captured = released = false;
            leftDown = rightDown = left = right = scroll = relative = false;
        }

        void focus(boolean active) {
            if (active == focused) return;
            focused = active;
            if (!active) {
                focusLoss++;
                interruptedCapture = captured;
                cursorRestored = false;
                resetSequence();
            } else if (focusRegain < focusLoss) {
                focusRegain++;
            }
        }

        void recordCursorRestore(boolean normal) {
            cursorRestored = normal;
            if (!normal) interruptedCapture = false;
        }

        void capture(boolean disabled, double cx, double cy) {
            resetSequence();
            if (!focused || !disabled) return;
            down = captured = true;
            x = cx;
            y = cy;
        }

        void release(boolean normal) {
            released = captured && normal;
            captured = false;
        }

        boolean complete() {
            return focused && down && up && left && right && scroll && relative && released;
        }

        String recovery() {
            // An initial focus event or an idle focus cycle does not test pointer recapture.
            if (focusLoss == 0) return "unmeasured";
            return interruptedCapture && cursorRestored && focusRegain == focusLoss && complete()
                    ? "complete" : "incomplete";
        }

        void watch(long window) {
            focus(glfwGetWindowAttrib(window, GLFW_FOCUSED) == GLFW_TRUE);
            glfwSetWindowFocusCallback(window, (w, active) -> {
                focus(active);
                if (!active) {
                    glfwSetInputMode(w, GLFW_CURSOR, GLFW_CURSOR_NORMAL);
                    recordCursorRestore(glfwGetInputMode(w, GLFW_CURSOR) == GLFW_CURSOR_NORMAL);
                }
            });
            glfwSetKeyCallback(window, (w, key, code, action, mods) -> {
                if (!focused || released) return;
                if (key == GLFW_KEY_W) {
                    if (action == GLFW_PRESS) {
                        glfwSetInputMode(w, GLFW_CURSOR, GLFW_CURSOR_DISABLED);
                        double[] cx = {0}, cy = {0};
                        glfwGetCursorPos(w, cx, cy);
                        capture(glfwGetInputMode(w, GLFW_CURSOR) == GLFW_CURSOR_DISABLED, cx[0], cy[0]);
                    }
                    if (action == GLFW_RELEASE && captured) up = true;
                }
                if (key == GLFW_KEY_ESCAPE && action == GLFW_PRESS && captured) {
                    glfwSetInputMode(w, GLFW_CURSOR, GLFW_CURSOR_NORMAL);
                    release(glfwGetInputMode(w, GLFW_CURSOR) == GLFW_CURSOR_NORMAL);
                }
            });
            glfwSetCursorPosCallback(window, (w, cx, cy) -> {
                if (captured && (cx != x || cy != y)) relative = true;
            });
            glfwSetMouseButtonCallback(window, (w, button, action, mods) -> {
                if (!captured) return;
                if (button == GLFW_MOUSE_BUTTON_LEFT) {
                    if (action == GLFW_PRESS) leftDown = true;
                    if (action == GLFW_RELEASE && leftDown) left = true;
                }
                if (button == GLFW_MOUSE_BUTTON_RIGHT) {
                    if (action == GLFW_PRESS) rightDown = true;
                    if (action == GLFW_RELEASE && rightDown) right = true;
                }
            });
            glfwSetScrollCallback(window, (w, dx, dy) -> {
                if (captured && dy != 0) scroll = true;
            });
        }

        void collect(long window) {
            // Discard events from setup and both frames before installing any input callbacks.
            glfwPollEvents();
            System.err.println("OE_WINDOW_INPUT_READY");
            watch(window);
            double until = glfwGetTime() + 30;
            while (!released && !glfwWindowShouldClose(window) && glfwGetTime() < until) {
                glfwWaitEventsTimeout(0.1);
            }
            field("wPressed", down);
            field("wReleased", up);
            field("left", left);
            field("right", right);
            field("scroll", scroll);
            field("relative", relative);
            field("escape", released);
            field("focusLoss", focusLoss);
            field("focusRegain", focusRegain);
            field("cursorRestored", cursorRestored);
            field("focusRecovery", recovery());
            field("input", complete() ? "complete" : "incomplete");
        }
    }

    private static void layerEvent(int gen, String phase, long elapsedMs) {
        System.out.printf("OE_WINDOW_LAYER {\"gen\":%d,\"phase\":\"%s\",\"elapsedMs\":%d}%n",
                gen, phase, elapsedMs);
        System.out.flush();
    }

    private static void render(long window, boolean strict, boolean input, boolean traceLayers) throws Exception {
        stage = "context";
        glfwMakeContextCurrent(window);
        require(glfwGetCurrentContext() == window);
        GL.createCapabilities();
        field("api", glfwGetWindowAttrib(window, GLFW_CLIENT_API) == GLFW_OPENGL_API ? "opengl" : "other");
        field("egl", glfwGetWindowAttrib(window, GLFW_CONTEXT_CREATION_API) == GLFW_EGL_CONTEXT_API);
        field("vendor", glGetString(GL_VENDOR));
        field("renderer", glGetString(GL_RENDERER));
        field("gl", glGetString(GL_VERSION));
        field("glsl", glGetString(GL_SHADING_LANGUAGE_VERSION));
        int major = glGetInteger(GL_MAJOR_VERSION), minor = glGetInteger(GL_MINOR_VERSION);
        field("version", major + "." + minor);
        boolean profiles = major > 3 || (major == 3 && minor >= 2);
        if (major == 3 && minor == 1) diagnose31();
        field("profile", profiles ? ((glGetInteger(GL_CONTEXT_PROFILE_MASK) & GL_CONTEXT_CORE_PROFILE_BIT) != 0
                ? "core" : "compat") : "pre-3.2");
        stage = "libraries";
        mappings();
        int[] width = {0}, height = {0};
        glfwGetFramebufferSize(window, width, height);
        field("framebuffer", width[0] + "x" + height[0]);
        require(width[0] > 4 && height[0] > 4);
        stage = "shader-fbo";
        try (FrameCheck frame = new FrameCheck()) {
            frame.prepare(strict);
            for (int i = 0; i < 2; i++) {
                int gen = i + 1;
                stage = "frame-" + i;
                long t0 = System.nanoTime();
                if (traceLayers) layerEvent(gen, "render_start", 0);
                frame.render(i, width[0], height[0]);
                if (traceLayers) layerEvent(gen, "render_done", (System.nanoTime() - t0) / 1_000_000L);
                if (traceLayers) {
                    long f0 = System.nanoTime();
                    glFinish();
                    layerEvent(gen, "gl_finish", (System.nanoTime() - f0) / 1_000_000L);
                }
                long s0 = System.nanoTime();
                if (traceLayers) layerEvent(gen, "swap_start", 0);
                glfwSwapBuffers(window);
                if (traceLayers) layerEvent(gen, "swap_done", (System.nanoTime() - s0) / 1_000_000L);
                long p0 = System.nanoTime();
                glfwPollEvents();
                if (traceLayers) layerEvent(gen, "poll_done", (System.nanoTime() - p0) / 1_000_000L);
                require(error == 0 && !glfwWindowShouldClose(window));
                if (i == 0) field("firstCorrectFrame", 0);
            }
            field("verifiedFrames", 2);
            field("verifiedPixels", 2L * width[0] * height[0]);
            stage = "input";
            if (input) new Input().collect(window);
            else {
                field("input", "unmeasured");
                field("focusRecovery", "unmeasured");
            }
            require(error == 0);
            stage = "release";
        }
    }

    private static void probe(boolean input, boolean traceLayers) throws Exception {
        field("java", Runtime.version().feature());
        field("runtime", Runtime.version());
        field("arch", System.getProperty("os.arch"));
        field("lwjgl", Version.VERSION_MAJOR + "." + Version.VERSION_MINOR + "." + Version.VERSION_REVISION);
        stage = "glfw-init";
        GLFWErrorCallback errors = GLFWErrorCallback.create((code, description) -> error = code);
        glfwSetErrorCallback(errors);
        long handle = 0;
        try {
            field("glfw", glfwGetVersionString());
            glfwInitHint(GLFW_PLATFORM, GLFW_PLATFORM_WAYLAND);
            // Keep this undecorated test surface on GLFW's own xdg-shell path.
            glfwInitHint(GLFW_WAYLAND_LIBDECOR, GLFW_WAYLAND_DISABLE_LIBDECOR);
            require(glfwInit());
            require(glfwGetPlatform() == GLFW_PLATFORM_WAYLAND && glfwGetWaylandDisplay() != 0);
            field("platform", "wayland");
            extensions();
            stage = "create-window";
            handle = window(true);
            boolean strict = handle != 0;
            field("strict", strict);
            if (!strict) {
                field("strictError", error);
                handle = window(false);
            }
            require(handle != 0 && glfwGetWaylandWindow(handle) != 0);
            render(handle, strict, input, traceLayers);
        } finally {
            try {
                if (handle != 0) {
                    Callbacks.glfwFreeCallbacks(handle);
                    GL.setCapabilities(null);
                    glfwMakeContextCurrent(0);
                    glfwDestroyWindow(handle);
                    require(glfwGetCurrentContext() == 0);
                }
            } finally {
                glfwTerminate();
                glfwSetErrorCallback(null);
                errors.free();
            }
        }
        require(error == 0);
        field("cleanup", "complete");
    }

    public static void main(String[] args) throws Exception {
        boolean input = false;
        boolean traceLayers = false;
        for (String arg : args) {
            if (arg.equals("--input") || arg.equals("--require-focus-recovery")) {
                input = true;
            } else if (arg.equals("--trace-layers")) {
                traceLayers = true;
            } else {
                throw new IllegalArgumentException("unknown argument: " + arg);
            }
        }
        try {
            probe(input, traceLayers);
        } catch (Exception | LinkageError failure) {
            field("stage", stage);
            field("glfwError", error);
            throw failure;
        }
        field("stage", "done");
    }
}
