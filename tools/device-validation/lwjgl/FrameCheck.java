// SPDX-License-Identifier: GPL-3.0-or-later
import java.nio.ByteBuffer;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL32C.*;

/** Two differently coloured frames. Test the offscreen pass and the sampled window separately. */
final class FrameCheck implements AutoCloseable {
    // Integer upscaling at 960 x 540 keeps pixel centres away from nearest-filter ties.
    private static final int SIZE = 60;
    private static final String VERTEX = """
            uniform float z;
            uniform int quad;
            out vec2 uv;
            void main() {
                vec2 p = gl_VertexID == 0 ? vec2(-0.8, -0.8)
                       : gl_VertexID == 1 ? vec2(0.8, -0.8) : vec2(0.0, 0.8);
                if (quad != 0) p = vec2(gl_VertexID == 1 ? 3.0 : -1.0,
                                        gl_VertexID == 2 ? 3.0 : -1.0);
                uv = p * 0.5 + 0.5;
                gl_Position = vec4(p, z, 1.0);
            }
            """;
    private static final String DRAW = """
            uniform vec3 tint;
            out vec4 colour;
            out vec4 mask;
            void main() {
                colour = vec4(tint, 1.0);
                mask = vec4(0.0, 1.0, 1.0, 1.0);
            }
            """;
    private static final String SAMPLE = """
            in vec2 uv;
            uniform sampler2D image0, image1, depthMap;
            out vec4 colour;
            void main() {
                float d = texture(depthMap, uv).r;
                float m = texture(image1, uv).g;
                colour = abs(d - 0.25) < 0.001 && m > 0.99 ? texture(image0, uv)
                       : (d > 0.99 && m < 0.01 ? vec4(0, 0, 1, 1) : vec4(1, 0, 1, 1));
            }
            """;

    private final int vao = glGenVertexArrays();
    private final int fbo = glGenFramebuffers();
    private final int[] textures = new int[3];
    private int draw, sample;

    private static void attach(int program, int type, String source) {
        int shader = glCreateShader(type);
        try {
            glShaderSource(shader, source);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
                throw new IllegalStateException(glGetShaderInfoLog(shader));
            }
            glAttachShader(program, shader);
        } finally {
            glDeleteShader(shader);
        }
    }

    private static void link(int program, String version, String fragment) {
        attach(program, GL_VERTEX_SHADER, version + VERTEX);
        attach(program, GL_FRAGMENT_SHADER, version + fragment);
        glBindFragDataLocation(program, 0, "colour");
        if (fragment.equals(DRAW)) glBindFragDataLocation(program, 1, "mask");
        glLinkProgram(program);
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) {
            throw new IllegalStateException(glGetProgramInfoLog(program));
        }
    }

    void prepare(boolean strict) {
        String version = strict ? "#version 150 core\n" : "#version 130\n";
        draw = glCreateProgram();
        sample = glCreateProgram();
        link(draw, version, DRAW);
        link(sample, version, SAMPLE);
        glBindVertexArray(vao);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glGenTextures(textures);
        for (int i = 0; i < textures.length; i++) {
            boolean depth = i == 2;
            glActiveTexture(GL_TEXTURE0 + i);
            glBindTexture(GL_TEXTURE_2D, textures[i]);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexImage2D(GL_TEXTURE_2D, 0, depth ? GL_DEPTH_COMPONENT24 : GL_RGBA8, SIZE, SIZE,
                    0, depth ? GL_DEPTH_COMPONENT : GL_RGBA, GL_UNSIGNED_INT, 0L);
            glFramebufferTexture2D(GL_FRAMEBUFFER, depth ? GL_DEPTH_ATTACHMENT : GL_COLOR_ATTACHMENT0 + i,
                    GL_TEXTURE_2D, textures[i], 0);
        }
        glDrawBuffers(new int[]{GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1});
        require(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "framebuffer");
        glUseProgram(sample);
        glUniform1i(glGetUniformLocation(sample, "quad"), 1);
        glUniform1i(glGetUniformLocation(sample, "image0"), 0);
        glUniform1i(glGetUniformLocation(sample, "image1"), 1);
        glUniform1i(glGetUniformLocation(sample, "depthMap"), 2);
        glDisable(GL_DITHER);
        require(glGetError() == GL_NO_ERROR, "setup");
    }

    void render(int frame, int width, int height) {
        long startNs = System.nanoTime();
        int gen = frame + 1;
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, SIZE, SIZE);
        glEnable(GL_DEPTH_TEST);
        glClearColor(0, 0, 1, 1);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        glUseProgram(draw);
        int z = glGetUniformLocation(draw, "z");
        int tint = glGetUniformLocation(draw, "tint");
        glUniform1f(z, -0.5f);
        glUniform3f(tint, frame, 1 - frame, 0);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        // Drawing the far triangle last must leave both the near colour and depth intact.
        glUniform1f(z, 0.5f);
        glUniform3f(tint, 1, 1, 1);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        int expected = frame == 0 ? 0x00ff00 : 0xff0000;
        glReadBuffer(GL_COLOR_ATTACHMENT0);
        pixel(SIZE / 2, SIZE / 2, expected, "colour");
        glReadBuffer(GL_COLOR_ATTACHMENT1);
        pixel(SIZE / 2, SIZE / 2, 0x00ffff, "mask");
        float[] depth = new float[1];
        glReadPixels(SIZE / 2, SIZE / 2, 1, 1, GL_DEPTH_COMPONENT, GL_FLOAT, depth);
        require(Math.abs(depth[0] - 0.25f) < 0.001f, "depth");
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, width, height);
        glDisable(GL_DEPTH_TEST);
        glUseProgram(sample);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glReadBuffer(GL_BACK);
        verifyWindow(gen, width, height, expected, startNs);
        require(glGetError() == GL_NO_ERROR, "readback");
    }

    private static long fnv1a64(ByteBuffer pixels, int bytes) {
        long hash = (0xcbf29ce4L << 32) | 0x84222325L;
        for (int i = 0; i < bytes; i++) {
            hash = (hash ^ (pixels.get(i) & 0xffL)) * 0x100000001b3L;
        }
        return hash;
    }

    private static void verifyWindow(int gen, int width, int height, int foreground, long startNs) {
        int count = Math.multiplyExact(width, height);
        int bytes = Math.multiplyExact(count, 4);
        ByteBuffer pixels = MemoryUtil.memAlloc(bytes);
        try {
            glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            int errors = 0;
            int nonzero = 0;
            for (int y = 0; y < height; y++) {
                // Coordinates of the nearest texel centre in the 60 x 60 attachment.
                double ty = Math.floor((y + 0.5) * SIZE / height) + 0.5;
                for (int x = 0; x < width; x++) {
                    double tx = Math.floor((x + 0.5) * SIZE / width) + 0.5;
                    boolean inside = ty >= 6 && 2 * Math.abs(tx - 30) < 54 - ty;
                    int pos = (y * width + x) * 4;
                    int rgb = (pixels.get(pos) & 255) << 16 | (pixels.get(pos + 1) & 255) << 8
                            | (pixels.get(pos + 2) & 255);
                    if (rgb != 0) nonzero++;
                    if (rgb != (inside ? foreground : 0x0000ff)) errors++;
                }
            }
            long digest = fnv1a64(pixels, bytes);
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            System.out.printf(
                    "OE_FRAME_LAYER {\"gen\":%d,\"layer\":\"backbuffer\",\"format\":\"RGBA8\","
                    + "\"width\":%d,\"height\":%d,\"stride\":%d,\"offset\":0,\"bytes\":%d,"
                    + "\"fnv1a64\":\"%016x\",\"nonzeroPixels\":%d,\"allBlack\":%s,"
                    + "\"mismatches\":%d,\"elapsedMs\":%d}%n",
                    gen, width, height, width * 4, bytes, digest, nonzero,
                    nonzero == 0 ? "true" : "false", errors, elapsedMs);
            System.out.flush();
            require(errors == 0, "window pixel mismatches=" + errors);
        } finally {
            MemoryUtil.memFree(pixels);
        }
    }

    private static void pixel(int x, int y, int expected, String target) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer data = stack.calloc(4);
            glReadPixels(x, y, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, data);
            int rgb = (data.get(0) & 255) << 16 | (data.get(1) & 255) << 8 | (data.get(2) & 255);
            require(rgb == expected, target + " rgb=" + Integer.toHexString(rgb));
        }
    }

    private static void require(boolean condition, String stage) {
        if (!condition) throw new IllegalStateException(stage);
    }

    @Override public void close() {
        glUseProgram(0);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glBindVertexArray(0);
        glDeleteFramebuffers(fbo);
        glDeleteTextures(textures);
        glDeleteVertexArrays(vao);
        glDeleteProgram(draw);
        glDeleteProgram(sample);
        glFinish();
        require(glGetError() == GL_NO_ERROR && !glIsProgram(draw) && !glIsProgram(sample)
                && !glIsVertexArray(vao) && !glIsFramebuffer(fbo), "release");
        for (int texture : textures) require(!glIsTexture(texture), "texture release");
    }
}
