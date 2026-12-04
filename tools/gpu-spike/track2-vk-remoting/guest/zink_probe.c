// Orchestella W04-06 Track 2 Prototype — Real Mesa Zink (GALLIUM_DRIVER=zink) EGL Surfaceless Probe
// Tests BOTH Desktop OpenGL (EGL_OPENGL_API) and OpenGL ES (EGL_OPENGL_ES_API),
// prints exact GL_VENDOR / GL_RENDERER / GL_VERSION / GL_SHADING_LANGUAGE_VERSION,
// and renders a 64x64 offscreen FBO green triangle on red clear + glReadPixels SHA-256!
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef void *EGLDisplay;
typedef void *EGLConfig;
typedef void *EGLContext;
typedef void *EGLSurface;
typedef unsigned int EGLBoolean;
typedef unsigned int EGLenum;
typedef int32_t EGLint;
typedef uintptr_t EGLAttrib;

#define EGL_FALSE 0
#define EGL_TRUE  1
#define EGL_NO_DISPLAY ((EGLDisplay)0)
#define EGL_NO_CONTEXT ((EGLContext)0)
#define EGL_NO_SURFACE ((EGLSurface)0)
#define EGL_NONE 0x3038
#define EGL_RED_SIZE 0x3024
#define EGL_GREEN_SIZE 0x3023
#define EGL_BLUE_SIZE 0x3022
#define EGL_ALPHA_SIZE 0x3021
#define EGL_SURFACE_TYPE 0x3033
#define EGL_PBUFFER_BIT 0x0001
#define EGL_RENDERABLE_TYPE 0x3040
#define EGL_OPENGL_BIT 0x0008
#define EGL_OPENGL_ES2_BIT 0x0004
#define EGL_OPENGL_ES3_BIT 0x0040
#define EGL_OPENGL_API 0x30A2
#define EGL_OPENGL_ES_API 0x30A0
#define EGL_VENDOR 0x3053
#define EGL_VERSION 0x3054
#define EGL_EXTENSIONS 0x3055
#define EGL_CLIENT_APIS 0x308D
#define EGL_NO_CONFIG_KHR ((EGLConfig)0)
#define EGL_CONTEXT_MAJOR_VERSION 0x3098
#define EGL_CONTEXT_MINOR_VERSION 0x30FB
#define EGL_CONTEXT_OPENGL_PROFILE_MASK 0x30FD
#define EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT 0x00000001
#define EGL_PLATFORM_SURFACELESS_MESA 0x31DD

typedef uint32_t GLenum;
typedef uint32_t GLuint;
typedef int32_t  GLint;
typedef int32_t  GLsizei;
typedef float    GLfloat;
typedef char     GLchar;
typedef uint8_t  GLubyte;
typedef uint32_t GLbitfield;

#define GL_VENDOR 0x1F00
#define GL_RENDERER 0x1F01
#define GL_VERSION 0x1F02
#define GL_SHADING_LANGUAGE_VERSION 0x8B8C
#define GL_COLOR_BUFFER_BIT 0x00004000
#define GL_TRIANGLES 0x0004
#define GL_UNSIGNED_BYTE 0x1401
#define GL_RGBA 0x1908
#define GL_RGBA8 0x8058
#define GL_FRAMEBUFFER 0x8D40
#define GL_RENDERBUFFER 0x8D41
#define GL_COLOR_ATTACHMENT0 0x8CE0
#define GL_FRAMEBUFFER_COMPLETE 0x8CD5
#define GL_VERTEX_SHADER 0x8B31
#define GL_FRAGMENT_SHADER 0x8B30
#define GL_COMPILE_STATUS 0x8B81
#define GL_LINK_STATUS 0x8B82
#define GL_ARRAY_BUFFER 0x8892
#define GL_STATIC_DRAW 0x88E4
#define GL_FLOAT 0x1406

// Minimal SHA-256
static const uint32_t SK[64] = {
    0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
    0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
    0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
    0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
    0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
    0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
    0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
    0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u
};
static inline uint32_t r32(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }
static void sha_blk(uint32_t h[8], const uint8_t b[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) w[i] = ((uint32_t)b[i*4]<<24)|((uint32_t)b[i*4+1]<<16)|((uint32_t)b[i*4+2]<<8)|b[i*4+3];
    for (int i = 16; i < 64; ++i) w[i] = w[i-16]+(r32(w[i-15],7)^r32(w[i-15],18)^(w[i-15]>>3))+w[i-7]+(r32(w[i-2],17)^r32(w[i-2],19)^(w[i-2]>>10));
    uint32_t a=h[0],bb=h[1],c=h[2],d=h[3],e=h[4],f=h[5],g=h[6],hh=h[7];
    for (int i = 0; i < 64; ++i) {
        uint32_t t1 = hh+(r32(e,6)^r32(e,11)^r32(e,25))+((e&f)^((~e)&g))+SK[i]+w[i];
        uint32_t t2 = (r32(a,2)^r32(a,13)^r32(a,22))+((a&bb)^(a&c)^(bb&c));
        hh=g; g=f; f=e; e=d+t1; d=c; c=bb; bb=a; a=t1+t2;
    }
    h[0]+=a; h[1]+=bb; h[2]+=c; h[3]+=d; h[4]+=e; h[5]+=f; h[6]+=g; h[7]+=hh;
}
static void sha256_hex(const uint8_t *data, size_t len, char out[65]) {
    uint32_t h[8] = {0x6a09e667u,0xbb67ae85u,0x3c6ef372u,0xa54ff53au,0x510e527fu,0x9b05688cu,0x1f83d9abu,0x5be0cd19u};
    size_t i = 0;
    while (len - i >= 64) { sha_blk(h, data + i); i += 64; }
    uint8_t tail[128] = {0}; size_t rem = len - i;
    memcpy(tail, data + i, rem); tail[rem] = 0x80;
    size_t pl = (rem < 56) ? 64 : 128;
    uint64_t bl = (uint64_t)len * 8ULL;
    for (int j = 0; j < 8; ++j) tail[pl - 1 - j] = (uint8_t)((bl >> (j * 8)) & 0xffu);
    sha_blk(h, tail); if (pl == 128) sha_blk(h, tail + 64);
    for (int k = 0; k < 8; ++k) snprintf(out + k * 8, 9, "%08x", h[k]);
    out[64] = '\0';
}

typedef void *(*PFN_eglGetProcAddress)(const char *);
typedef EGLDisplay (*PFN_eglGetPlatformDisplay)(EGLenum, void *, const EGLAttrib *);
typedef EGLDisplay (*PFN_eglGetDisplay)(void *);
typedef EGLBoolean (*PFN_eglInitialize)(EGLDisplay, EGLint *, EGLint *);
typedef EGLBoolean (*PFN_eglTerminate)(EGLDisplay);
typedef EGLBoolean (*PFN_eglBindAPI)(EGLenum);
typedef EGLBoolean (*PFN_eglChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
typedef EGLContext (*PFN_eglCreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
typedef EGLBoolean (*PFN_eglDestroyContext)(EGLDisplay, EGLContext);
typedef EGLBoolean (*PFN_eglMakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
typedef const char *(*PFN_eglQueryString)(EGLDisplay, EGLint);
typedef EGLint (*PFN_eglGetError)(void);

typedef const GLubyte *(*PFN_glGetString)(GLenum);
typedef GLenum (*PFN_glGetError)(void);
typedef void (*PFN_glGenFramebuffers)(GLsizei, GLuint *);
typedef void (*PFN_glBindFramebuffer)(GLenum, GLuint);
typedef void (*PFN_glGenRenderbuffers)(GLsizei, GLuint *);
typedef void (*PFN_glBindRenderbuffer)(GLenum, GLuint);
typedef void (*PFN_glRenderbufferStorage)(GLenum, GLenum, GLsizei, GLsizei);
typedef void (*PFN_glFramebufferRenderbuffer)(GLenum, GLenum, GLenum, GLuint);
typedef GLenum (*PFN_glCheckFramebufferStatus)(GLenum);
typedef GLuint (*PFN_glCreateShader)(GLenum);
typedef void (*PFN_glShaderSource)(GLuint, GLsizei, const GLchar *const *, const GLint *);
typedef void (*PFN_glCompileShader)(GLuint);
typedef void (*PFN_glGetShaderiv)(GLuint, GLenum, GLint *);
typedef void (*PFN_glGetShaderInfoLog)(GLuint, GLsizei, GLsizei *, GLchar *);
typedef GLuint (*PFN_glCreateProgram)(void);
typedef void (*PFN_glAttachShader)(GLuint, GLuint);
typedef void (*PFN_glLinkProgram)(GLuint);
typedef void (*PFN_glGetProgramiv)(GLuint, GLenum, GLint *);
typedef void (*PFN_glGetProgramInfoLog)(GLuint, GLsizei, GLsizei *, GLchar *);
typedef void (*PFN_glUseProgram)(GLuint);
typedef void (*PFN_glGenVertexArrays)(GLsizei, GLuint *);
typedef void (*PFN_glBindVertexArray)(GLuint);
typedef void (*PFN_glGenBuffers)(GLsizei, GLuint *);
typedef void (*PFN_glBindBuffer)(GLenum, GLuint);
typedef void (*PFN_glBufferData)(GLenum, ptrdiff_t, const void *, GLenum);
typedef void (*PFN_glEnableVertexAttribArray)(GLuint);
typedef void (*PFN_glVertexAttribPointer)(GLuint, GLint, GLenum, uint8_t, GLsizei, const void *);
typedef GLint (*PFN_glGetAttribLocation)(GLuint, const GLchar *);
typedef void (*PFN_glViewport)(GLint, GLint, GLsizei, GLsizei);
typedef void (*PFN_glClearColor)(GLfloat, GLfloat, GLfloat, GLfloat);
typedef void (*PFN_glClear)(GLbitfield);
typedef void (*PFN_glDrawArrays)(GLenum, GLint, GLsizei);
typedef void (*PFN_glFinish)(void);
typedef void (*PFN_glReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);

static PFN_eglGetProcAddress p_eglGetProcAddress;

static void *resolve_gl(void *gl_lib, const char *name) {
    void *p = p_eglGetProcAddress ? p_eglGetProcAddress(name) : NULL;
    if (!p && gl_lib) p = dlsym(gl_lib, name);
    return p;
}

static void probe_api(EGLDisplay dpy, const char *label, EGLenum api, EGLint render_bit,
                      const EGLint *ctx_attrs, const char *gl_so, const char *vsrc, const char *fsrc) {
    void *egl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_GLOBAL);
    PFN_eglBindAPI pBind = (PFN_eglBindAPI)dlsym(egl, "eglBindAPI");
    PFN_eglChooseConfig pChoose = (PFN_eglChooseConfig)dlsym(egl, "eglChooseConfig");
    PFN_eglCreateContext pCreate = (PFN_eglCreateContext)dlsym(egl, "eglCreateContext");
    PFN_eglDestroyContext pDestroy = (PFN_eglDestroyContext)dlsym(egl, "eglDestroyContext");
    PFN_eglMakeCurrent pMakeCur = (PFN_eglMakeCurrent)dlsym(egl, "eglMakeCurrent");
    PFN_eglGetError pErr = (PFN_eglGetError)dlsym(egl, "eglGetError");

    printf("=== ZINK_PROBE[%s] ===\n", label);
    if (!pBind(api)) {
        printf("ZINK_PROBE[%s] eglBindAPI failed err=0x%x\n", label, pErr());
        return;
    }
    EGLint cfg_attrs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_RENDERABLE_TYPE, render_bit,
        EGL_NONE
    };
    EGLConfig cfg = EGL_NO_CONFIG_KHR;
    EGLint ncfg = 0;
    if (!pChoose(dpy, cfg_attrs, &cfg, 1, &ncfg) || ncfg == 0) {
        printf("ZINK_PROBE[%s] eglChooseConfig(PBUFFER) ncfg=%d err=0x%x, trying EGL_NO_CONFIG_KHR\n", label, ncfg, pErr());
        cfg = EGL_NO_CONFIG_KHR;
    }
    EGLContext ctx = pCreate(dpy, cfg, EGL_NO_CONTEXT, ctx_attrs);
    if (ctx == EGL_NO_CONTEXT) {
        printf("ZINK_PROBE[%s] eglCreateContext failed err=0x%x\n", label, pErr());
        return;
    }
    if (!pMakeCur(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, ctx)) {
        printf("ZINK_PROBE[%s] eglMakeCurrent(surfaceless) failed err=0x%x\n", label, pErr());
        pDestroy(dpy, ctx);
        return;
    }

    void *gl_lib = dlopen(gl_so, RTLD_NOW | RTLD_LOCAL);
    PFN_glGetString glGetString = (PFN_glGetString)resolve_gl(gl_lib, "glGetString");
    if (!glGetString) {
        printf("ZINK_PROBE[%s] glGetString missing\n", label);
        pMakeCur(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        pDestroy(dpy, ctx);
        return;
    }
    const char *vend = (const char *)glGetString(GL_VENDOR);
    const char *rend = (const char *)glGetString(GL_RENDERER);
    const char *vers = (const char *)glGetString(GL_VERSION);
    const char *glsl = (const char *)glGetString(GL_SHADING_LANGUAGE_VERSION);
    printf("GL_VENDOR=%s\n", vend ? vend : "(null)");
    printf("GL_RENDERER=%s\n", rend ? rend : "(null)");
    printf("GL_VERSION=%s\n", vers ? vers : "(null)");
    printf("GL_SHADING_LANGUAGE_VERSION=%s\n", glsl ? glsl : "(null)");

    // Render 64x64 offscreen FBO green triangle on red clear + glReadPixels
    PFN_glGenFramebuffers glGenFramebuffers = resolve_gl(gl_lib, "glGenFramebuffers");
    PFN_glBindFramebuffer glBindFramebuffer = resolve_gl(gl_lib, "glBindFramebuffer");
    PFN_glGenRenderbuffers glGenRenderbuffers = resolve_gl(gl_lib, "glGenRenderbuffers");
    PFN_glBindRenderbuffer glBindRenderbuffer = resolve_gl(gl_lib, "glBindRenderbuffer");
    PFN_glRenderbufferStorage glRenderbufferStorage = resolve_gl(gl_lib, "glRenderbufferStorage");
    PFN_glFramebufferRenderbuffer glFramebufferRenderbuffer = resolve_gl(gl_lib, "glFramebufferRenderbuffer");
    PFN_glCheckFramebufferStatus glCheckFramebufferStatus = resolve_gl(gl_lib, "glCheckFramebufferStatus");
    PFN_glCreateShader glCreateShader = resolve_gl(gl_lib, "glCreateShader");
    PFN_glShaderSource glShaderSource = resolve_gl(gl_lib, "glShaderSource");
    PFN_glCompileShader glCompileShader = resolve_gl(gl_lib, "glCompileShader");
    PFN_glGetShaderiv glGetShaderiv = resolve_gl(gl_lib, "glGetShaderiv");
    PFN_glGetShaderInfoLog glGetShaderInfoLog = resolve_gl(gl_lib, "glGetShaderInfoLog");
    PFN_glCreateProgram glCreateProgram = resolve_gl(gl_lib, "glCreateProgram");
    PFN_glAttachShader glAttachShader = resolve_gl(gl_lib, "glAttachShader");
    PFN_glLinkProgram glLinkProgram = resolve_gl(gl_lib, "glLinkProgram");
    PFN_glGetProgramiv glGetProgramiv = resolve_gl(gl_lib, "glGetProgramiv");
    PFN_glGetProgramInfoLog glGetProgramInfoLog = resolve_gl(gl_lib, "glGetProgramInfoLog");
    PFN_glUseProgram glUseProgram = resolve_gl(gl_lib, "glUseProgram");
    PFN_glGenVertexArrays glGenVertexArrays = resolve_gl(gl_lib, "glGenVertexArrays");
    PFN_glBindVertexArray glBindVertexArray = resolve_gl(gl_lib, "glBindVertexArray");
    PFN_glGenBuffers glGenBuffers = resolve_gl(gl_lib, "glGenBuffers");
    PFN_glBindBuffer glBindBuffer = resolve_gl(gl_lib, "glBindBuffer");
    PFN_glBufferData glBufferData = resolve_gl(gl_lib, "glBufferData");
    PFN_glEnableVertexAttribArray glEnableVertexAttribArray = resolve_gl(gl_lib, "glEnableVertexAttribArray");
    PFN_glVertexAttribPointer glVertexAttribPointer = resolve_gl(gl_lib, "glVertexAttribPointer");
    PFN_glGetAttribLocation glGetAttribLocation = resolve_gl(gl_lib, "glGetAttribLocation");
    PFN_glViewport glViewport = resolve_gl(gl_lib, "glViewport");
    PFN_glClearColor glClearColor = resolve_gl(gl_lib, "glClearColor");
    PFN_glClear glClear = resolve_gl(gl_lib, "glClear");
    PFN_glDrawArrays glDrawArrays = resolve_gl(gl_lib, "glDrawArrays");
    PFN_glFinish glFinish = resolve_gl(gl_lib, "glFinish");
    PFN_glReadPixels glReadPixels = resolve_gl(gl_lib, "glReadPixels");
    PFN_glGetError glGetError = resolve_gl(gl_lib, "glGetError");

    GLuint fbo = 0, rbo = 0;
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glGenRenderbuffers(1, &rbo);
    glBindRenderbuffer(GL_RENDERBUFFER, rbo);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, 64, 64);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rbo);
    GLenum fbst = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    if (fbst != GL_FRAMEBUFFER_COMPLETE) {
        printf("ZINK_PROBE[%s] FBO incomplete status=0x%x\n", label, fbst);
    } else {
        GLuint vs = glCreateShader(GL_VERTEX_SHADER);
        glShaderSource(vs, 1, &vsrc, NULL);
        glCompileShader(vs);
        GLint ok = 0; glGetShaderiv(vs, GL_COMPILE_STATUS, &ok);
        if (!ok) { char log[512]={0}; glGetShaderInfoLog(vs, sizeof(log)-1, NULL, log); printf("VS_ERR: %s\n", log); }

        GLuint fs = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(fs, 1, &fsrc, NULL);
        glCompileShader(fs);
        glGetShaderiv(fs, GL_COMPILE_STATUS, &ok);
        if (!ok) { char log[512]={0}; glGetShaderInfoLog(fs, sizeof(log)-1, NULL, log); printf("FS_ERR: %s\n", log); }

        GLuint prog = glCreateProgram();
        glAttachShader(prog, vs); glAttachShader(prog, fs);
        glLinkProgram(prog);
        glGetProgramiv(prog, GL_LINK_STATUS, &ok);
        if (!ok) { char log[512]={0}; glGetProgramInfoLog(prog, sizeof(log)-1, NULL, log); printf("LINK_ERR: %s\n", log); }

        if (ok) {
            GLuint vao = 0, vbo = 0;
            if (glGenVertexArrays && glBindVertexArray) { glGenVertexArrays(1, &vao); glBindVertexArray(vao); }
            static const float verts[6] = { -0.6f, -0.6f,  0.6f, -0.6f,  0.0f, 0.7f };
            glGenBuffers(1, &vbo);
            glBindBuffer(GL_ARRAY_BUFFER, vbo);
            glBufferData(GL_ARRAY_BUFFER, sizeof(verts), verts, GL_STATIC_DRAW);
            GLint loc = glGetAttribLocation ? glGetAttribLocation(prog, "pos") : 0;
            if (loc < 0) loc = 0;
            glEnableVertexAttribArray((GLuint)loc);
            glVertexAttribPointer((GLuint)loc, 2, GL_FLOAT, 0, 2 * sizeof(float), (const void *)0);

            glViewport(0, 0, 64, 64);
            glClearColor(1.0f, 0.0f, 0.0f, 1.0f);
            glClear(GL_COLOR_BUFFER_BIT);
            glUseProgram(prog);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            glFinish();

            uint8_t px[64 * 64 * 4];
            memset(px, 0, sizeof(px));
            glReadPixels(0, 0, 64, 64, GL_RGBA, GL_UNSIGNED_BYTE, px);
            GLenum gerr = glGetError();
            uint32_t gcnt = 0, rcnt = 0;
            for (int i = 0; i < 64 * 64; ++i) {
                const uint8_t *p = px + i * 4;
                if (p[0] == 0 && p[1] == 255 && p[2] == 0 && p[3] == 255) gcnt++;
                if (p[0] == 255 && p[1] == 0 && p[2] == 0 && p[3] == 255) rcnt++;
            }
            const uint8_t *ctr = px + (32 * 64 + 32) * 4;
            const uint8_t *crn = px;
            char hex[65];
            sha256_hex(px, sizeof(px), hex);
            printf("ZINK_RENDER[%s] glError=0x%x center=[%u,%u,%u,%u] corner=[%u,%u,%u,%u] green=%u red=%u sha256=%s\n",
                   label, gerr, ctr[0], ctr[1], ctr[2], ctr[3], crn[0], crn[1], crn[2], crn[3], gcnt, rcnt, hex);
        }
    }

    pMakeCur(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    pDestroy(dpy, ctx);
    if (gl_lib) dlclose(gl_lib);
}

int main(void) {
    void *egl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_GLOBAL);
    if (!egl) {
        fprintf(stderr, "zink_probe: dlopen(libEGL.so.1) failed: %s\n", dlerror());
        return 1;
    }
    p_eglGetProcAddress = (PFN_eglGetProcAddress)dlsym(egl, "eglGetProcAddress");
    PFN_eglGetPlatformDisplay pGetPlat = (PFN_eglGetPlatformDisplay)dlsym(egl, "eglGetPlatformDisplay");
    PFN_eglGetDisplay pGetDpy = (PFN_eglGetDisplay)dlsym(egl, "eglGetDisplay");
    PFN_eglInitialize pInit = (PFN_eglInitialize)dlsym(egl, "eglInitialize");
    PFN_eglTerminate pTerm = (PFN_eglTerminate)dlsym(egl, "eglTerminate");
    PFN_eglQueryString pQuery = (PFN_eglQueryString)dlsym(egl, "eglQueryString");

    EGLDisplay dpy = pGetPlat ? pGetPlat(EGL_PLATFORM_SURFACELESS_MESA, NULL, NULL) : pGetDpy(NULL);
    if (dpy == EGL_NO_DISPLAY) {
        fprintf(stderr, "zink_probe: eglGetPlatformDisplay(SURFACELESS_MESA) failed\n");
        return 2;
    }
    EGLint maj = 0, min = 0;
    if (!pInit(dpy, &maj, &min)) {
        fprintf(stderr, "zink_probe: eglInitialize failed\n");
        return 3;
    }
    printf("EGL_VENDOR=%s\n", pQuery(dpy, EGL_VENDOR));
    printf("EGL_VERSION=%s (%d.%d)\n", pQuery(dpy, EGL_VERSION), maj, min);
    printf("EGL_CLIENT_APIS=%s\n", pQuery(dpy, EGL_CLIENT_APIS));

    // 1. Desktop OpenGL 3.3 Core probe (honestly tests whether hardware supports GL 3.3+)
    static const char *GL33_VS =
        "#version 330 core\n"
        "layout(location = 0) in vec2 pos;\n"
        "void main() { gl_Position = vec4(pos, 0.0, 1.0); }\n";
    static const char *GL33_FS =
        "#version 330 core\n"
        "out vec4 outColor;\n"
        "void main() { outColor = vec4(0.0, 1.0, 0.0, 1.0); }\n";
    static const EGLint gl_core_attrs[] = {
        EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 3,
        EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT,
        EGL_NONE
    };
    probe_api(dpy, "OPENGL_3_3_CORE", EGL_OPENGL_API, EGL_OPENGL_BIT, gl_core_attrs, "libOpenGL.so.0", GL33_VS, GL33_FS);

    // 2. Desktop OpenGL default context (renders with GLSL 1.40 / GL 3.1)
    static const char *GL14_VS =
        "#version 140\n"
        "in vec2 pos;\n"
        "void main() { gl_Position = vec4(pos, 0.0, 1.0); }\n";
    static const char *GL14_FS =
        "#version 140\n"
        "out vec4 outColor;\n"
        "void main() { outColor = vec4(0.0, 1.0, 0.0, 1.0); }\n";
    static const EGLint gl_default_attrs[] = { EGL_NONE };
    probe_api(dpy, "OPENGL_DEFAULT", EGL_OPENGL_API, EGL_OPENGL_BIT, gl_default_attrs, "libGL.so.1", GL14_VS, GL14_FS);

    // 2. OpenGL ES 3.0
    static const char *GLES_VS =
        "#version 300 es\n"
        "layout(location = 0) in vec2 pos;\n"
        "void main() { gl_Position = vec4(pos, 0.0, 1.0); }\n";
    static const char *GLES_FS =
        "#version 300 es\n"
        "precision mediump float;\n"
        "out vec4 outColor;\n"
        "void main() { outColor = vec4(0.0, 1.0, 0.0, 1.0); }\n";
    static const EGLint gles3_attrs[] = { EGL_CONTEXT_MAJOR_VERSION, 3, EGL_NONE };
    probe_api(dpy, "GLES3", EGL_OPENGL_ES_API, EGL_OPENGL_ES3_BIT, gles3_attrs, "libGLESv2.so.2", GLES_VS, GLES_FS);

    pTerm(dpy);
    return 0;
}
