//
// PICO Panel Touch - in-process payload for com.picoxr.xrshell
//
// Gives our own SurfacePanels a private XRTransform and lets an external
// controller (adb / the panel manager) drive their 6DoF pose and world size.
//
// Verified against libxrshell.so from PICO OS 5.13.7 and 5.15.4 (XRShell.apk).
// 5.13.7 (build id 3347ba0f...):
//   LayerProvider::CreateLayer(type, subtype, panelId, XRTransform*)
//   QuadLayer + 0x08 = XRTransform*, +0x1b0/+0x1b4 = world width/height
//   Panel + 0x10 = panelId, +0x58 = layer, XRTransform sizeof 0x210
//   Scene::draw()
// 5.15.4 (build id 0288a7f5..., PICO 4 Ultra A921B):
//   LayerProvider::CreateLayer(..., int, int)
//   QuadLayer + 0x08 = XRTransform*, +0x2f8/+0x2fc = world width/height
//   Panel + 0x14 = panelId, +0x68 = layer, XRTransform sizeof 0x228
//   Scene::drawModels() -> renderBeforModel() -> model draw
//   PanelManager::setPanelVisible(int, bool, int)
//   HandInputSource + 0x7a0 = bone pose array, Hand + 0xbc = type
// g_layout selects the matching offsets once libxrshell is mapped.
//
// Common entry points:
//   PanelManager::destroyPanel(int panelId)
//       panel gone: drop the cached layer pointer.
//   XREngine::onFrame()
//       once per frame on the render thread: the only place that may write the
//       transform without racing the renderer.
//   XRTransform::XRTransform(XRTransform const&)
//   XRTransform::setWorldPosition(glm::vec3 const&)
//   XRTransform::setWorldOrientation(glm::quat const&)
//
// PanelManager::createPanel() hands every non-3002 panel the *scene node's*
// shared transform, which is why two panels of the same window type cannot be
// posed independently. We replace that pointer with a per-panel copy in the
// layer, exactly the pattern the engine itself uses for type 3002.
//
// Safety rules learned the hard way:
//   * nothing runs before sys.boot_completed (boot animation hangs otherwise);
//   * never walk PanelManager's std::vector (concurrent mutation by binder
//     threads -> SIGSEGV); the layer pointer is captured in CreateLayer;
//   * no file I/O on the render thread;
//   * a crash guard keeps the module inert for the rest of the boot if a
//     previous hook attempt did not survive.
#define _GNU_SOURCE

#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/time.h>
#include <unistd.h>

#define TAG "PTPanel"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define PT_MAGIC 0x50545054u /* 'PTPT' */
#define PT_VERSION 3u
#define PT_MAX 8
#define PT_MAX_LAYERS 96

typedef struct {
    int32_t enable;   /* 1 = drive this panel */
    int32_t id;       /* panelId / clientId */
    uint32_t epoch;   /* payload epoch this slot belongs to */
    float pos[3];     /* world position (mode 1) or head-local offset (mode 0) */
    float quat[4];    /* world orientation (mode 1) or head-relative delta (mode 0), x y z w */
    float w, h;       /* world size override, <= 0 keeps engine value */
    int32_t mode;     /* 0 = follow head (offset/front), 1 = absolute world pose */
} pt_slot;

typedef struct {
    uint32_t magic;
    uint32_t version;
    uint32_t seq;
    uint32_t epoch;   /* bumped by the payload on every process start */
    pt_slot slot[PT_MAX];
} pt_state;

_Static_assert(sizeof(pt_slot) == 52, "pt_slot ABI");
_Static_assert(sizeof(pt_state) == 432, "pt_state ABI");

/* Touch state shared with SystemExt (pt_touch.bin, mirrored in PanelTouch.java).
 * One entry per fingertip (2 hands x 5 fingertips). The payload resolves the
 * fingertip world position against each active panel and writes normalized
 * panel coordinates (u,v); the Java side turns them into MotionEvents on the
 * panel's VirtualDisplay. Each tip has a seqlock (odd = being written). */
#define PT_TOUCH_MAGIC 0x50545448u /* 'PTTH' */
#define PT_TOUCH_VERSION 2u
#define PT_TOUCH_TIPS 10
#define PT_TOUCH_HANDS 2
#define PT_TOUCH_JOINTS 26

typedef struct {
    int32_t down;
    int32_t panel_id;
    float u, v;       /* normalized panel coords (0..1) */
    float lx, ly, lz; /* panel-local metres (debug) */
    uint32_t seq;
} pt_tip;

typedef struct {
    uint32_t magic;
    uint32_t version;
    uint32_t epoch;
    uint32_t frame;
    int32_t hand_count;
    int32_t hand_valid[PT_TOUCH_HANDS];
    int32_t pad0;
    pt_tip tip[PT_TOUCH_TIPS];
    float world[PT_TOUCH_TIPS][7]; /* bone pose: pos[3], quat w,x,y,z */
    float panel_dq[PT_MAX][4];
    float panel_pos[PT_MAX][3];
    int32_t pad1;
    int32_t slot_panel_id[PT_MAX];
    /* Per panel slot, per hand, 26 joint hand-model overlay coords:
     * u, v (normalized panel coords), dz (metres, + = in front),
     * valid (1/0). Only the part with dz >= 0 is drawn, so anything that
     * has passed behind the panel plane is hidden. */
    float joints[PT_MAX][PT_TOUCH_HANDS][PT_TOUCH_JOINTS][4];
} pt_touch_state;

_Static_assert(sizeof(pt_tip) == 32, "pt_tip ABI");
_Static_assert(sizeof(pt_touch_state) == 7548, "pt_touch_state ABI");

/* Panel chrome/UI state written by SystemExt (pt_ui.bin). The payload only
 * reads it to render the bars/border/badge and press progress.
 * flags: bit0 locked, bit1 adjust mode, bit2 single-hand move active,
 *        bit3 two-hand transform active.
 * buttons: 0 none, 1 back, 2 close, 3 lock/unlock badge, 4 adjust, 5 drag. */
#define PT_UI_MAGIC 0x50545549u /* 'PTUI' */
#define PT_UI_VERSION 1u
#define PT_UI_MAX 8
#define PT_UI_BTN_BACK 1
#define PT_UI_BTN_CLOSE 2
#define PT_UI_BTN_LOCK 3
#define PT_UI_BTN_ADJUST 4
#define PT_UI_BTN_DRAG 5
#define PT_UI_BTN_RESET 6
typedef struct {
    int32_t panel_id;
    int32_t flags;
    int32_t hover;
    int32_t press;
    float progress;
    float pad[3];
} pt_ui_slot;
typedef struct {
    uint32_t magic;
    uint32_t version;
    uint32_t seq;
    uint32_t pad;
    pt_ui_slot slot[PT_UI_MAX];
} pt_ui_state;
_Static_assert(sizeof(pt_ui_slot) == 32, "pt_ui_slot ABI");
_Static_assert(sizeof(pt_ui_state) == 272, "pt_ui_state ABI");

static const char* kStateDir = "/data/user/0/com.picoxr.xrshell/files";
static const char* kStatePath = "/data/user/0/com.picoxr.xrshell/files/pt_state.bin";
static const char* kTouchPath = "/data/user/0/com.picoxr.xrshell/files/pt_touch.bin";
static const char* kUiPath = "/data/user/0/com.picoxr.xrshell/files/pt_ui.bin";
static const char* kGuardPath = "/data/user/0/com.picoxr.xrshell/files/pt_guard";
static const char* kDebugPath = "/data/user/0/com.picoxr.xrshell/files/pt_debug.txt";

/* ------------------------------------------------------------------- state */

static volatile pt_state* g_state;
static volatile pt_touch_state* g_touch;
static volatile pt_ui_state* g_ui;

static int boot_completed(void) {
    char v[PROP_VALUE_MAX] = {0};
    int n = __system_property_get("sys.boot_completed", v);
    return n > 0 && v[0] == '1';
}

static int read_boot_id(char* out, size_t len) {
    int fd = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t n = read(fd, out, len - 1);
    close(fd);
    if (n <= 0) return 0;
    out[n] = 0;
    return 1;
}

static int guard_active(const char* boot_id) {
    char buf[128] = {0};
    int fd = open(kGuardPath, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0) return 0;
    return strncmp(buf, boot_id, strlen(boot_id)) == 0;
}

static void guard_write(const char* boot_id) {
    int fd = open(kGuardPath, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
    if (fd < 0) return;
    ssize_t w = write(fd, boot_id, strlen(boot_id));
    (void)w;
    close(fd);
}

static void guard_clear(void) { unlink(kGuardPath); }

static void ensure_state(void) {
    if (g_state) return;
    mkdir(kStateDir, 0770);
    int fd = open(kStatePath, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) {
        LOGE("open state: %s", strerror(errno));
        return;
    }
    if (ftruncate(fd, sizeof(pt_state)) != 0) {
        LOGE("ftruncate: %s", strerror(errno));
        close(fd);
        return;
    }
    void* p = mmap(NULL, sizeof(pt_state), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        LOGE("mmap: %s", strerror(errno));
        close(fd);
        return;
    }
    pt_state* st = (pt_state*)p;
    if (st->magic != PT_MAGIC || st->version != PT_VERSION) {
        memset(st, 0, sizeof(*st));
        st->magic = PT_MAGIC;
        st->version = PT_VERSION;
        for (int i = 0; i < PT_MAX; i++) st->slot[i].id = -1;
        LOGI("state initialised at %s", kStatePath);
    }
    st->epoch = (uint32_t)getpid();
    g_state = st;
    close(fd); /* mapping keeps the file alive */
}

static void ensure_touch(void) {
    if (g_touch) return;
    mkdir(kStateDir, 0770);
    int fd = open(kTouchPath, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) {
        LOGE("open touch: %s", strerror(errno));
        return;
    }
    if (ftruncate(fd, sizeof(pt_touch_state)) != 0) {
        LOGE("ftruncate touch: %s", strerror(errno));
        close(fd);
        return;
    }
    void* p = mmap(NULL, sizeof(pt_touch_state), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        LOGE("mmap touch: %s", strerror(errno));
        close(fd);
        return;
    }
    pt_touch_state* t = (pt_touch_state*)p;
    memset(t, 0, sizeof(*t));
    t->magic = PT_TOUCH_MAGIC;
    t->version = PT_TOUCH_VERSION;
    t->epoch = (uint32_t)getpid();
    g_touch = t;
    close(fd);
}

static void ensure_ui(void) {
    if (g_ui) return;
    mkdir(kStateDir, 0770);
    int fd = open(kUiPath, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) {
        LOGE("open ui: %s", strerror(errno));
        return;
    }
    if (ftruncate(fd, sizeof(pt_ui_state)) != 0) {
        LOGE("ftruncate ui: %s", strerror(errno));
        close(fd);
        return;
    }
    void* p = mmap(NULL, sizeof(pt_ui_state), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        LOGE("mmap ui: %s", strerror(errno));
        close(fd);
        return;
    }
    pt_ui_state* u = (pt_ui_state*)p;
    if (u->magic != PT_UI_MAGIC || u->version != PT_UI_VERSION) {
        memset(u, 0, sizeof(*u));
        u->magic = PT_UI_MAGIC;
        u->version = PT_UI_VERSION;
    }
    g_ui = u;
    close(fd);
}

/* Read one panel's UI entry. Each field is a naturally aligned 32-bit read;
 * the Java side writes entries in place and bumps seq afterwards, so a torn
 * multi-field state is at most one frame old and never falls back to zero. */
static int ui_read(int panel_id, int* flags, int* hover, int* press, float* progress) {
    *flags = 0; *hover = 0; *press = 0; *progress = 0.0f;
    volatile pt_ui_state* u = g_ui;
    if (!u || u->magic != PT_UI_MAGIC || panel_id <= 0) return 0;
    for (int i = 0; i < PT_UI_MAX; i++) {
        if (u->slot[i].panel_id == panel_id) {
            *flags = u->slot[i].flags;
            *hover = u->slot[i].hover;
            *press = u->slot[i].press;
            *progress = u->slot[i].progress;
            return 1;
        }
    }
    return 1;
}

/* -------------------------------------------------------------- elf lookup */

struct dyn_info {
    ElfW(Addr) bias;
    const ElfW(Sym)* symtab;
    const char* strtab;
    size_t strsz;
    const uint32_t* sysv_hash;
    const uint32_t* gnu_buckets;
    uint32_t gnu_nbuckets;
    uint32_t gnu_symoffset;
    const ElfW(Rela)* jmprel;
    size_t pltrelsz;
};

static int gather_dyn(const struct dl_phdr_info* info, struct dyn_info* di) {
    memset(di, 0, sizeof(*di));
    di->bias = (ElfW(Addr))info->dlpi_addr;

    const ElfW(Phdr)* ph = info->dlpi_phdr;
    uint32_t phnum = (uint32_t)info->dlpi_phnum;
    const ElfW(Dyn)* dyn = NULL;
    for (uint32_t i = 0; i < phnum; i++) {
        if (ph[i].p_type == PT_DYNAMIC) {
            dyn = (const ElfW(Dyn)*)(di->bias + ph[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;

    const uint32_t* gnu = NULL;
    for (; dyn->d_tag != DT_NULL; dyn++) {
        switch (dyn->d_tag) {
            case DT_SYMTAB: di->symtab = (const ElfW(Sym)*)(di->bias + dyn->d_un.d_ptr); break;
            case DT_STRTAB: di->strtab = (const char*)(di->bias + dyn->d_un.d_ptr); break;
            case DT_STRSZ: di->strsz = (size_t)dyn->d_un.d_val; break;
            case DT_HASH: di->sysv_hash = (const uint32_t*)(di->bias + dyn->d_un.d_ptr); break;
            case DT_GNU_HASH: gnu = (const uint32_t*)(di->bias + dyn->d_un.d_ptr); break;
            case DT_JMPREL: di->jmprel = (const ElfW(Rela)*)(di->bias + dyn->d_un.d_ptr); break;
            case DT_PLTRELSZ: di->pltrelsz = (size_t)dyn->d_un.d_val; break;
        }
    }
    if (!di->symtab || !di->strtab) return 0;
    if (gnu) {
        di->gnu_nbuckets = gnu[0];
        di->gnu_symoffset = gnu[1];
        size_t bloom = (size_t)gnu[2] * sizeof(ElfW(Addr)) / sizeof(uint32_t);
        di->gnu_buckets = gnu + 4 + bloom;
    }
    return 1;
}

static uint32_t gnu_hash_of(const char* s) {
    uint32_t h = 5381;
    for (const unsigned char* p = (const unsigned char*)s; *p; p++) h = (h << 5) + h + *p;
    return h;
}

static const ElfW(Sym)* find_sym(const struct dl_phdr_info* info, const char* name) {
    struct dyn_info di;
    if (!gather_dyn(info, &di)) return NULL;

    if (di.gnu_buckets && di.gnu_nbuckets > 0) {
        uint32_t h = gnu_hash_of(name);
        uint32_t idx = di.gnu_buckets[h % di.gnu_nbuckets];
        if (idx >= di.gnu_symoffset) {
            const uint32_t* chain = di.gnu_buckets + di.gnu_nbuckets;
            for (int guard = 0; guard < 200000; guard++) {
                uint32_t h2 = chain[idx - di.gnu_symoffset];
                if (((h2 ^ h) >> 1) == 0) {
                    const ElfW(Sym)* sym = di.symtab + idx;
                    if (sym->st_name < di.strsz && sym->st_shndx != SHN_UNDEF &&
                        strcmp(di.strtab + sym->st_name, name) == 0) {
                        return sym;
                    }
                }
                if (h2 & 1u) break;
                idx++;
            }
        }
    }
    if (di.sysv_hash) {
        uint32_t nchain = di.sysv_hash[1];
        for (uint32_t i = 1; i < nchain && i < 200000; i++) {
            const ElfW(Sym)* sym = di.symtab + i;
            if (sym->st_name && sym->st_name < di.strsz && sym->st_shndx != SHN_UNDEF &&
                strcmp(di.strtab + sym->st_name, name) == 0) {
                return sym;
            }
        }
    }
    if (di.strtab > (const char*)di.symtab) {
        size_t count = (size_t)(di.strtab - (const char*)di.symtab) / sizeof(ElfW(Sym));
        if (count > 0 && count < 500000) {
            for (size_t i = 1; i < count; i++) {
                const ElfW(Sym)* sym = di.symtab + i;
                if (sym->st_name && sym->st_name < di.strsz && sym->st_shndx != SHN_UNDEF &&
                    strcmp(di.strtab + sym->st_name, name) == 0) {
                    return sym;
                }
            }
        }
    }
    return NULL;
}

/* --------------------------------------------------------- inline hooking */

static void write_jump(void* from, void* to) {
    uint32_t* p = (uint32_t*)from;
    p[0] = 0x58000050u; /* LDR x16, #8 */
    p[1] = 0xD61F0200u; /* BR  x16 */
    *(uint64_t*)(p + 2) = (uint64_t)to;
}

static void* resolve_thunk(void* fn) {
    for (int i = 0; i < 4 && fn; i++) {
        uint32_t insn = *(uint32_t*)fn;
        if ((insn & 0xFC000000u) != 0x14000000u) return fn;
        int32_t off = (int32_t)(insn & 0x03FFFFFFu);
        if (off & 0x02000000) off |= (int32_t)0xFC000000;
        void* next = (char*)fn + ((intptr_t)off << 2);
        if (next == fn) return fn;
        fn = next;
    }
    return fn;
}

static int already_hooked(const void* p) {
    const uint32_t* q = (const uint32_t*)p;
    return q[0] == 0x58000050u && q[1] == 0xD61F0200u;
}

static int has_pcrel16(const void* p) {
    const uint32_t* q = (const uint32_t*)p;
    for (int i = 0; i < 4; i++) {
        uint32_t x = q[i];
        if ((x & 0xFC000000u) == 0x14000000u) return 1;
        if ((x & 0xFC000000u) == 0x94000000u) return 1;
        if ((x & 0x9F000000u) == 0x90000000u) return 1;
        if ((x & 0x9F000000u) == 0x10000000u) return 1;
        if ((x & 0x3B000000u) == 0x18000000u) return 1;
        if ((x & 0xFF000000u) == 0x58000000u) return 1;
    }
    return 0;
}

static void* skip_split_prologue(void* fn) {
    const uint32_t* q = (const uint32_t*)fn;
    for (int i = 0; i < 3; i++) {
        if ((q[i] & 0xFC000000u) != 0x94000000u) continue;
        int32_t off = (int32_t)(q[i] & 0x03FFFFFFu);
        if (off & 0x02000000) off |= (int32_t)0xFC000000;
        char* insn = (char*)fn + i * 4;
        char* t = insn + ((intptr_t)off << 2);
        if (t > (char*)fn && t <= (char*)fn + 0x60) return t;
    }
    return fn;
}

static int inline_hook(void* target, void* hook, void** tramp_out) {
    if (!target) return 0;
    target = resolve_thunk(target);
    target = skip_split_prologue(target);
    if (already_hooked(target)) {
        LOGW("inline_hook: %p already patched", target);
        return 0;
    }
    if (has_pcrel16(target)) {
        LOGE("inline_hook: %p has PC-relative insn in first 16 bytes", target);
        return 0;
    }
    const uint32_t* ins = (const uint32_t*)target;
    for (int i = 0; i < 4; i++) {
        if (ins[i] == 0xD65F03C0u) {
            LOGE("inline_hook: %p is a tiny function", target);
            return 0;
        }
    }
    size_t ps = (size_t)getpagesize();
    unsigned char* tramp = (unsigned char*)mmap(NULL, ps, PROT_READ | PROT_WRITE | PROT_EXEC,
                                                MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tramp == MAP_FAILED) return 0;
    memcpy(tramp, target, 16);
    write_jump(tramp + 16, (char*)target + 16);

    uintptr_t page = (uintptr_t)target & ~(uintptr_t)(ps - 1);
    if (mprotect((void*)page, ps, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        munmap(tramp, ps);
        return 0;
    }
    write_jump(target, hook);
    __builtin___clear_cache((char*)target, (char*)target + 16);
    mprotect((void*)page, ps, PROT_READ | PROT_EXEC);
    *tramp_out = tramp;
    return 1;
}

/* GOT (PLT) hook: the calls we care about inside libxrshell go through its PLT
 * (verified with objdump), so replacing the 8-byte GOT slot is atomic and does
 * not touch code that other threads may be executing. Preferred over inline
 * patching. */
static int got_hook(const struct dl_phdr_info* info, const char* name,
                    void* hook, void** orig_out) {
    struct dyn_info di;
    if (!gather_dyn(info, &di) || !di.jmprel || !di.pltrelsz) return 0;
    size_t n = di.pltrelsz / sizeof(ElfW(Rela));
    size_t ps = (size_t)getpagesize();
    for (size_t i = 0; i < n; i++) {
        const ElfW(Rela)* r = &di.jmprel[i];
        uint32_t si = (uint32_t)(r->r_info >> 32);
        const ElfW(Sym)* sym = &di.symtab[si];
        if (!sym->st_name || sym->st_name >= di.strsz) continue;
        if (strcmp(di.strtab + sym->st_name, name) != 0) continue;
        void** got = (void**)(di.bias + r->r_offset);
        void* orig = *got;
        if (!orig) return 0;
        /* If the slot has not been resolved yet it holds a PLT stub; calling
         * that stub would run the dynamic resolver, which overwrites our hook
         * with the real address. All targets here are defined in libxrshell,
         * so use the symbol's address as the real entry instead. */
        if (sym->st_shndx != SHN_UNDEF && sym->st_value) {
            orig = (void*)(di.bias + sym->st_value);
        }
        uintptr_t page = (uintptr_t)got & ~(uintptr_t)(ps - 1);
        if (mprotect((void*)page, ps, PROT_READ | PROT_WRITE) != 0) return 0;
        *got = hook;
        __builtin___clear_cache((char*)got, (char*)got + sizeof(void*));
        mprotect((void*)page, ps, PROT_READ);
        *orig_out = orig;
        return 1;
    }
    return 0;
}

static int is_pcrel_insn(uint32_t x) {
    if ((x & 0xFC000000u) == 0x14000000u) return 1; /* B  */
    if ((x & 0xFC000000u) == 0x94000000u) return 1; /* BL */
    if ((x & 0x9F000000u) == 0x90000000u) return 1; /* ADRP */
    if ((x & 0x9F000000u) == 0x10000000u) return 1; /* ADR */
    if ((x & 0x3B000000u) == 0x18000000u) return 1; /* LDR literal W */
    if ((x & 0xFF000000u) == 0x58000000u) return 1; /* LDR literal X */
    return 0;
}

/* 4-byte branch hook for virtual functions (no GOT slot), e.g.
 * QuadLayer::fillLayerContent. The first instruction is relocated into a
 * trampoline within +/-128 MB; the entry is replaced by a single B, which is
 * one atomic 4-byte store. */
static int branch_hook(void* target, void* hook, void** tramp_out) {
    uint32_t insn = *(uint32_t*)target;
    if (is_pcrel_insn(insn)) return 0;
    size_t ps = (size_t)getpagesize();
    void* tramp = NULL;
    uintptr_t base = (uintptr_t)target & ~(uintptr_t)0xFFFFF;
    for (int i = 1; i <= 64 && !tramp; i++) {
        intptr_t delta = (intptr_t)((i & 1) ? (i * 0x200000) : -(i * 0x200000));
        void* hint = (void*)(base + delta);
        void* p = mmap(hint, ps, PROT_READ | PROT_WRITE | PROT_EXEC,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (p == MAP_FAILED) continue;
        intptr_t d = (intptr_t)p - (intptr_t)target;
        if (d >= -(intptr_t)(1 << 27) && d < (intptr_t)(1 << 27)) tramp = p;
        else munmap(p, ps);
    }
    if (!tramp) return 0;

    uint32_t* t = (uint32_t*)tramp;
    t[0] = insn;
    intptr_t back = ((intptr_t)target + 4) - ((intptr_t)tramp + 4);
    t[1] = 0x14000000u | ((uint32_t)(back >> 2) & 0x03FFFFFFu);
    __builtin___clear_cache((char*)tramp, (char*)tramp + 8);

    intptr_t fwd = (intptr_t)tramp - (intptr_t)target;
    uint32_t patch = 0x14000000u | ((uint32_t)(fwd >> 2) & 0x03FFFFFFu);
    uintptr_t page = (uintptr_t)target & ~(uintptr_t)(ps - 1);
    if (mprotect((void*)page, ps, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        munmap(tramp, ps);
        return 0;
    }
    *(uint32_t*)target = patch;
    __builtin___clear_cache((char*)target, (char*)target + 4);
    mprotect((void*)page, ps, PROT_READ | PROT_EXEC);
    *tramp_out = tramp;
    return 1;
}

/* ------------------------------------------------------- libxrshell hooks */

typedef void* (*create_layer_fn)(void* self, int type, int subtype, unsigned id, void* xform);
typedef void* (*create_layer_v2_fn)(void* self, int type, int subtype, unsigned id, void* xform,
                                    int extra1, int extra2);
typedef void* (*create_surface_fn)(void* pm, int panel_id, int w, int h, float scale);
typedef void (*add_panel_fn)(void* pm, void* panel);
typedef void (*destroy_panel_fn)(void* pm, int panel_id);
typedef void (*remove_panel_fn)(void* pm, int panel_id);
typedef void (*fill_layer_fn)(void* layer);
static void (*g_orig_on_frame)(void*);
typedef struct { float x, y, z, w; } pt_quat;
typedef void (*set_position_fn)(void* tr, const float* pos);
typedef void (*set_orientation_fn)(void* tr, const float* quat);
typedef void* (*op_new_fn)(size_t);
typedef void (*copy_ctor_fn)(void* dst, const void* src);

static create_layer_fn g_orig_create_layer;
static create_layer_v2_fn g_orig_create_layer_v2;
static void (*g_orig_draw_models)(void* scene);
static void (*g_orig_render_before_model)(void* scene);
static void (*g_remove_transform)(void* self, void* child);
static create_surface_fn g_orig_create_surface;
static add_panel_fn g_orig_add_panel;
static destroy_panel_fn g_orig_destroy_panel;
static remove_panel_fn g_orig_remove_panel;
static fill_layer_fn g_orig_fill_layer;
static set_position_fn g_set_world_pos;
static pt_quat (*g_get_world_quat)(void*);
static set_orientation_fn g_set_world_quat;
static op_new_fn g_operator_new;
static copy_ctor_fn g_xform_copy_ctor;

/* libxrshell layout differs between PICO OS 5.13.7 and 5.15.4: values below
 * are verified against libxrshell.so build ids 3347ba0f... (5.13.7) and
 * 0288a7f5... (5.15.4). 5.15.4 moved Panel/QuadLayer fields, grew
 * XRTransform to 0x228 and replaced Scene::draw with drawModels stages. */
typedef struct {
    int panel_id_off;
    int panel_layer_off;
    int quad_size_off;
    int bone_arr_off;
    int hand_type_off;
    int xform_size;
    int xform_parent_off;
    int modern;
} pt_layout;
static pt_layout g_layout = { 0x10, 0x58, 0x1b0, 0x788, 0x8c, 0x210, 0x200, 0 };

/* Hand tracking: HandInputSource layout:
 *   this+0x788 (5.13.7) / this+0x7a0 (5.15.4) -> array of 26 bone poses
 *   (28 bytes each: pos[3], quat[4]).
 * getIsHighConfidence() is called once per hand per frame from Hand::update
 * via the PLT, which gives us the stable HandInputSource pointers. */
/* 28 bytes: glm::vec3 pos at 0, glm::quat (w,x,y,z) at 0xc. */
typedef struct { float pos[3]; float qw, qx, qy, qz; } pt_bone_pose;
typedef bool (*high_conf_fn)(const void*);
typedef const pt_bone_pose* (*get_bone_pose_fn)(const void*, unsigned);
static high_conf_fn g_orig_high_conf;
typedef void (*update_pose_fn)(void* self, long time, void* pose);
static update_pose_fn g_orig_update_pose;
static get_bone_pose_fn g_get_bone_pose;
/* Visual hand-model world matrix captured from Hand::update (after the
 * engine's own grip/offset/scale transform). Used to map raw joint poses to
 * the exact same space the rendered hand mesh uses. */
typedef void (*hand_update_fn)(void*, void*, bool);
static hand_update_fn g_orig_hand_update;
static float g_hmat[2][16];
static int g_hmat_ok[2];
static void hook_hand_update(void* self, void* clock, bool vis) {
    if (g_orig_hand_update) g_orig_hand_update(self, clock, vis);
    if (!self) return;
    int type = *(int*)((char*)self + g_layout.hand_type_off);
    int idx = -1;
    if (type == 16 || type == 0x10) idx = 0;
    else if (type == 32 || type == 0x20) idx = 1;
    static int logged[2];
    if (idx >= 0) {
        memcpy(g_hmat[idx], (const char*)self + 0x18, 64);
        if (!g_hmat_ok[idx]) {
            g_hmat_ok[idx] = 1;
        }
        const float* m = g_hmat[idx];
        int nonident = (m[0] < 0.98f || m[0] > 1.02f || m[5] < 0.98f || m[5] > 1.02f ||
                        m[10] < 0.98f || m[10] > 1.02f ||
                        m[12] > 0.01f || m[12] < -0.01f ||
                        m[13] > 0.01f || m[13] < -0.01f ||
                        m[14] > 0.01f || m[14] < -0.01f ||
                        m[1] > 0.02f || m[1] < -0.02f ||
                        m[4] > 0.02f || m[4] < -0.02f);
        if (!logged[idx]) {
            logged[idx] = 1;
            LOGI("hand model mat side=%d type=%d rows: [%.3f %.3f %.3f %.3f] [%.3f %.3f %.3f %.3f] [%.3f %.3f %.3f %.3f] [%.3f %.3f %.3f %.3f]",
                 idx, type,
                 m[0], m[4], m[8], m[12],
                 m[1], m[5], m[9], m[13],
                 m[2], m[6], m[10], m[14],
                 m[3], m[7], m[11], m[15]);
        }
        if (nonident && !logged[idx+2]) {
            logged[idx+2] = 2;
            LOGI("hand model mat CHANGED side=%d rows: [%.3f %.3f %.3f %.3f] [%.3f %.3f %.3f %.3f] [%.3f %.3f %.3f %.3f] [%.3f %.3f %.3f %.3f]",
                 idx,
                 m[0], m[4], m[8], m[12],
                 m[1], m[5], m[9], m[13],
                 m[2], m[6], m[10], m[14],
                 m[3], m[7], m[11], m[15]);
        }
    }
}
typedef void* (*get_panel_by_id_fn)(void*, int);
static get_panel_by_id_fn g_get_panel_by_id;
static void* g_pm;
static void* g_hand_src[PT_TOUCH_HANDS];
static int32_t g_hand_side[PT_TOUCH_HANDS];
static volatile int32_t g_hand_valid[PT_TOUCH_HANDS];
static volatile uint32_t g_hand_ms[PT_TOUCH_HANDS];
static float g_delta_q[PT_MAX][4];
static float g_touch_pos[PT_MAX][3];
static int g_touch_ready[PT_MAX];
static int32_t g_touch_panel_id[PT_MAX];
static volatile uint32_t g_fill_n, g_frame_n;
static volatile uint32_t g_last_vis_id = 0xffffffffu;
static volatile int32_t g_last_vis_val;
static uint32_t g_vis_calls;

typedef void (*set_panel_visible_fn)(void* pm, int id, bool visible);
typedef void (*set_panel_visible3_fn)(void* pm, int id, bool visible, int extra);
static set_panel_visible_fn g_orig_set_visible;
static set_panel_visible3_fn g_orig_set_visible3;
typedef void (*layer_visible_fn)(void* layer, int visible);
static layer_visible_fn g_set_layer_visible;
static void* layer_get(int id);

/* XREngine::getHeadPosition() returns vec3 in s0..s2; getHeadRotation()
 * returns glm::quat in s0..s3 as (w,x,y,z). */
typedef struct { float x, y, z; } pt_vec3;
typedef struct { float w, x, y, z; } pt_quat_w;
typedef pt_vec3 (*head_pos_fn)(void* engine);
typedef pt_quat_w (*head_rot_fn)(void* engine);
static void* g_engine;
static head_pos_fn g_head_pos;
static head_rot_fn g_head_rot;

static void on_panel_visible(int id, bool visible) {
    g_vis_calls++;
    uint32_t last = g_last_vis_id;
    if (last != (uint32_t)id || g_last_vis_val != (int32_t)visible) {
        g_last_vis_id = (uint32_t)id;
        g_last_vis_val = visible ? 1 : 0;
        LOGI("setPanelVisible id=%d v=%d", id, visible ? 1 : 0);
    }
    /* Panels are rendered by us inside the projection layer with real depth
     * testing; keep the engine's own composite QuadLayer out of the way. */
    if (visible && g_set_layer_visible && g_state && g_state->magic == PT_MAGIC) {
        for (int s = 0; s < PT_MAX; s++) {
            volatile pt_slot* sl = &g_state->slot[s];
            if (sl->enable && sl->id == id && sl->epoch == g_state->epoch) {
                if (sl->mode != 4) {
                    void* layer = layer_get(id);
                    if (layer) g_set_layer_visible(layer, 0);
                }
                break;
            }
        }
    }
}

static void hook_set_panel_visible(void* pm, int id, bool visible) {
    if (g_orig_set_visible) g_orig_set_visible(pm, id, visible);
    on_panel_visible(id, visible);
}

static void hook_set_panel_visible3(void* pm, int id, bool visible, int extra) {
    if (g_orig_set_visible3) g_orig_set_visible3(pm, id, visible, extra);
    on_panel_visible(id, visible);
}

typedef struct {
    int id;
    void* layer;
} layer_entry;

typedef struct {
    uint32_t kind;   /* 1 add, 2 pair, 3 remove */
    int32_t id;
    void* layer;
    uint32_t ms;
} pt_event;

static layer_entry g_layers[PT_MAX_LAYERS];
static pt_event g_events[48];
static uint32_t g_event_w;
static void* g_own[PT_MAX];
static int32_t g_own_id[PT_MAX];
static float g_last_pos[PT_MAX][3];
static float g_last_quat[PT_MAX][4];
static int g_last_valid[PT_MAX];
static uint32_t g_last_apply_ms[PT_MAX];
static float g_base_q[PT_MAX][4];
static void* g_lib_base;
static int g_hooked;

/* QuadLayer::CreateLayer builds a layer before createPanelSurface() is called
 * for the same panel on the same thread. Keep the newest one thread-local so
 * createPanelSurface() can pair it when addPanel() did not run (raw panels). */
static __thread void* tls_layer;
static __thread int tls_fresh;

static uint32_t now_ms(void) {
    struct timeval tv;
    gettimeofday(&tv, NULL);
    return (uint32_t)(tv.tv_sec * 1000u + tv.tv_usec / 1000u);
}

static void q_mul4(const float* a, const float* b, float* o) {
    float ax = a[0], ay = a[1], az = a[2], aw = a[3];
    float bx = b[0], by = b[1], bz = b[2], bw = b[3];
    o[0] = aw * bx + ax * bw + ay * bz - az * by;
    o[1] = aw * by - ax * bz + ay * bw + az * bx;
    o[2] = aw * bz + ax * by - ay * bx + az * bw;
    o[3] = aw * bw - ax * bx - ay * by - az * bz;
}

static void q_rotv(const float* q, const float* v, float* o) {
    float qx = q[0], qy = q[1], qz = q[2], qw = q[3];
    float vx = v[0], vy = v[1], vz = v[2];
    /* t = 2 * cross(q.xyz, v) */
    float tx = 2.0f * (qy * vz - qz * vy);
    float ty = 2.0f * (qz * vx - qx * vz);
    float tz = 2.0f * (qx * vy - qy * vx);
    o[0] = vx + qw * tx + (qy * tz - qz * ty);
    o[1] = vy + qw * ty + (qz * tx - qx * tz);
    o[2] = vz + qw * tz + (qx * ty - qy * tx);
}

static void event_push(uint32_t kind, int id, void* layer) {
    uint32_t i = __sync_fetch_and_add(&g_event_w, 1) % (sizeof g_events / sizeof g_events[0]);
    g_events[i].kind = kind;
    g_events[i].id = id;
    g_events[i].layer = layer;
    g_events[i].ms = now_ms();
}

static void layer_put(int id, void* layer) {
    if (id <= 0) return;
    for (int i = 0; i < PT_MAX_LAYERS; i++) {
        if (g_layers[i].id == id) { g_layers[i].layer = layer; return; }
    }
    for (int i = 0; i < PT_MAX_LAYERS; i++) {
        if (g_layers[i].id == 0) { g_layers[i].id = id; g_layers[i].layer = layer; return; }
    }
}

static void layer_drop(int id) {
    for (int i = 0; i < PT_MAX_LAYERS; i++) {
        if (g_layers[i].id == id) { g_layers[i].id = 0; g_layers[i].layer = NULL; return; }
    }
}

static void* layer_get(int id) {
    for (int i = 0; i < PT_MAX_LAYERS; i++)
        if (g_layers[i].id == id) return g_layers[i].layer;
    return NULL;
}

static void* ensure_own_transform(int s, void* layer, void* current) {
    if (!g_own[s]) {
        size_t sz = (size_t)g_layout.xform_size;
        void* obj = g_operator_new ? g_operator_new(sz) : memalign(16, sz);
        if (!obj) return current;
        memset(obj, 0, sz);
        if (g_xform_copy_ctor) g_xform_copy_ctor(obj, current);
        if (g_layout.modern && g_remove_transform) {
            /* 5.15.4 copy ctor registers the copy in the source parent's child
             * list; detach it, keep the parent pointer like the 5.13.7 copy. */
            void* parent = *(void**)((char*)obj + g_layout.xform_parent_off);
            if ((uintptr_t)parent > 0x10000) {
                g_remove_transform(parent, obj);
                *(void**)((char*)obj + g_layout.xform_parent_off) = parent;
            }
        }
        g_own[s] = obj;
        LOGI("slot %d: private XRTransform %p (from %p)", s, obj, current);
    }
    *(void**)((char*)layer + 0x8) = g_own[s];
    return g_own[s];
}

static int pose_changed(int s, const float* pos, const float* q) {
    if (!g_last_valid[s]) return 1;
    for (int i = 0; i < 3; i++) {
        float d = pos[i] - g_last_pos[s][i];
        if (d > 1e-4f || d < -1e-4f) return 1;
    }
    float dot = 0.0f;
    for (int i = 0; i < 4; i++) dot += q[i] * g_last_quat[s][i];
    if (dot < 0.0f) dot = -dot;
    return dot < 0.9999f;
}

/* apply_one() writes one slot's world pose/size into its layer. It is called
 * from two places on the render thread:
 *   - QuadLayer::fillLayerContent(), right before submission (covers normal
 *     panels and is where the engine reads the transform);
 *   - XREngine::onFrame(), so a panel that is currently culled (for example a
 *     freshly created panel still at an off-view default transform) is moved
 *     into view before the engine decides what to submit.
 * Without the onFrame pass, a panel that is never submitted can never receive
 * its pose: fillLayerContent is only called for submitted layers. */
static void apply_one(int s, void* layer) {
    volatile pt_state* st = g_state;
    if (!st || !layer) return;
    volatile pt_slot* sl = &st->slot[s];

    void* cur = *(void**)((char*)layer + 0x8);
    if ((uintptr_t)cur < 0x10000 || ((uintptr_t)cur & 7)) return;

    /* A slot may be reused for a different panelId later; start over with a
     * fresh transform copy and a fresh natural orientation. */
    if (g_own_id[s] != sl->id) {
        g_own[s] = 0;
        memset(g_base_q[s], 0, sizeof g_base_q[s]);
        g_last_valid[s] = 0;
        g_last_apply_ms[s] = 0;
        g_touch_ready[s] = 0;
    }

    /* Capture the panel's natural world orientation once, before the private
     * copy replaces the shared scene transform. The slot quaternion is then
     * applied as a delta on top of it, otherwise an identity quaternion flips
     * the panel (the engine's scene node carries a 180 degree correction). */
    if (!g_own[s] && g_get_world_quat) {
        pt_quat bq = g_get_world_quat(cur);
        g_base_q[s][0] = bq.x;
        g_base_q[s][1] = bq.y;
        g_base_q[s][2] = bq.z;
        g_base_q[s][3] = bq.w;
    }

    void* tr = ensure_own_transform(s, layer, cur);
    if ((uintptr_t)tr < 0x10000) return;

    float q[4] = {sl->quat[0], sl->quat[1], sl->quat[2], sl->quat[3]};
    float n2 = q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3];
    if (n2 < 1e-6f) {
        q[0] = q[1] = q[2] = 0.0f;
        q[3] = 1.0f;
    } else if (n2 < 0.99f || n2 > 1.01f) {
        float inv = 1.0f / __builtin_sqrtf(n2);
        for (int i = 0; i < 4; i++) q[i] *= inv;
    }
    float bq[4] = {g_base_q[s][0], g_base_q[s][1], g_base_q[s][2], g_base_q[s][3]};
    float bn = bq[0] * bq[0] + bq[1] * bq[1] + bq[2] * bq[2] + bq[3] * bq[3];
    int has_base = bn > 0.25f;
    float pos[3];
    float dq[4];
    if (sl->mode == 0 && g_engine && g_head_pos && g_head_rot) {
        /* Head-relative: pos is an offset in head space (x right, y up,
         * z backward, so -Z is forward), quat is a visual delta on top of
         * the head orientation. The panel's visual frame therefore follows
         * the head and stays directly in front of the user. */
        pt_vec3 hp = g_head_pos(g_engine);
        pt_quat_w hr = g_head_rot(g_engine);
        float hq[4] = {hr.x, hr.y, hr.z, hr.w};
        float hn = hq[0] * hq[0] + hq[1] * hq[1] + hq[2] * hq[2] + hq[3] * hq[3];
        if (hn < 1e-6f) {
            hq[0] = hq[1] = hq[2] = 0.0f; hq[3] = 1.0f;
        } else if (hn < 0.99f || hn > 1.01f) {
            float inv = 1.0f / __builtin_sqrtf(hn);
            for (int i = 0; i < 4; i++) hq[i] *= inv;
        }
        float off[3] = {sl->pos[0], sl->pos[1], sl->pos[2]};
        float roff[3];
        q_rotv(hq, off, roff);
        pos[0] = hp.x + roff[0];
        pos[1] = hp.y + roff[1];
        pos[2] = hp.z + roff[2];
        q_mul4(hq, q, dq); /* world visual delta = head * relative */
        if (has_base) q_mul4(dq, bq, q); /* q_final = dq * q_base */
        else memcpy(q, dq, sizeof q);
    } else if (sl->mode == 2 || sl->mode == 4) {
        /* Absolute world anchor with the slot quaternion interpreted directly
         * as the panel's visual world delta (no engine base/conjugation).
         * mode 4 = native / system-managed panel (IME keyboard): drive pose and
         * size of the existing native layer but keep it visible and do not
         * render our own quad/chrome for it. */
        pos[0] = sl->pos[0]; pos[1] = sl->pos[1]; pos[2] = sl->pos[2];
        memcpy(dq, q, sizeof dq);
        if (has_base) q_mul4(dq, bq, q); /* q_final = dq * q_base */
        else memcpy(q, dq, sizeof q);
    } else {
        pos[0] = sl->pos[0]; pos[1] = sl->pos[1]; pos[2] = sl->pos[2];
        if (has_base) {
            q_mul4(bq, q, q); /* q_final = q_base * q_slot */
            float cq[4] = {-bq[0], -bq[1], -bq[2], bq[3]};
            q_mul4(q, cq, dq);
        } else {
            memcpy(dq, q, sizeof dq);
        }
    }
    /* World-space delta rotation from the panel's natural (identity-slot)
     * pose. Touch mapping uses dq so that at identity the panel's visual
     * right/up are world +X/+Y. */
    memcpy(g_delta_q[s], dq, sizeof dq);
    memcpy(g_touch_pos[s], pos, sizeof pos);
    g_touch_panel_id[s] = sl->id;
    g_touch_ready[s] = 1;
    uint32_t ms = now_ms();
    /* Re-assert once a second even if the slot did not change: a reparent or a
     * resize may have reset the transform behind our back. */
    if (pose_changed(s, pos, q) || (ms - g_last_apply_ms[s]) > 1000) {
        g_set_world_pos(tr, pos);
        g_set_world_quat(tr, q);
        memcpy(g_last_pos[s], pos, sizeof pos);
        memcpy(g_last_quat[s], q, sizeof q);
        g_last_valid[s] = 1;
        g_last_apply_ms[s] = ms;
    }

    if (sl->w > 0.0f && sl->h > 0.0f) {
        int so = g_layout.quad_size_off;
        *(float*)((char*)layer + so) = sl->w;
        *(float*)((char*)layer + so + 4) = sl->h;
    }
    if (sl->mode != 4 && g_set_layer_visible) g_set_layer_visible(layer, 0);
    g_own_id[s] = sl->id;
}

static int slot_active(int s) {
    volatile pt_state* st = g_state;
    if (!st || st->magic != PT_MAGIC) return 0;
    volatile pt_slot* sl = &st->slot[s];
    if (!sl->enable || sl->id <= 0 || sl->epoch != st->epoch) {
        g_own_id[s] = -1;
        g_last_valid[s] = 0;
        g_touch_ready[s] = 0;
        return 0;
    }
    return 1;
}

/* Read-only variant for the worker thread (no render-thread state writes). */
static int slot_is_active(int s) {
    volatile pt_state* st = g_state;
    if (!st || st->magic != PT_MAGIC) return 0;
    volatile pt_slot* sl = &st->slot[s];
    return sl->enable && sl->id > 0 && sl->epoch == st->epoch;
}

static void apply_pose(void* layer) {
    volatile pt_state* st = g_state;
    if (!st || !g_set_world_pos || !g_set_world_quat) return;
    if ((uintptr_t)layer < 0x10000 || ((uintptr_t)layer & 7)) return;
    for (int s = 0; s < PT_MAX; s++) {
        if (!slot_active(s)) continue;
        if (layer_get(st->slot[s].id) != layer) continue;
        apply_one(s, layer);
    }
}

static void apply_all(void) {
    volatile pt_state* st = g_state;
    if (!st || !g_set_world_pos || !g_set_world_quat) return;
    for (int s = 0; s < PT_MAX; s++) {
        if (!slot_active(s)) continue;
        void* layer = layer_get(st->slot[s].id);
        if ((uintptr_t)layer < 0x10000 || ((uintptr_t)layer & 7)) continue;
        apply_one(s, layer);
    }
}

static void touch_tick(void);

static void hook_fill_layer(void* layer) {
    g_fill_n++;
    apply_pose(layer);
    if (g_orig_fill_layer) g_orig_fill_layer(layer);
}

static void record_hand(const void* self, bool valid) {
    if (!self) return;
    static void* seen[8];
    static int seen_n;
    int known = 0;
    for (int i = 0; i < seen_n; i++) if (seen[i] == self) { known = 1; break; }
    if (!known && seen_n < 8) {
        seen[seen_n++] = (void*)self;
        LOGI("hand source seen #%d %p side=%d", seen_n, self, *(const int32_t*)((const char*)self + 0x8));
    }
    int idx = -1;
    for (int i = 0; i < PT_TOUCH_HANDS; i++) {
        if (__atomic_load_n(&g_hand_src[i], __ATOMIC_RELAXED) == self) { idx = i; break; }
    }
    if (idx < 0) {
        for (int i = 0; i < PT_TOUCH_HANDS; i++) {
            if (__atomic_load_n(&g_hand_src[i], __ATOMIC_RELAXED) == NULL) {
                if (__sync_bool_compare_and_swap(&g_hand_src[i], NULL, (void*)self)) {
                    g_hand_side[i] = *(const int32_t*)((const char*)self + 0x8);
                    LOGI("hand[%d] source=%p side=%d", i, self, g_hand_side[i]);
                    idx = i;
                    break;
                }
            }
        }
    }
    if (idx >= 0) {
        __atomic_store_n(&g_hand_valid[idx], valid ? 1 : 0, __ATOMIC_RELAXED);
        __atomic_store_n(&g_hand_ms[idx], now_ms(), __ATOMIC_RELAXED);
    }
}

static bool hook_get_high_conf(const void* self) {
    bool r = g_orig_high_conf ? g_orig_high_conf(self) : false;
    record_hand(self, r);
    return r;
}

/* InputManager calls HandInputSource::updatePose(time, pose) every frame for
 * each hand source, and that is the call that fills the +0x270 joint array.
 * Hooking it gives us the live sources and a fresh timestamp even when the
 * high-confidence helper path is not executed. */
static void hook_update_pose(void* self, long time, void* pose) {
    record_hand(self, true);
    if (g_orig_update_pose) g_orig_update_pose(self, time, pose);
}

static void tip_write(volatile pt_tip* t, int down, int panel_id, float u, float v,
                      float lx, float ly, float lz) {
    uint32_t s = t->seq;
    if ((s & 1u) == 0) t->seq = s + 1;
    t->down = down;
    t->panel_id = panel_id;
    t->u = u;
    t->v = v;
    t->lx = lx;
    t->ly = ly;
    t->lz = lz;
    t->seq = s + 2;
}

typedef struct {
    int32_t down;
    int32_t panel_id;
    uint32_t last_valid_ms;
} pt_tip_ctrl;

static pt_tip_ctrl g_tip_ctrl[PT_TOUCH_TIPS];
static float g_tip_prev_z[PT_TOUCH_TIPS][PT_MAX];
static int32_t g_tip_prev_pid[PT_TOUCH_TIPS][PT_MAX];
static int32_t g_tip_arm[PT_TOUCH_TIPS][PT_MAX];

static void update_touch(void) {
    volatile pt_touch_state* t = g_touch;
    if (!t || t->magic != PT_TOUCH_MAGIC) return;
    volatile pt_state* st = g_state;
    static const unsigned kTipBone[5] = {5, 10, 15, 20, 25}; /* thumb..pinky tip */
    static const unsigned kPrevBone[5] = {4, 9, 14, 19, 24}; /* distal joint */
    static uint32_t ext_ms;
    static float g_tip_ext = -0.025f;
    static float g_tip_engage = 0.002f;
    static float g_tip_hold = 0.010f;
    /* Contact is a through-plane column: once DOWN, the finger may pass to
     * the back (dz < 0), keep holding and drag behind the panel. It only
     * releases at the front hold distance, deep behind (tip_back_far), when
     * leaving the panel's xy footprint, or after a tracking loss longer than
     * tip_lost_ms. Re-engaging after a behind/lost release requires the finger
     * to come back to the front beyond tip_rearm (prevents double taps from
     * crossing the plane twice). */
    static float g_tip_back_far = 0.10f;
    static float g_tip_rearm = 0.015f;
    static int g_tip_lost_ms = 10;
    static int g_use_hmat = 0;
    uint32_t ms = now_ms();
    if ((uint32_t)(ms - ext_ms) > 400u) {
        char pb[32];
        ext_ms = ms;
        if (__system_property_get("persist.pt.tip_ext", pb) > 0) g_tip_ext = strtof(pb, NULL);
        if (__system_property_get("persist.pt.tip_engage", pb) > 0) g_tip_engage = strtof(pb, NULL);
        if (__system_property_get("persist.pt.tip_hold", pb) > 0) g_tip_hold = strtof(pb, NULL);
        if (__system_property_get("persist.pt.tip_back_far", pb) > 0) g_tip_back_far = strtof(pb, NULL);
        if (__system_property_get("persist.pt.tip_rearm", pb) > 0) g_tip_rearm = strtof(pb, NULL);
        if (__system_property_get("persist.pt.tip_lost_ms", pb) > 0) g_tip_lost_ms = atoi(pb);
        if (__system_property_get("persist.pt.hand_mat", pb) > 0) g_use_hmat = atoi(pb);
        if (g_tip_ext < -0.06f) g_tip_ext = -0.06f;
        if (g_tip_ext > 0.03f) g_tip_ext = 0.03f;
        if (g_tip_engage < 0.002f) g_tip_engage = 0.002f;
        if (g_tip_hold < g_tip_engage) g_tip_hold = g_tip_engage + 0.004f;
        if (g_tip_back_far < 0.02f) g_tip_back_far = 0.02f;
        if (g_tip_back_far > 0.40f) g_tip_back_far = 0.40f;
        if (g_tip_rearm < g_tip_engage + 0.004f)
            g_tip_rearm = g_tip_engage + 0.004f;
        if (g_tip_rearm > 0.15f) g_tip_rearm = 0.15f;
        if (g_tip_lost_ms < 0) g_tip_lost_ms = 0;
        if (g_tip_lost_ms > 500) g_tip_lost_ms = 500;
    }
    t->epoch = (uint32_t)getpid();

    for (int s = 0; s < PT_MAX; s++) {
        volatile pt_touch_state* tt = t;
        for (int i = 0; i < 4; i++) tt->panel_dq[s][i] = g_delta_q[s][i];
        for (int i = 0; i < 3; i++) tt->panel_pos[s][i] = g_touch_pos[s][i];
    }

    for (int h = 0; h < PT_TOUCH_HANDS; h++) {
        const pt_bone_pose* bones[5] = {0};
        const pt_bone_pose* prev_bones[5] = {0};
        void* src = __atomic_load_n(&g_hand_src[h], __ATOMIC_RELAXED);
        int conf = __atomic_load_n(&g_hand_valid[h], __ATOMIC_RELAXED);
        uint32_t last = __atomic_load_n(&g_hand_ms[h], __ATOMIC_RELAXED);
        int alive = last != 0 && (uint32_t)(ms - last) <= 300;
        if (src && alive && g_get_bone_pose) {
            for (int j = 0; j < 5; j++) {
                bones[j] = g_get_bone_pose(src, kTipBone[j]);
                prev_bones[j] = g_get_bone_pose(src, kPrevBone[j]);
            }
        }
        t->hand_valid[h] = alive ? (conf ? 2 : 1) : 0;

        for (int j = 0; j < 5; j++) {
            int idx = h * 5 + j;
            volatile pt_tip* out = &t->tip[idx];
            pt_tip_ctrl* ctrl = &g_tip_ctrl[idx];

            int pose_ok = 0;
            float p[3] = {0, 0, 0};
            if (bones[j]) {
                float rawp[3] = {bones[j]->pos[0], bones[j]->pos[1], bones[j]->pos[2]};
                t->world[idx][0] = rawp[0];
                t->world[idx][1] = rawp[1];
                t->world[idx][2] = rawp[2];
                t->world[idx][3] = bones[j]->qw;
                t->world[idx][4] = bones[j]->qx;
                t->world[idx][5] = bones[j]->qy;
                t->world[idx][6] = bones[j]->qz;
                /* The tracked tip joint sits inside the fingertip; the visible
                 * skin contact point is a little beyond it along the distal
                 * phalanx. Extrapolate along the previous->tip segment so the
                 * touch point matches where the hand mesh hits the panel. */
                p[0] = rawp[0]; p[1] = rawp[1]; p[2] = rawp[2];
                if (prev_bones[j] && g_tip_ext != 0.0f) {
                    float dx = rawp[0] - prev_bones[j]->pos[0];
                    float dy = rawp[1] - prev_bones[j]->pos[1];
                    float dz = rawp[2] - prev_bones[j]->pos[2];
                    float len = __builtin_sqrtf(dx * dx + dy * dy + dz * dz);
                    if (len > 1e-4f && len < 0.2f) {
                        float k = g_tip_ext / len;
                        p[0] += dx * k; p[1] += dy * k; p[2] += dz * k;
                    }
                }
                if (g_use_hmat && g_hmat_ok[h]) {
                    const float* m = g_hmat[h];
                    float x = p[0], y = p[1], z = p[2];
                    float nx = m[0] * x + m[4] * y + m[8] * z + m[12];
                    float ny = m[1] * x + m[5] * y + m[9] * z + m[13];
                    float nz = m[2] * x + m[6] * y + m[10] * z + m[14];
                    p[0] = nx; p[1] = ny; p[2] = nz;
                }
                float pn2 = p[0] * p[0] + p[1] * p[1] + p[2] * p[2];
                if (pn2 == pn2 && pn2 > 1e-6f && pn2 < 25.0f) pose_ok = 1;
            }

            if (!pose_ok) {
                for (int k = 0; k < 7; k++) t->world[idx][k] = 0.0f;
                if (ctrl->down) {
                    /* Keep the pointer alive across very short tracker
                     * dropouts (e.g. occluded while pushing through the
                     * panel); the last published tip remains in the shared
                     * file unchanged during the grace window. */
                    if ((uint32_t)(ms - ctrl->last_valid_ms)
                            <= (uint32_t)g_tip_lost_ms) {
                        continue;
                    }
                    ctrl->down = 0;
                    ctrl->panel_id = -1;
                }
                for (int s = 0; s < PT_MAX; s++) {
                    g_tip_arm[idx][s] = 0;
                    g_tip_prev_pid[idx][s] = -1;
                    g_tip_prev_z[idx][s] = 0.0f;
                }
                tip_write(out, 0, -1, 0, 0, 0, 0, 0);
                continue;
            }
            ctrl->last_valid_ms = ms;

            int target_s = -1;
            float target_dx = 0, target_dy = 0, target_dz = 0;
            int best_s = -1;
            float best_dist = 1e9f, best_dx = 0, best_dy = 0, best_dz = 0;
            int hover_s = -1;
            float hover_dist = 1e9f, hover_dx = 0, hover_dy = 0, hover_dz = 0;
            float dbg_dx = 0, dbg_dy = 0, dbg_dz = 0, dbg_d = 1e9f;

            for (int s = 0; s < PT_MAX && st; s++) {
                if (!slot_is_active(s) || !g_touch_ready[s]) continue;
                volatile pt_slot* sl = &st->slot[s];
                int32_t pid = g_touch_panel_id[s];
                if (pid != sl->id) continue;
                float w = sl->w, hh = sl->h;
                if (!(w > 0.0f) || !(hh > 0.0f)) continue;
                float rel[3] = {p[0] - g_touch_pos[s][0], p[1] - g_touch_pos[s][1],
                                p[2] - g_touch_pos[s][2]};
                float ax[3] = {1, 0, 0}, ay[3] = {0, 1, 0}, az[3] = {0, 0, 1};
                float rx[3], ry[3], rz[3];
                q_rotv(g_delta_q[s], ax, rx);
                q_rotv(g_delta_q[s], ay, ry);
                q_rotv(g_delta_q[s], az, rz);
                float dx = rel[0] * rx[0] + rel[1] * rx[1] + rel[2] * rx[2];
                float dy = rel[0] * ry[0] + rel[1] * ry[1] + rel[2] * ry[2];
                float dz = rel[0] * rz[0] + rel[1] * rz[1] + rel[2] * rz[2];
                float adz = dz < 0 ? -dz : dz;
                if (adz < dbg_d) { dbg_d = adz; dbg_dx = dx; dbg_dy = dy; dbg_dz = dz; }

                /* Per-tip/per-panel side history: arm only after the finger
                 * has been clearly in front (dz > tip_rearm); being behind
                 * clears the arm so a finger coming back from behind cannot
                 * start a fresh touch. */
                if (g_tip_prev_pid[idx][s] != pid) {
                    g_tip_prev_pid[idx][s] = pid;
                    g_tip_prev_z[idx][s] = dz;
                    g_tip_arm[idx][s] = 0;
                }
                float prev_z = g_tip_prev_z[idx][s];
                if (dz > g_tip_rearm) {
                    g_tip_arm[idx][s] = 1;
                } else if (dz < 0.0f && !(ctrl->down && ctrl->panel_id == pid)) {
                    g_tip_arm[idx][s] = 0;
                }

                /* Hover zone: finger approaching from either side within 12 cm
                 * and slightly outside the panel edges. Used only for the
                 * on-panel fingertip indicator overlay, not for touches. */
                float hxlim = w * 0.5f + 0.03f;
                float hylim = hh * 0.5f + 0.03f;
                if (adz < 0.12f && dx > -hxlim && dx < hxlim
                        && dy > -hylim && dy < hylim && adz < hover_dist) {
                    hover_dist = adz;
                    hover_s = s;
                    hover_dx = dx; hover_dy = dy; hover_dz = dz;
                }

                float xlim = w * 0.5f + 0.004f;
                float ylim = hh * 0.5f + 0.004f;
                int inside_xy = dx > -xlim && dx < xlim && dy > -ylim && dy < ylim;

                if (ctrl->down && ctrl->panel_id == pid) {
                    target_s = s;
                    target_dx = dx; target_dy = dy; target_dz = dz;
                } else if (!ctrl->down && inside_xy) {
                    /* Start only from the front side: either close to the
                     * plane while already armed in front, or detected crossing
                     * the engage threshold from the front this frame. */
                    if (dz <= g_tip_engage && dz >= -g_tip_back_far
                            && (prev_z > g_tip_engage
                                || (dz >= 0.0f && g_tip_arm[idx][s]))) {
                        if (adz < best_dist) {
                            best_dist = adz;
                            best_s = s;
                            best_dx = dx; best_dy = dy; best_dz = dz;
                        }
                    }
                }
                g_tip_prev_z[idx][s] = dz;
            }

            int is_down = 0;
            if (ctrl->down) {
                if (target_s >= 0 && st) {
                    float w = st->slot[target_s].w, hh = st->slot[target_s].h;
                    float xlim = w * 0.5f + 0.004f;
                    float ylim = hh * 0.5f + 0.004f;
                    int inside_xy = target_dx > -xlim && target_dx < xlim
                            && target_dy > -ylim && target_dy < ylim;
                    if (inside_xy && target_dz >= -g_tip_back_far
                            && target_dz <= g_tip_hold) {
                        float u = target_dx / w + 0.5f;
                        float v = 0.5f - target_dy / hh;
                        if (u < 0) u = 0;
                        if (u > 1) u = 1;
                        if (v < 0) v = 0;
                        if (v > 1) v = 1;
                        tip_write(out, 1, ctrl->panel_id, u, v,
                                  target_dx, target_dy, target_dz);
                        is_down = 1;
                    } else {
                        if (target_dz > g_tip_hold) {
                            /* Lifted in front: next approach from the front
                             * can engage immediately. */
                            g_tip_arm[idx][target_s] = 1;
                        } else {
                            /* Released behind / at the side: require a front
                             * re-arm before another DOWN. */
                            g_tip_arm[idx][target_s] = 0;
                        }
                        ctrl->down = 0;
                        ctrl->panel_id = -1;
                    }
                } else {
                    /* Panel disappeared or is not active any more. */
                    for (int s = 0; s < PT_MAX; s++) g_tip_arm[idx][s] = 0;
                    ctrl->down = 0;
                    ctrl->panel_id = -1;
                }
            }
            if (is_down) continue;

            if (!ctrl->down && best_s >= 0 && st) {
                float w = st->slot[best_s].w, hh = st->slot[best_s].h;
                float u = best_dx / w + 0.5f;
                float v = 0.5f - best_dy / hh;
                if (u < 0) u = 0;
                if (u > 1) u = 1;
                if (v < 0) v = 0;
                if (v > 1) v = 1;
                ctrl->down = 1;
                ctrl->panel_id = g_touch_panel_id[best_s];
                tip_write(out, 1, ctrl->panel_id, u, v,
                          best_dx, best_dy, best_dz);
            } else if (hover_s >= 0 && st) {
                float w = st->slot[hover_s].w, hh = st->slot[hover_s].h;
                float u = hover_dx / w + 0.5f;
                float v = 0.5f - hover_dy / hh;
                if (u < 0) u = 0;
                if (u > 1) u = 1;
                if (v < 0) v = 0;
                if (v > 1) v = 1;
                tip_write(out, 0, g_touch_panel_id[hover_s], u, v,
                          hover_dx, hover_dy, hover_dz);
            } else {
                tip_write(out, 0, -1, 0, 0, dbg_dx, dbg_dy, dbg_dz);
            }
        }
    }
    /* Project both hand skeletons into every active panel's visual frame for
     * the on-panel hand-model indicator overlay. */
    for (int s = 0; s < PT_MAX; s++) {
        int active = st && slot_is_active(s) && g_touch_ready[s];
        if (active) {
            volatile pt_slot* sl = &st->slot[s];
            if (!(sl->w > 0.0f) || !(sl->h > 0.0f) || g_touch_panel_id[s] != sl->id)
                active = 0;
        }
        t->slot_panel_id[s] = active ? g_touch_panel_id[s] : -1;
        if (!active) {
            /* still zero valid flags cheaply via memset-like loop on next? */
            for (int h = 0; h < PT_TOUCH_HANDS; h++)
                for (int j = 0; j < PT_TOUCH_JOINTS; j++)
                    t->joints[s][h][j][3] = 0.0f;
            continue;
        }
        volatile pt_slot* sl = &st->slot[s];
        float w = sl->w, hh = sl->h;
        float ax[3] = {1, 0, 0}, ay[3] = {0, 1, 0}, az[3] = {0, 0, 1};
        float rx[3], ry[3], rz[3];
        q_rotv(g_delta_q[s], ax, rx);
        q_rotv(g_delta_q[s], ay, ry);
        q_rotv(g_delta_q[s], az, rz);
        for (int h = 0; h < PT_TOUCH_HANDS; h++) {
            void* src = __atomic_load_n(&g_hand_src[h], __ATOMIC_RELAXED);
            uint32_t last = __atomic_load_n(&g_hand_ms[h], __ATOMIC_RELAXED);
            int alive = src && last && (uint32_t)(ms - last) <= 300 && g_get_bone_pose;
            for (int j = 0; j < PT_TOUCH_JOINTS; j++) {
                float u = 0, v = 0, dz = 0, ok = 0;
                if (alive) {
                    const pt_bone_pose* b = g_get_bone_pose(src, (unsigned)j);
                    if (b) {
                        float p[3] = {b->pos[0], b->pos[1], b->pos[2]};
                        float pn2 = p[0] * p[0] + p[1] * p[1] + p[2] * p[2];
                        if (pn2 == pn2 && pn2 > 1e-6f && pn2 < 25.0f) {
                            float rel[3] = {p[0] - g_touch_pos[s][0],
                                            p[1] - g_touch_pos[s][1],
                                            p[2] - g_touch_pos[s][2]};
                            float dx = rel[0] * rx[0] + rel[1] * rx[1] + rel[2] * rx[2];
                            float dy = rel[0] * ry[0] + rel[1] * ry[1] + rel[2] * ry[2];
                            float dzz = rel[0] * rz[0] + rel[1] * rz[1] + rel[2] * rz[2];
                            /* Wide enough to include the external bars/border
                             * even at the minimum panel scale. */
                            if (dx > -w * 2.5f && dx < w * 2.5f && dy > -hh * 2.5f
                                    && dy < hh * 2.5f && dzz > -0.25f && dzz < 0.45f) {
                                u = dx / w + 0.5f;
                                v = 0.5f - dy / hh;
                                dz = dzz;
                                ok = 1.0f;
                            }
                        }
                    }
                }
                t->joints[s][h][j][0] = u;
                t->joints[s][h][j][1] = v;
                t->joints[s][h][j][2] = dz;
                t->joints[s][h][j][3] = ok;
            }
        }
    }
    int count = 0;
    for (int h = 0; h < PT_TOUCH_HANDS; h++)
        if (__atomic_load_n(&g_hand_src[h], __ATOMIC_RELAXED)) count++;
    t->hand_count = count;
    t->frame = t->frame + 1;
}

static uint32_t g_last_touch_ms;

static void touch_tick(void) {
    if (!g_touch) return;
    uint32_t ms = now_ms();
    if ((uint32_t)(ms - g_last_touch_ms) < 8) return;
    g_last_touch_ms = ms;
    update_touch();
}

/* ------------------------------------------- projection-layer GL compositing */
typedef unsigned int GLe;
typedef unsigned int GLuint_;
typedef int GLi;
typedef int GLint_;
typedef int GLsizei_;
typedef unsigned char GLb;
typedef unsigned char GLboolean_;
typedef float GLf;
typedef float GLfloat_;
typedef char GLc;
typedef char GLchar_;

typedef void (*cam_to_matrix_fn)(void* cam, float* view, float* proj, int eye);
static cam_to_matrix_fn g_cam_to_matrix;
static void (*g_orig_scene_draw)(void* scene);
static volatile uint32_t g_scene_draws;

static GLuint_ (*p_glCreateShader)(GLe);
static void (*p_glShaderSource)(GLuint_, GLi, const GLc* const*, const GLi*);
static void (*p_glCompileShader)(GLuint_);
static void (*p_glGetShaderiv)(GLuint_, GLe, GLi*);
static void (*p_glGetShaderInfoLog)(GLuint_, GLi, GLi*, GLc*);
static GLuint_ (*p_glCreateProgram)(void);
static void (*p_glAttachShader)(GLuint_, GLuint_);
static void (*p_glLinkProgram)(GLuint_);
static void (*p_glGetProgramiv)(GLuint_, GLe, GLi*);
static void (*p_glGetProgramInfoLog)(GLuint_, GLi, GLi*, GLc*);
static void (*p_glUseProgram)(GLuint_);
static GLi (*p_glGetUniformLocation)(GLuint_, const GLc*);
static GLi (*p_glGetAttribLocation)(GLuint_, const GLc*);
static void (*p_glGenTextures)(GLi, GLuint_*);
static void (*p_glBindTexture)(GLe, GLuint_);
static void (*p_glTexParameteri)(GLe, GLe, GLi);
static void (*p_glTexImage2D)(GLe, GLi, GLi, GLi, GLi, GLi, GLe, GLe, const void*);
static void (*p_glTexSubImage2D)(GLe, GLi, GLi, GLi, GLi, GLi, GLe, GLe, const void*);
static void (*p_glActiveTexture)(GLe);
static void (*p_glUniform1i)(GLi, GLi);
static void (*p_glUniform1f)(GLi, GLf);
static void (*p_glUniform2f)(GLi, GLf, GLf);
static void (*p_glUniform4f)(GLi, GLf, GLf, GLf, GLf);
static void (*p_glUniformMatrix4fv)(GLi, GLi, GLb, const GLf*);
static void (*p_glEnableVertexAttribArray)(GLuint_);
static void (*p_glVertexAttribPointer)(GLuint_, GLi, GLe, GLb, GLi, const void*);
static void (*p_glDrawArrays)(GLe, GLi, GLi);
static void (*p_glDisableVertexAttribArray)(GLuint_);
static void (*p_glEnable)(GLe);
static void (*p_glDisable)(GLe);
static void (*p_glDepthFunc)(GLe);
static void (*p_glDepthMask)(GLb);
static GLe (*p_glGetError)(void);
static const GLb* (*p_glGetString)(GLe);
static void (*p_glGenBuffers)(GLi, GLuint_*);
static void (*p_glBindBuffer)(GLe, GLuint_);
static void (*p_glBufferData)(GLe, long, const void*, GLe);
static void (*p_glGenVertexArrays)(GLi, GLuint_*);
static void (*p_glBindVertexArray)(GLuint_);
static void (*p_glGetIntegerv)(GLe, GLi*);

#define GL_FLOAT_ 0x1406
#define GL_TRIANGLES_ 0x0004
#define GL_TEXTURE_2D_ 0x0DE1
#define GL_TEXTURE0_ 0x84C0
#define GL_RGBA_ 0x1908
#define GL_UNSIGNED_BYTE_ 0x1401
#define GL_LINEAR_ 0x2601
#define GL_CLAMP_TO_EDGE_ 0x812F
#define GL_TEXTURE_MIN_FILTER_ 0x2801
#define GL_TEXTURE_MAG_FILTER_ 0x2800
#define GL_TEXTURE_WRAP_S_ 0x2802
#define GL_TEXTURE_WRAP_T_ 0x2803
#define GL_DEPTH_TEST_ 0x0B71
#define GL_LEQUAL_ 0x0203
#define GL_BLEND_ 0x0BE2
#define GL_CULL_FACE_ 0x0B44
#define GL_SCISSOR_TEST_ 0x0C11
#define GL_VERTEX_SHADER_ 0x8B31
#define GL_FRAGMENT_SHADER_ 0x8B30
#define GL_COMPILE_STATUS_ 0x8B81
#define GL_LINK_STATUS_ 0x8B82
#define GL_VERSION_ 0x1F02
#define GL_ARRAY_BUFFER_ 0x8892
#define GL_DYNAMIC_DRAW_ 0x88E8
#define GL_VERTEX_ARRAY_BINDING_ 0x85B5

typedef void (*blend_sep_fn)(GLe, GLe, GLe, GLe);
static blend_sep_fn g_orig_blend_sep;
static void (*g_orig_blend_func)(GLe, GLe);
static GLe g_blend_seen[8][5];
static int g_blend_n;



static void blend_log(GLe sep, GLe a, GLe b, GLe c, GLe d) {
    for (int i = 0; i < g_blend_n; i++) {
        if (g_blend_seen[i][0] == sep && g_blend_seen[i][1] == a &&
            g_blend_seen[i][2] == b && g_blend_seen[i][3] == c &&
            g_blend_seen[i][4] == d) return;
    }
    if (g_blend_n < 8) {
        g_blend_seen[g_blend_n][0] = sep;
        g_blend_seen[g_blend_n][1] = a;
        g_blend_seen[g_blend_n][2] = b;
        g_blend_seen[g_blend_n][3] = c;
        g_blend_seen[g_blend_n][4] = d;
        g_blend_n++;
        LOGI("blend call sep=%u args=(0x%x,0x%x,0x%x,0x%x)", sep, a, b, c, d);
    }
}

/* The engine's UI/hand layer uses alpha "max(one, one)" semantics for
 * destination alpha so the projection layer stays opaque where opaque panel
 * content already exists. It sets color factors via glBlendFunc(SRC_ALPHA,
 * ONE_MINUS_SRC_ALPHA) though, which shrinks destination alpha under the
 * translucent hand and lets the lower home layer show through the panel.
 * Force alpha factors to (ONE, ONE): with ADD it clamps to 1 over opaque
 * destination, with MAX it yields max(srcA, dstA) - both keep dstA == 1. */
static void hook_gl_blend_func_separate(GLe srcRGB, GLe dstRGB, GLe srcA, GLe dstA) {
    blend_log(1, srcRGB, dstRGB, srcA, dstA);
    if (g_orig_blend_sep) g_orig_blend_sep(srcRGB, dstRGB, 0x1, 0x1);
}

static void hook_gl_blend_func(GLe src, GLe dst) {
    blend_log(0, src, dst, 0, 0);
    if (g_orig_blend_sep) g_orig_blend_sep(src, dst, 0x1, 0x1);
    else if (g_orig_blend_func) g_orig_blend_func(src, dst);
}

typedef void (*blend_eq_sep_fn)(GLe, GLe);
typedef void (*blend_eq_fn)(GLe);
static blend_eq_sep_fn g_orig_blend_eq_sep;
static blend_eq_fn g_orig_blend_eq;
static void (*g_orig_disable)(GLe);
static __thread int tls_in_scene_draw;

static void hook_gl_blend_equation_separate(GLe rgbEq, GLe alphaEq) {
    static int logged;
    if (!logged) { logged = 1; LOGI("blend eq sep rgb=0x%x alpha=0x%x", rgbEq, alphaEq); }
    if (g_orig_blend_eq_sep) g_orig_blend_eq_sep(rgbEq, 0x8006 /* GL_FUNC_ADD */);
}

static void hook_gl_blend_equation(GLe mode) {
    static int logged;
    if (!logged) { logged = 1; LOGI("blend eq mode=0x%x", mode); }
    if (g_orig_blend_eq) g_orig_blend_eq(mode == 0x8007 /* GL_MAX */ ? 0x8006 : mode);
}

/* Scene models (notably the translucent hand) are rendered by the RHI with
 * the default blend state disabled: the engine normally relies on the XR
 * compositor blending the whole projection layer over lower layers. Our panel
 * lives in that same projection layer, so the hand must be GL-blended over it
 * or it overwrites the panel pixels. Keep GL_BLEND enabled while Scene::draw
 * runs and preserve destination alpha with (ONE, ONE) alpha factors. */
static void hook_gl_disable(GLe cap) {
    if (cap == GL_BLEND_ && tls_in_scene_draw) return;
    if (g_orig_disable) g_orig_disable(cap);
}

static void (*p_glColorMask_fn)(GLb, GLb, GLb, GLb);
static GLb (*p_glIsEnabled)(GLe);
static void (*p_glBlendEquationSeparate)(GLe, GLe);

static void* get_gl(const char* n) {
    static void* glh;
    void* p = dlsym(RTLD_DEFAULT, n);
    if (!p) {
        if (!glh) glh = dlopen("libGLESv2.so", RTLD_NOW | RTLD_GLOBAL);
        if (glh) p = dlsym(glh, n);
    }
    return p;
}

static void resolve_gl(void) {
    if (p_glCreateShader) return;
    p_glCreateShader = get_gl("glCreateShader");
    p_glShaderSource = get_gl("glShaderSource");
    p_glCompileShader = get_gl("glCompileShader");
    p_glGetShaderiv = get_gl("glGetShaderiv");
    p_glGetShaderInfoLog = get_gl("glGetShaderInfoLog");
    p_glCreateProgram = get_gl("glCreateProgram");
    p_glAttachShader = get_gl("glAttachShader");
    p_glLinkProgram = get_gl("glLinkProgram");
    p_glGetProgramiv = get_gl("glGetProgramiv");
    p_glGetProgramInfoLog = get_gl("glGetProgramInfoLog");
    p_glUseProgram = get_gl("glUseProgram");
    p_glGetUniformLocation = get_gl("glGetUniformLocation");
    p_glGetAttribLocation = get_gl("glGetAttribLocation");
    p_glGenTextures = get_gl("glGenTextures");
    p_glBindTexture = get_gl("glBindTexture");
    p_glTexParameteri = get_gl("glTexParameteri");
    p_glTexImage2D = get_gl("glTexImage2D");
    p_glTexSubImage2D = get_gl("glTexSubImage2D");
    p_glActiveTexture = get_gl("glActiveTexture");
    p_glUniform1i = get_gl("glUniform1i");
    p_glUniform1f = get_gl("glUniform1f");
    p_glUniform2f = get_gl("glUniform2f");
    p_glUniform4f = get_gl("glUniform4f");
    p_glUniformMatrix4fv = get_gl("glUniformMatrix4fv");
    p_glEnableVertexAttribArray = get_gl("glEnableVertexAttribArray");
    p_glVertexAttribPointer = get_gl("glVertexAttribPointer");
    p_glDrawArrays = get_gl("glDrawArrays");
    p_glDisableVertexAttribArray = get_gl("glDisableVertexAttribArray");
    p_glEnable = get_gl("glEnable");
    p_glDisable = get_gl("glDisable");
    p_glDepthFunc = get_gl("glDepthFunc");
    p_glDepthMask = get_gl("glDepthMask");
    p_glGetError = get_gl("glGetError");
    p_glGetString = get_gl("glGetString");
    p_glGenBuffers = get_gl("glGenBuffers");
    p_glBindBuffer = get_gl("glBindBuffer");
    p_glBufferData = get_gl("glBufferData");
    p_glGenVertexArrays = get_gl("glGenVertexArrays");
    p_glBindVertexArray = get_gl("glBindVertexArray");
    p_glGetIntegerv = get_gl("glGetIntegerv");
    p_glColorMask_fn = get_gl("glColorMask");
    p_glIsEnabled = get_gl("glIsEnabled");
    p_glBlendEquationSeparate = get_gl("glBlendEquationSeparate");
}

static void mat4_mul(const float* A, const float* B, float* C) {
    /* column-major C = A * B */
    for (int c = 0; c < 4; c++) {
        for (int r = 0; r < 4; r++) {
            float sum = 0.0f;
            for (int k = 0; k < 4; k++) sum += A[k * 4 + r] * B[c * 4 + k];
            C[c * 4 + r] = sum;
        }
    }
}

/* Shared-memory panel frame files published by SystemExt's PanelCompositor. */
#define PT_FRAME_MAGIC 0x50544652u /* 'PTFR' */
#define PT_FRAME_HDR 64
typedef struct {
    int fd;
    int panel_id;
    uint8_t* map;
    size_t size;
    int w, h;
    uint32_t last_seq;
    GLuint_ tex;
    int fail_logged;
} gl_panel_frame;
static gl_panel_frame g_gpf[PT_MAX];

static GLuint_ g_panel_prog;
static GLint_ g_panel_mvp0, g_panel_mvp1, g_panel_tex;
static GLint_ g_panel_apos, g_panel_atex;
static GLuint_ g_panel_vao, g_panel_vbo;
static int g_gl_init_done;

/* Panel chrome (bars / adjust border / locked badge). */
static GLuint_ g_chrome_prog;
static GLint_ g_cr_mvp0, g_cr_mvp1, g_cr_bg, g_cr_fg, g_cr_size, g_cr_param;
static GLint_ g_cr_icon, g_cr_radius, g_cr_progress, g_cr_hover, g_cr_active;
static GLint_ g_cr_apos, g_cr_atex;
static GLuint_ g_chrome_vao, g_chrome_vbo;
static int g_chrome_init_done;

/* Geometry constants shared with SystemExt PanelTouch interaction code. */
#define PT_CH_GAP 0.012f
#define PT_CH_BAR_H 0.030f
#define PT_CH_BTN_W 0.032f
#define PT_CH_EDGE 0.004f
#define PT_CH_BTN_GAP 0.004f
#define PT_CH_BORDER 0.010f
#define PT_CH_BADGE_W 0.034f
#define PT_UI_FLAG_LOCKED 1
#define PT_UI_FLAG_ADJUST 2
#define PT_UI_FLAG_MOVING 4
#define PT_UI_FLAG_TRANSFORM 8

static GLuint_ compile_gl_shader(GLe type, const char* src) {
    GLuint_ sh = p_glCreateShader(type);
    p_glShaderSource(sh, 1, &src, NULL);
    p_glCompileShader(sh);
    GLi ok = 0;
    p_glGetShaderiv(sh, GL_COMPILE_STATUS_, &ok);
    if (!ok) {
        char log[512] = {0};
        p_glGetShaderInfoLog(sh, sizeof log - 1, NULL, log);
        LOGE("panel shader compile failed: %s", log);
        return 0;
    }
    return sh;
}

static int init_panel_program(void) {
    if (g_gl_init_done) return g_panel_prog != 0;
    g_gl_init_done = 1;
    resolve_gl();
    if (!p_glCreateShader || !p_glCreateProgram || !p_glDrawArrays) {
        LOGE("GLES function resolution failed");
        return 0;
    }
    const char* vs =
        "#version 300 es\n"
        "#extension GL_OVR_multiview2 : require\n"
        "layout(num_views = 2) in;\n"
        "in vec3 aPos; in vec2 aTex;\n"
        "uniform mat4 uMVP0; uniform mat4 uMVP1;\n"
        "out vec2 vTex;\n"
        "void main(){\n"
        "  gl_Position = (gl_ViewID_OVR == 0u ? uMVP0 : uMVP1) * vec4(aPos, 1.0);\n"
        "  vTex = aTex;\n"
        "}\n";
    const char* fs =
        "#version 300 es\n"
        "precision mediump float;\n"
        "uniform sampler2D uTex; in vec2 vTex; out vec4 outColor;\n"
        "void main(){ vec4 c = texture(uTex, vTex); outColor = vec4(c.rgb, 1.0); }\n";
    GLuint_ v = compile_gl_shader(GL_VERTEX_SHADER_, vs);
    GLuint_ f = compile_gl_shader(GL_FRAGMENT_SHADER_, fs);
    if (!v || !f) {
        if (p_glGetString) {
            LOGI("GL_VERSION=%s", p_glGetString(GL_VERSION_));
        }
        return 0;
    }
    GLuint_ p = p_glCreateProgram();
    p_glAttachShader(p, v);
    p_glAttachShader(p, f);
    p_glLinkProgram(p);
    GLi ok = 0;
    p_glGetProgramiv(p, GL_LINK_STATUS_, &ok);
    if (!ok) {
        char log[512] = {0};
        p_glGetProgramInfoLog(p, sizeof log - 1, NULL, log);
        LOGE("panel program link failed: %s", log);
        return 0;
    }
    g_panel_prog = p;
    g_panel_mvp0 = p_glGetUniformLocation(p, "uMVP0");
    g_panel_mvp1 = p_glGetUniformLocation(p, "uMVP1");
    g_panel_tex = p_glGetUniformLocation(p, "uTex");
    g_panel_apos = p_glGetAttribLocation(p, "aPos");
    g_panel_atex = p_glGetAttribLocation(p, "aTex");
    if (p_glGenVertexArrays && p_glGenBuffers && p_glBindVertexArray
            && p_glBindBuffer && p_glBufferData && p_glVertexAttribPointer
            && p_glEnableVertexAttribArray) {
        p_glGenVertexArrays(1, &g_panel_vao);
        p_glGenBuffers(1, &g_panel_vbo);
        p_glBindVertexArray(g_panel_vao);
        p_glBindBuffer(GL_ARRAY_BUFFER_, g_panel_vbo);
        p_glEnableVertexAttribArray((GLuint_)g_panel_apos);
        p_glVertexAttribPointer((GLuint_)g_panel_apos, 3, GL_FLOAT_, 0, 20, (const void*)0);
        p_glEnableVertexAttribArray((GLuint_)g_panel_atex);
        p_glVertexAttribPointer((GLuint_)g_panel_atex, 2, GL_FLOAT_, 0, 20, (const void*)12);
        p_glBindVertexArray(0);
        p_glBindBuffer(GL_ARRAY_BUFFER_, 0);
    }
    LOGI("panel GL program ready prog=%u aPos=%d aTex=%d vao=%u vbo=%u",
         p, g_panel_apos, g_panel_atex, g_panel_vao, g_panel_vbo);
    return 1;
}

static int init_chrome_program(void) {
    if (g_chrome_init_done) return g_chrome_prog != 0;
    g_chrome_init_done = 1;
    resolve_gl();
    if (!p_glCreateShader || !p_glCreateProgram || !p_glDrawArrays) return 0;
    const char* vs =
        "#version 300 es\n"
        "#extension GL_OVR_multiview2 : require\n"
        "layout(num_views = 2) in;\n"
        "in vec3 aPos; in vec2 aTex;\n"
        "uniform mat4 uMVP0; uniform mat4 uMVP1;\n"
        "out vec2 vUV;\n"
        "void main(){\n"
        "  gl_Position = (gl_ViewID_OVR == 0u ? uMVP0 : uMVP1) * vec4(aPos, 1.0);\n"
        "  vUV = aTex;\n"
        "}\n";
    const char* fs =
        "#version 300 es\n"
        "precision highp float;\n"
        "in vec2 vUV;\n"
        "out vec4 outColor;\n"
        "uniform vec4 uBg; uniform vec4 uFg;\n"
        "uniform vec2 uSize; uniform vec4 uParam;\n"
        "uniform int uIcon;\n"
        "uniform float uRadius; uniform float uProgress;\n"
        "uniform float uHover; uniform float uActive;\n"
        "float sdBox(vec2 p, vec2 b, float r){\n"
        "  vec2 q = abs(p) - b + r;\n"
        "  return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;\n"
        "}\n"
        "float sdSeg(vec2 p, vec2 a, vec2 b, float r){\n"
        "  vec2 pa = p - a, ba = b - a;\n"
        "  float h = clamp(dot(pa, ba) / max(dot(ba, ba), 1e-6), 0.0, 1.0);\n"
        "  return length(pa - ba * h) - r;\n"
        "}\n"
        "void main(){\n"
        "  float aspect = uSize.x / max(uSize.y, 1e-4);\n"
        "  vec2 p = (vUV * 2.0 - 1.0) * vec2(aspect, 1.0);\n"
        "  vec4 col = vec4(0.0);\n"
        "  if (uIcon == 6) {\n"
        "    float dO = sdBox(p, vec2(aspect, 1.0), uParam.z);\n"
        "    float dI = sdBox(p, uParam.xy, uParam.w);\n"
        "    float d = max(dO, -dI);\n"
        "    float a = 1.0 - smoothstep(-0.02, 0.03, d);\n"
        "    float g = (1.0 - smoothstep(0.0, 0.16, abs(d))) * 0.30;\n"
        "    col = vec4(uFg.rgb, clamp(a + g, 0.0, 1.0) * uFg.a);\n"
        "  } else {\n"
        "    float dBg = sdBox(p, vec2(aspect, 1.0) - vec2(0.012, 0.016), uRadius);\n"
        "    float aBg = (uBg.a <= 0.001) ? 0.0 : (1.0 - smoothstep(-0.02, 0.025, dBg));\n"
        "    vec4 bgc = uBg;\n"
        "    bgc.rgb *= (1.0 + 0.18 * uHover + 0.10 * uActive);\n"
        "    bgc.a = min(1.0, bgc.a * (1.0 + 0.25 * uHover + 0.15 * uActive));\n"
        "    float d = 1e5;\n"
        "    if (uIcon == 1) {\n"
        "      d = min(sdSeg(p, vec2(-0.36, 0.0), vec2(0.34, 0.0), 0.07),\n"
        "          min(sdSeg(p, vec2(-0.36, 0.0), vec2(-0.04, 0.30), 0.07),\n"
        "              sdSeg(p, vec2(-0.36, 0.0), vec2(-0.04, -0.30), 0.07)));\n"
        "    } else if (uIcon == 2) {\n"
        "      d = min(sdSeg(p, vec2(-0.30, -0.30), vec2(0.30, 0.30), 0.07),\n"
        "              sdSeg(p, vec2(-0.30, 0.30), vec2(0.30, -0.30), 0.07));\n"
        "    } else if (uIcon == 3) {\n"
        "      float body = sdBox(p - vec2(0.0, -0.15), vec2(0.32, 0.24), 0.06);\n"
        "      float sh = abs(length(p - vec2(0.0, 0.13)) - 0.23) - 0.06;\n"
        "      sh = max(sh, -(p.y - 0.02));\n"
        "      d = min(body, sh);\n"
        "    } else if (uIcon == 4) {\n"
        "      float s = 0.40, l = 0.23, r = 0.065;\n"
        "      d = 1e5;\n"
        "      d = min(d, sdSeg(p, vec2(-s, s), vec2(-s + l, s), r));\n"
        "      d = min(d, sdSeg(p, vec2(-s, s), vec2(-s, s - l), r));\n"
        "      d = min(d, sdSeg(p, vec2(s, s), vec2(s - l, s), r));\n"
        "      d = min(d, sdSeg(p, vec2(s, s), vec2(s, s - l), r));\n"
        "      d = min(d, sdSeg(p, vec2(-s, -s), vec2(-s + l, -s), r));\n"
        "      d = min(d, sdSeg(p, vec2(-s, -s), vec2(-s, -s + l), r));\n"
        "      d = min(d, sdSeg(p, vec2(s, -s), vec2(s - l, -s), r));\n"
        "      d = min(d, sdSeg(p, vec2(s, -s), vec2(s, -s + l), r));\n"
        "    } else if (uIcon == 5) {\n"
        "      d = min(sdSeg(p, vec2(-0.46, -0.34), vec2(0.46, -0.34), 0.075),\n"
        "          min(sdSeg(p, vec2(-0.46, 0.0), vec2(0.46, 0.0), 0.075),\n"
        "              sdSeg(p, vec2(-0.46, 0.34), vec2(0.46, 0.34), 0.075)));\n"
        "    } else if (uIcon == 7) {\n"
        "      float r = 0.065;\n"
        "      d = min(sdSeg(p, vec2(-0.42, 0.02), vec2(0.0, 0.40), r),\n"
        "              sdSeg(p, vec2(0.0, 0.40), vec2(0.42, 0.02), r));\n"
        "      d = min(d, sdSeg(p, vec2(-0.27, 0.0), vec2(-0.27, -0.36), r));\n"
        "      d = min(d, sdSeg(p, vec2(-0.27, -0.36), vec2(0.27, -0.36), r));\n"
        "      d = min(d, sdSeg(p, vec2(0.27, -0.36), vec2(0.27, 0.0), r));\n"
        "    }\n"
        "    float ia = (uIcon > 0) ? (1.0 - smoothstep(-0.015, 0.035, d)) : 0.0;\n"
        "    ia *= uFg.a;\n"
        "    col.rgb = mix(bgc.rgb, uFg.rgb, ia);\n"
        "    col.a = ia + bgc.a * (1.0 - ia);\n"
        "    if (uProgress > 0.001) {\n"
        "      float rad = min(aspect, 1.0) * 0.80;\n"
        "      float rd = abs(length(p) - rad) - 0.065;\n"
        "      float ang = atan(p.x, p.y);\n"
        "      if (ang < 0.0) ang += 6.2831853;\n"
        "      float arc = 1.0 - smoothstep(-0.03, 0.03, ang - uProgress * 6.2831853);\n"
        "      float pa = (1.0 - smoothstep(-0.02, 0.03, rd)) * arc;\n"
        "      vec3 pg = vec3(1.0, 0.82, 0.32);\n"
        "      col.rgb = mix(col.rgb, pg, pa);\n"
        "      col.a = max(col.a, pa);\n"
        "    }\n"
        "  }\n"
        "  if (col.a < 0.01) discard;\n"
        "  outColor = col;\n"
        "}\n";
    GLuint_ v = compile_gl_shader(GL_VERTEX_SHADER_, vs);
    GLuint_ f = compile_gl_shader(GL_FRAGMENT_SHADER_, fs);
    if (!v || !f) return 0;
    GLuint_ p = p_glCreateProgram();
    p_glAttachShader(p, v);
    p_glAttachShader(p, f);
    p_glLinkProgram(p);
    GLi ok = 0;
    p_glGetProgramiv(p, GL_LINK_STATUS_, &ok);
    if (!ok) {
        char log[512] = {0};
        p_glGetProgramInfoLog(p, sizeof log - 1, NULL, log);
        LOGE("chrome program link failed: %s", log);
        return 0;
    }
    g_chrome_prog = p;
    g_cr_mvp0 = p_glGetUniformLocation(p, "uMVP0");
    g_cr_mvp1 = p_glGetUniformLocation(p, "uMVP1");
    g_cr_bg = p_glGetUniformLocation(p, "uBg");
    g_cr_fg = p_glGetUniformLocation(p, "uFg");
    g_cr_size = p_glGetUniformLocation(p, "uSize");
    g_cr_param = p_glGetUniformLocation(p, "uParam");
    g_cr_icon = p_glGetUniformLocation(p, "uIcon");
    g_cr_radius = p_glGetUniformLocation(p, "uRadius");
    g_cr_progress = p_glGetUniformLocation(p, "uProgress");
    g_cr_hover = p_glGetUniformLocation(p, "uHover");
    g_cr_active = p_glGetUniformLocation(p, "uActive");
    g_cr_apos = p_glGetAttribLocation(p, "aPos");
    g_cr_atex = p_glGetAttribLocation(p, "aTex");
    if (p_glGenVertexArrays && p_glGenBuffers && p_glBindVertexArray
            && p_glBindBuffer && p_glBufferData && p_glVertexAttribPointer
            && p_glEnableVertexAttribArray) {
        p_glGenVertexArrays(1, &g_chrome_vao);
        p_glGenBuffers(1, &g_chrome_vbo);
        p_glBindVertexArray(g_chrome_vao);
        p_glBindBuffer(GL_ARRAY_BUFFER_, g_chrome_vbo);
        p_glEnableVertexAttribArray((GLuint_)g_cr_apos);
        p_glVertexAttribPointer((GLuint_)g_cr_apos, 3, GL_FLOAT_, 0, 20, (const void*)0);
        p_glEnableVertexAttribArray((GLuint_)g_cr_atex);
        p_glVertexAttribPointer((GLuint_)g_cr_atex, 2, GL_FLOAT_, 0, 20, (const void*)12);
        p_glBindVertexArray(0);
        p_glBindBuffer(GL_ARRAY_BUFFER_, 0);
    }
    LOGI("chrome GL program ready prog=%u aPos=%d aTex=%d vao=%u vbo=%u",
         p, g_cr_apos, g_cr_atex, g_chrome_vao, g_chrome_vbo);
    return 1;
}

/* Update one slot's GL texture from its shared frame file. Returns GL texture
 * id or 0 when no frame is available yet. */
static GLuint_ update_panel_texture(int s, int panel_id) {
    gl_panel_frame* gp = &g_gpf[s];
    if (gp->map && gp->panel_id != panel_id) {
        munmap(gp->map, gp->size);
        memset(gp, 0, sizeof *gp);
    }
    if (!gp->map) {
        char path[256];
        snprintf(path, sizeof path, "%s/pt_frame_%d.bin", kStateDir, panel_id);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            if (!gp->fail_logged) { gp->fail_logged = 1; LOGW("no frame file for panel %d", panel_id); }
            return 0;
        }
        struct stat stt;
        if (fstat(fd, &stt) != 0 || stt.st_size < PT_FRAME_HDR) { close(fd); return 0; }
        void* mp = mmap(NULL, (size_t)stt.st_size, PROT_READ, MAP_SHARED, fd, 0);
        close(fd);
        if (mp == MAP_FAILED) return 0;
        gp->map = (uint8_t*)mp;
        gp->panel_id = panel_id;
        gp->size = (size_t)stt.st_size;
        gp->w = gp->h = 0;
        gp->last_seq = 0;
        gp->tex = 0;
    }
    const volatile uint32_t* hdr = (const volatile uint32_t*)gp->map;
    if (hdr[0] != PT_FRAME_MAGIC || hdr[1] != 1) return 0;
    int w = (int)hdr[2], h = (int)hdr[3];
    if (w <= 0 || h <= 0 || w > 4096 || h > 4096) return 0;
    if ((size_t)PT_FRAME_HDR + (size_t)w * h * 4 > gp->size) return 0;
    uint32_t seq1 = hdr[4];
    if ((seq1 & 1u) != 0 || seq1 == gp->last_seq) return gp->tex;
    if (seq1 == 0) return gp->tex;
    const void* pixels = gp->map + PT_FRAME_HDR;
    if (gp->tex == 0) {
        p_glGenTextures(1, &gp->tex);
        p_glBindTexture(GL_TEXTURE_2D_, gp->tex);
        p_glTexParameteri(GL_TEXTURE_2D_, GL_TEXTURE_MIN_FILTER_, GL_LINEAR_);
        p_glTexParameteri(GL_TEXTURE_2D_, GL_TEXTURE_MAG_FILTER_, GL_LINEAR_);
        p_glTexParameteri(GL_TEXTURE_2D_, GL_TEXTURE_WRAP_S_, GL_CLAMP_TO_EDGE_);
        p_glTexParameteri(GL_TEXTURE_2D_, GL_TEXTURE_WRAP_T_, GL_CLAMP_TO_EDGE_);
    } else {
        p_glBindTexture(GL_TEXTURE_2D_, gp->tex);
    }
    __sync_synchronize();
    if (w != gp->w || h != gp->h) {
        p_glTexImage2D(GL_TEXTURE_2D_, 0, GL_RGBA_, w, h, 0, GL_RGBA_,
                       GL_UNSIGNED_BYTE_, pixels);
        gp->w = w;
        gp->h = h;
    } else {
        p_glTexSubImage2D(GL_TEXTURE_2D_, 0, 0, 0, w, h, GL_RGBA_,
                          GL_UNSIGNED_BYTE_, pixels);
    }
    __sync_synchronize();
    uint32_t seq2 = hdr[4];
    if (seq2 != seq1 || (seq2 & 1u) != 0) {
        /* torn frame; try again next draw */
        return gp->tex;
    }
    gp->last_seq = seq1;
    return gp->tex;
}

static void draw_panel_quad(int s, volatile pt_slot* sl) {
    GLuint_ tex = update_panel_texture(s, sl->id);
    if (!tex) return;
    float w = sl->w, h = sl->h;
    if (!(w > 0.0f) || !(h > 0.0f)) return;
    float pos[3] = {g_touch_pos[s][0], g_touch_pos[s][1], g_touch_pos[s][2]};
    float rx[3], ry[3];
    float ax[3] = {1, 0, 0}, ay[3] = {0, 1, 0};
    q_rotv(g_delta_q[s], ax, rx);
    q_rotv(g_delta_q[s], ay, ry);
    float hw = w * 0.5f, hh = h * 0.5f;
    float bl[3], br[3], tr[3], tl[3];
    for (int i = 0; i < 3; i++) {
        bl[i] = pos[i] - rx[i] * hw - ry[i] * hh;
        br[i] = pos[i] + rx[i] * hw - ry[i] * hh;
        tr[i] = pos[i] + rx[i] * hw + ry[i] * hh;
        tl[i] = pos[i] - rx[i] * hw + ry[i] * hh;
    }
    /* glReadPixels returns rows bottom-up -> texture v=0 is panel bottom */
    const float vdata[30] = {
        bl[0], bl[1], bl[2], 0.0f, 0.0f,
        br[0], br[1], br[2], 1.0f, 0.0f,
        tr[0], tr[1], tr[2], 1.0f, 1.0f,
        bl[0], bl[1], bl[2], 0.0f, 0.0f,
        tr[0], tr[1], tr[2], 1.0f, 1.0f,
        tl[0], tl[1], tl[2], 0.0f, 1.0f,
    };
    p_glActiveTexture(GL_TEXTURE0_);
    p_glBindTexture(GL_TEXTURE_2D_, tex);
    p_glBindBuffer(GL_ARRAY_BUFFER_, g_panel_vbo);
    p_glBufferData(GL_ARRAY_BUFFER_, (long)sizeof(vdata), vdata, GL_DYNAMIC_DRAW_);
    p_glDrawArrays(GL_TRIANGLES_, 0, 6);
}

/* ---------------------------------------------------------- panel chrome GL */

static void chrome_quad(const float* pos, const float* rx, const float* ry, const float* rz,
                        float cx, float cy, float cw, float ch, float lift,
                        int icon, float radius,
                        float bgr, float bgg, float bgb, float bga,
                        float fgr, float fgg, float fgb, float fga,
                        float progress, float hover, float active,
                        float p0, float p1, float p2, float p3) {
    float hw = cw * 0.5f, hh = ch * 0.5f;
    float lx[4] = {-hw, hw, hw, -hw};
    float ly[4] = {-hh, -hh, hh, hh};
    float uu[4] = {0.0f, 1.0f, 1.0f, 0.0f};
    float vv[4] = {0.0f, 0.0f, 1.0f, 1.0f};
    float corner[4][3];
    for (int c = 0; c < 4; c++) {
        float xx = cx + lx[c], yy = cy + ly[c];
        for (int i = 0; i < 3; i++)
            corner[c][i] = pos[i] + rx[i] * xx + ry[i] * yy + rz[i] * lift;
    }
    static const int order[6] = {0, 1, 2, 0, 2, 3};
    float vdata[30];
    for (int v = 0; v < 6; v++) {
        int c = order[v];
        vdata[v * 5 + 0] = corner[c][0];
        vdata[v * 5 + 1] = corner[c][1];
        vdata[v * 5 + 2] = corner[c][2];
        vdata[v * 5 + 3] = uu[c];
        vdata[v * 5 + 4] = vv[c];
    }
    p_glUniform4f(g_cr_bg, bgr, bgg, bgb, bga);
    p_glUniform4f(g_cr_fg, fgr, fgg, fgb, fga);
    p_glUniform2f(g_cr_size, cw, ch);
    p_glUniform4f(g_cr_param, p0, p1, p2, p3);
    p_glUniform1i(g_cr_icon, icon);
    p_glUniform1f(g_cr_radius, radius);
    p_glUniform1f(g_cr_progress, progress);
    p_glUniform1f(g_cr_hover, hover);
    p_glUniform1f(g_cr_active, active);
    p_glBindBuffer(GL_ARRAY_BUFFER_, g_chrome_vbo);
    p_glBufferData(GL_ARRAY_BUFFER_, (long)sizeof(vdata), vdata, GL_DYNAMIC_DRAW_);
    p_glDrawArrays(GL_TRIANGLES_, 0, 6);
}

/* Read UI visual state for one panel from pt_ui.bin (tolerant of absence). */
static void draw_chrome_for_panel(int s, volatile pt_slot* sl) {
    (void)s;
    float w = sl->w, h = sl->h;
    if (!(w > 0.01f) || !(h > 0.01f)) return;
    int flags = 0, hover = 0, press = 0;
    float progress = 0.0f;
    ui_read(sl->id, &flags, &hover, &press, &progress);
    int locked = (flags & PT_UI_FLAG_LOCKED) != 0;
    int adjust = (flags & PT_UI_FLAG_ADJUST) != 0;
    int dragging = (flags & PT_UI_FLAG_MOVING) != 0;
    int transforming = (flags & PT_UI_FLAG_TRANSFORM) != 0;

    float pos[3] = {g_touch_pos[s][0], g_touch_pos[s][1], g_touch_pos[s][2]};
    float rx[3], ry[3], rz[3];
    const float ax[3] = {1, 0, 0}, ay[3] = {0, 1, 0}, az[3] = {0, 0, 1};
    q_rotv(g_delta_q[s], ax, rx);
    q_rotv(g_delta_q[s], ay, ry);
    q_rotv(g_delta_q[s], az, rz);

    float hw = w * 0.5f, hh = h * 0.5f;
    float btnW = PT_CH_BTN_W, barH = PT_CH_BAR_H;
    float edge = PT_CH_EDGE, btnGap = PT_CH_BTN_GAP, gap = PT_CH_GAP;
    float lockCx = hw - edge - btnW * 0.5f;
    float closeCx = lockCx - (btnW + btnGap);
    float backCx = closeCx - (btnW + btnGap);
    float resetCx = backCx - (btnW + btnGap);
    float adjCx = resetCx - (btnW + btnGap);
    float topCy = hh + gap + barH * 0.5f;
    float botCy = -(hh + gap + barH * 0.5f);

    /* Colors */
    const float barR = 0.050f, barG = 0.066f, barB = 0.100f, barA = 0.88f;
    const float icoR = 0.80f, icoG = 0.88f, icoB = 0.98f, icoA = 0.96f;
    const float clsR = 1.00f, clsG = 0.58f, clsB = 0.54f, clsA = 0.98f;

    if (locked) {
        int hov = (hover == PT_UI_BTN_LOCK);
        int prs = (press == PT_UI_BTN_LOCK);
        float prog = prs ? progress : 0.0f;
        chrome_quad(pos, rx, ry, rz, lockCx, topCy, PT_CH_BADGE_W, barH, 0.0014f,
                    3, 0.36f,
                    0.17f, 0.13f, 0.08f, 0.92f,
                    1.00f, 0.78f, 0.35f, 1.00f,
                    prog, hov ? 1.0f : 0.0f, prs ? 1.0f : 0.0f,
                    0, 0, 0, 0);
        return;
    }

    if (adjust) {
        float bt = PT_CH_BORDER;
        float ow = w + 2.0f * bt, oh = h + 2.0f * bt;
        float ix = (w * 0.5f) / (h * 0.5f + bt);
        float iy = (h * 0.5f) / (h * 0.5f + bt);
        float pulse = transforming ? 1.0f : 0.0f;
        chrome_quad(pos, rx, ry, rz, 0.0f, 0.0f, ow, oh, 0.0006f,
                    6, 0.25f,
                    0, 0, 0, 0,
                    0.20f + 0.10f * pulse, 0.86f + 0.06f * pulse, 0.96f, 0.95f,
                    0.0f, 0, pulse,
                    ix, iy, 0.25f, 0.18f);
    }

    if (!adjust) {
        /* Top bar: adjust / reset / back / close / lock cluster on the right. */
        float topLeft = adjCx - btnW * 0.5f - edge;
        float topW = hw - topLeft;
        float topCx = (topLeft + hw) * 0.5f;
        chrome_quad(pos, rx, ry, rz, topCx, topCy, topW, barH, 0.0010f,
                    0, 0.36f, barR, barG, barB, barA, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0);

        struct { float cx; int btn; int icon; float fr, fg, fb, fa; } topBtns[5] = {
            {adjCx, PT_UI_BTN_ADJUST, 4, icoR, icoG, icoB, icoA},
            {resetCx, PT_UI_BTN_RESET, 7, icoR, icoG, icoB, icoA},
            {backCx, PT_UI_BTN_BACK, 1, icoR, icoG, icoB, icoA},
            {closeCx, PT_UI_BTN_CLOSE, 2, clsR, clsG, clsB, clsA},
            {lockCx, PT_UI_BTN_LOCK, 3, icoR, icoG, icoB, icoA},
        };
        for (int i = 0; i < 5; i++) {
            int btn = topBtns[i].btn;
            int hov = (hover == btn);
            int prs = (press == btn);
            float bga = (hov || prs) ? (prs ? 0.92f : 0.76f) : 0.0f;
            float bgr = (btn == PT_UI_BTN_CLOSE) ? 0.40f : 0.18f;
            float bgg = (btn == PT_UI_BTN_CLOSE) ? 0.15f : 0.27f;
            float bgb = (btn == PT_UI_BTN_CLOSE) ? 0.15f : 0.38f;
            float prog = prs ? progress : 0.0f;
            chrome_quad(pos, rx, ry, rz, topBtns[i].cx, topCy, btnW, barH, 0.0014f,
                        topBtns[i].icon, 0.30f,
                        bgr, bgg, bgb, bga,
                        topBtns[i].fr, topBtns[i].fg, topBtns[i].fb, topBtns[i].fa,
                        prog, hov ? 1.0f : 0.0f, prs ? 1.0f : 0.0f,
                        0, 0, 0, 0);
        }

        /* Bottom bar: full-width drag zone with a centered grip. */
        chrome_quad(pos, rx, ry, rz, 0.0f, botCy, w, barH, 0.0010f,
                    0, 0.36f, barR, barG, barB, barA, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0);

        float gripW = 0.022f;
        int gripHover = (hover == PT_UI_BTN_DRAG) || dragging;
        chrome_quad(pos, rx, ry, rz, 0.0f, botCy, gripW, gripW, 0.0014f,
                    5, 0.30f,
                    0, 0, 0, 0,
                    dragging ? 0.35f : icoR, dragging ? 0.90f : icoG, 1.0f,
                    gripHover ? 1.0f : 0.85f,
                    0, gripHover ? 1.0f : 0.0f, dragging ? 1.0f : 0.0f,
                    0, 0, 0, 0);
    } else {
        /* Adjust mode: bars hidden, only the highlighted adjust button stays
         * at its top-bar position; a 1 s long-press exits adjust mode. */
        int hov = (hover == PT_UI_BTN_ADJUST) || (press == PT_UI_BTN_ADJUST);
        int prs = (press == PT_UI_BTN_ADJUST);
        chrome_quad(pos, rx, ry, rz, adjCx, topCy, btnW, barH, 0.0014f,
                    4, 0.30f,
                    0.10f, 0.52f, 0.66f, 0.90f,
                    1.0f, 1.0f, 1.0f, 1.0f,
                    prs ? progress : 0.0f, (hov && !prs) ? 1.0f : 0.0f,
                    1.0f + (prs ? 0.3f : 0.0f),
                    0, 0, 0, 0);
    }
}

static void draw_chrome_gl(const float* mvp0, const float* mvp1) {
    if (!g_chrome_prog) return;
    volatile pt_state* st = g_state;
    if (!st || st->magic != PT_MAGIC) return;
    if (!g_ui) ensure_ui();
    p_glEnable(GL_BLEND_);
    if (p_glBlendEquationSeparate) p_glBlendEquationSeparate(0x8006, 0x8006);
    if (g_orig_blend_sep) g_orig_blend_sep(0x0302, 0x0303, 0x1, 0x0303);
    p_glEnable(GL_DEPTH_TEST_);
    p_glDepthFunc(GL_LEQUAL_);
    p_glDepthMask(1);
    p_glDisable(GL_CULL_FACE_);
    p_glDisable(GL_SCISSOR_TEST_);
    if (p_glColorMask_fn) p_glColorMask_fn(1, 1, 1, 1);
    p_glUseProgram(g_chrome_prog);
    p_glUniformMatrix4fv(g_cr_mvp0, 1, 0, mvp0);
    p_glUniformMatrix4fv(g_cr_mvp1, 1, 0, mvp1);
    if (g_chrome_vao) p_glBindVertexArray(g_chrome_vao);
    p_glBindBuffer(GL_ARRAY_BUFFER_, g_chrome_vbo);
    for (int s = 0; s < PT_MAX; s++) {
        if (!slot_is_active(s)) continue;
        volatile pt_slot* sl = &st->slot[s];
        if (sl->mode == 4) continue;
        if (!g_touch_ready[s] || g_touch_panel_id[s] != sl->id) continue;
        if (!layer_get(sl->id)) continue;
        draw_chrome_for_panel(s, sl);
    }
}

typedef struct {
    int blend, depth, cull, scissor;
    GLint_ depth_func, depth_mask, color_mask[4], prog, vao, active_tex, buf, tex0;
} gl_saved_t;

static void gl_save_state(gl_saved_t* s) {
    memset(s, 0, sizeof *s);
    if (!p_glGetIntegerv) return;
    s->blend = p_glIsEnabled ? p_glIsEnabled(GL_BLEND_) : 0;
    s->depth = p_glIsEnabled ? p_glIsEnabled(GL_DEPTH_TEST_) : 0;
    s->cull = p_glIsEnabled ? p_glIsEnabled(GL_CULL_FACE_) : 0;
    s->scissor = p_glIsEnabled ? p_glIsEnabled(GL_SCISSOR_TEST_) : 0;
    p_glGetIntegerv(0x0B74 /*GL_DEPTH_FUNC*/, &s->depth_func);
    p_glGetIntegerv(0x0B72 /*GL_DEPTH_WRITEMASK*/, &s->depth_mask);
    p_glGetIntegerv(0x0C23 /*GL_COLOR_WRITEMASK*/, s->color_mask);
    p_glGetIntegerv(0x8B8D /*GL_CURRENT_PROGRAM*/, &s->prog);
    p_glGetIntegerv(GL_VERTEX_ARRAY_BINDING_, &s->vao);
    p_glGetIntegerv(0x8894 /*GL_ARRAY_BUFFER_BINDING*/, &s->buf);
    p_glGetIntegerv(0x84E0 /*GL_ACTIVE_TEXTURE*/, &s->active_tex);
    if (p_glActiveTexture) {
        p_glActiveTexture(GL_TEXTURE0_);
        p_glGetIntegerv(0x8069 /*GL_TEXTURE_BINDING_2D*/, &s->tex0);
    }
}

static void gl_restore_state(const gl_saved_t* s) {
    if (!p_glGetIntegerv) return;
    if (p_glUseProgram) p_glUseProgram((GLuint_)s->prog);
    if (p_glBindVertexArray) p_glBindVertexArray((GLuint_)s->vao);
    if (p_glBindBuffer) p_glBindBuffer(GL_ARRAY_BUFFER_, (GLuint_)s->buf);
    if (p_glActiveTexture) {
        p_glActiveTexture(GL_TEXTURE0_);
        if (p_glBindTexture) p_glBindTexture(GL_TEXTURE_2D_, (GLuint_)s->tex0);
        p_glActiveTexture((GLe)s->active_tex);
    }
    if (p_glDepthFunc) p_glDepthFunc((GLe)s->depth_func);
    if (p_glDepthMask) p_glDepthMask((GLb)s->depth_mask);
    if (p_glColorMask_fn) {
        p_glColorMask_fn((GLb)(s->color_mask[0] != 0), (GLb)(s->color_mask[1] != 0),
                         (GLb)(s->color_mask[2] != 0), (GLb)(s->color_mask[3] != 0));
    }
    if (p_glEnable && p_glDisable) {
        if (s->blend) p_glEnable(GL_BLEND_); else p_glDisable(GL_BLEND_);
        if (s->depth) p_glEnable(GL_DEPTH_TEST_); else p_glDisable(GL_DEPTH_TEST_);
        if (s->cull) p_glEnable(GL_CULL_FACE_); else p_glDisable(GL_CULL_FACE_);
        if (s->scissor) p_glEnable(GL_SCISSOR_TEST_); else p_glDisable(GL_SCISSOR_TEST_);
    }
}

static void draw_panels_gl(void* scene) {
    volatile pt_state* st = g_state;
    if (!st || st->magic != PT_MAGIC) return;
    resolve_gl();
    gl_saved_t sv;
    gl_save_state(&sv);
    if (!g_gl_init_done) {
        if (!init_panel_program()) { gl_restore_state(&sv); return; }
    }
    if (!g_panel_prog) { gl_restore_state(&sv); return; }
    if (!g_chrome_init_done) init_chrome_program();
    void* cam = scene ? *(void**)scene : NULL;
    if (!cam || !g_cam_to_matrix) { gl_restore_state(&sv); return; }
    float view0[16], proj0[16], view1[16], proj1[16];
    g_cam_to_matrix(cam, view0, proj0, 0);
    g_cam_to_matrix(cam, view1, proj1, 1);
    float mvp0[16], mvp1[16];
    mat4_mul(proj0, view0, mvp0);
    mat4_mul(proj1, view1, mvp1);

    p_glEnable(GL_DEPTH_TEST_);
    p_glDepthFunc(GL_LEQUAL_);
    p_glDepthMask(1);
    p_glDisable(GL_BLEND_);
    p_glDisable(GL_CULL_FACE_);
    p_glDisable(GL_SCISSOR_TEST_);
    if (p_glColorMask_fn) p_glColorMask_fn(1, 1, 1, 1);
    p_glUseProgram(g_panel_prog);
    p_glUniformMatrix4fv(g_panel_mvp0, 1, 0, mvp0);
    p_glUniformMatrix4fv(g_panel_mvp1, 1, 0, mvp1);
    p_glUniform1i(g_panel_tex, 0);
    if (g_panel_vao) p_glBindVertexArray(g_panel_vao);
    for (int s = 0; s < PT_MAX; s++) {
        if (!slot_is_active(s)) {
            if (g_gpf[s].map) {
                munmap(g_gpf[s].map, g_gpf[s].size);
                memset(&g_gpf[s], 0, sizeof g_gpf[s]);
            }
            continue;
        }
        volatile pt_slot* sl = &st->slot[s];
        if (sl->mode == 4) continue;
        if (!g_touch_ready[s] || g_touch_panel_id[s] != sl->id) continue;
        void* layer = layer_get(sl->id);
        if (!layer) continue;
        draw_panel_quad(s, sl);
    }
    draw_chrome_gl(mvp0, mvp1);
    gl_restore_state(&sv);
    if (p_glGetError) { (void)p_glGetError(); }
}

static void hook_scene_draw(void* scene) {
    g_scene_draws++;
    draw_panels_gl(scene);
    /* Enable real alpha blending for the scene models (hand/controller/etc.)
     * over the panel we just rendered. RGB: standard src_alpha blend; alpha:
     * ONE + ONE so destination alpha stays 1 over opaque panel pixels. */
    p_glEnable(GL_BLEND_);
    if (p_glBlendEquationSeparate) p_glBlendEquationSeparate(0x8006, 0x8006);
    if (g_orig_blend_sep) g_orig_blend_sep(0x0302, 0x0303, 0x1, 0x1);
    tls_in_scene_draw = 1;
    if (g_orig_scene_draw) g_orig_scene_draw(scene);
    tls_in_scene_draw = 0;
}

/* 5.15.4 split Scene::draw into startDraw/drawLowLevelContent/highLevel/
 * drawModels/endDraw. drawModels clears depth first, then calls
 * renderBeforModel and draws the models, so panels must be injected in
 * renderBeforModel to keep the shared depth buffer intact. */
static void hook_render_before_model(void* scene) {
    g_scene_draws++;
    draw_panels_gl(scene);
    p_glEnable(GL_BLEND_);
    if (p_glBlendEquationSeparate) p_glBlendEquationSeparate(0x8006, 0x8006);
    if (g_orig_blend_sep) g_orig_blend_sep(0x0302, 0x0303, 0x1, 0x1);
    if (g_orig_render_before_model) g_orig_render_before_model(scene);
}

static void hook_draw_models(void* scene) {
    tls_in_scene_draw = 1;
    if (g_orig_draw_models) g_orig_draw_models(scene);
    tls_in_scene_draw = 0;
}
static void ensure_native_ime_layer(void) {
    if (layer_get(1) || !g_pm || !g_get_panel_by_id) return;
    void* p1 = g_get_panel_by_id(g_pm, 1);
    if ((uintptr_t)p1 < 0x10000 || ((uintptr_t)p1 & 7)) return;
    void* layer = *(void**)((char*)p1 + g_layout.panel_layer_off);
    if ((uintptr_t)layer > 0x10000 && !((uintptr_t)layer & 7)) {
        layer_put(1, layer);
        LOGI("captured system IME panel layer id=1 layer=%p", layer);
    }
}

static void hook_on_frame(void* engine) {
    g_frame_n++;
    if (engine) g_engine = engine;
    ensure_native_ime_layer();
    /* Apply first: the engine only renders on demand (one frame per wake /
     * content event when the headset is idle), and it decides what to submit
     * during onFrame. Applying afterwards leaves a culled panel unsubmitted
     * for that frame and the engine goes back to sleep. */
    apply_all();
    if (g_orig_on_frame) g_orig_on_frame(engine);
}

/* addPanel(Panel*) runs once per fully constructed panel, on the same thread
 * that built it, with a stable pointer. Reading Panel g_layout.panel_id_off
 * and panel_layer_off here is safe; walking PanelManager's std::vector from
 * another thread is not (binder threads mutate it concurrently). */
static void hook_add_panel(void* pm, void* panel) {
    if (pm) g_pm = pm;
    if (panel) {
        int id = *(int32_t*)((char*)panel + g_layout.panel_id_off);
        void* layer = *(void**)((char*)panel + g_layout.panel_layer_off);
        if (id > 0 && (uintptr_t)layer > 0x10000) {
            layer_put(id, layer);
            event_push(1, id, layer);
            LOGI("addPanel id=%d layer=%p", id, layer);
        }
    }
    if (g_orig_add_panel) g_orig_add_panel(pm, panel);
}

static void* hook_create_layer(void* self, int type, int subtype, unsigned id, void* xform) {
    void* layer = g_orig_create_layer ? g_orig_create_layer(self, type, subtype, id, xform) : NULL;
    /* type 0 is the projection layer created by XREngine::init(); only the quad
     * layer (type 1) belongs to a panel. */
    if (layer && type != 0) {
        tls_layer = layer;
        tls_fresh = 1;
    }
    return layer;
}

static void* hook_create_layer_v2(void* self, int type, int subtype, unsigned id, void* xform,
                                  int extra1, int extra2) {
    void* layer = g_orig_create_layer_v2
            ? g_orig_create_layer_v2(self, type, subtype, id, xform, extra1, extra2) : NULL;
    if (layer && type != 0) {
        tls_layer = layer;
        tls_fresh = 1;
    }
    return layer;
}

/* Fallback for panels whose addPanel() does not run: CreateLayer() for a panel
 * happens immediately before createPanelSurface(panelId) on the same thread
 * (verified in logcat: same tid, 1-50 ms apart), so pair the freshest layer with
 * the panel id. addPanel() stays authoritative: the fallback only fills a hole. */
static void* hook_create_surface(void* pm, int panel_id, int w, int h, float scale) {
    void* fresh = tls_fresh ? tls_layer : NULL;
    tls_fresh = 0;
    void* result = g_orig_create_surface(pm, panel_id, w, h, scale);
    if (fresh && panel_id > 0 && !layer_get(panel_id)) {
        layer_put(panel_id, fresh);
        event_push(2, panel_id, fresh);
        LOGI("pair panel=%d layer=%p (fallback)", panel_id, fresh);
    }
    return result;
}

static void hook_remove_panel(void* pm, int panel_id) {
    layer_drop(panel_id);
    event_push(3, panel_id, NULL);
    if (g_orig_remove_panel) g_orig_remove_panel(pm, panel_id);
}

static void hook_destroy_panel(void* pm, int panel_id) {
    layer_drop(panel_id);
    event_push(3, panel_id, NULL);
    if (g_orig_destroy_panel) g_orig_destroy_panel(pm, panel_id);
}

/* ------------------------------------------------------------- discovery */

static int find_cb(struct dl_phdr_info* info, size_t size, void* data) {
    (void)size;
    (void)data;
    if (!info->dlpi_name || !strstr(info->dlpi_name, "libxrshell")) return 0;
    g_lib_base = (void*)info->dlpi_addr;
    const ElfW(Sym)* sym;

    if (!g_layout.modern &&
        (find_sym(info, "_ZN5Scene10drawModelsEv") ||
         find_sym(info, "_ZN13LayerProvider11CreateLayerE11XrLayerType18XrLayerSubtypePicojP11XRTransformii"))) {
        g_layout.panel_id_off = 0x14;
        g_layout.panel_layer_off = 0x68;
        g_layout.quad_size_off = 0x2f8;
        g_layout.bone_arr_off = 0x7a0;
        g_layout.hand_type_off = 0xbc;
        g_layout.xform_size = 0x228;
        g_layout.xform_parent_off = 0x218;
        g_layout.modern = 1;
        LOGI("detected libxrshell 5.15.4 layout");
    }
    sym = find_sym(info, "_ZN11XRTransform15removeTransformEPS_");
    if (sym) g_remove_transform = (void (*)(void*, void*))(info->dlpi_addr + sym->st_value);

    /* Preferred: atomic 8-byte GOT replacement for every function that is
     * reached through libxrshell's PLT (all five are, verified with objdump).
     * Fallback to the 16-byte inline hook only if the relocation is absent. */
    if (!g_orig_create_layer_v2) {
        if (!got_hook(info, "_ZN13LayerProvider11CreateLayerE11XrLayerType18XrLayerSubtypePicojP11XRTransformii",
                      (void*)hook_create_layer_v2, (void**)&g_orig_create_layer_v2)) {
            sym = find_sym(info, "_ZN13LayerProvider11CreateLayerE11XrLayerType18XrLayerSubtypePicojP11XRTransformii");
            if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                                 (void*)hook_create_layer_v2, (void**)&g_orig_create_layer_v2);
        }
    }
    if (g_orig_create_layer_v2) { g_hooked |= 1; LOGI("hooked CreateLayer (v2)"); }
    if (!g_orig_create_layer) {
        if (!got_hook(info, "_ZN13LayerProvider11CreateLayerE11XrLayerType18XrLayerSubtypePicojP11XRTransform",
                      (void*)hook_create_layer, (void**)&g_orig_create_layer)) {
            sym = find_sym(info, "_ZN13LayerProvider11CreateLayerE11XrLayerType18XrLayerSubtypePicojP11XRTransform");
            if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                                 (void*)hook_create_layer, (void**)&g_orig_create_layer);
        }
    }
    if (g_orig_create_layer) { g_hooked |= 1; LOGI("hooked CreateLayer"); }

    if (!got_hook(info, "_ZN12PanelManager12destroyPanelEi",
                  (void*)hook_destroy_panel, (void**)&g_orig_destroy_panel)) {
        sym = find_sym(info, "_ZN12PanelManager12destroyPanelEi");
        if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                             (void*)hook_destroy_panel, (void**)&g_orig_destroy_panel);
    }
    if (g_orig_destroy_panel) { g_hooked |= 2; LOGI("hooked destroyPanel"); }

    if (!got_hook(info, "_ZN12PanelManager11removePanelEi",
                  (void*)hook_remove_panel, (void**)&g_orig_remove_panel)) {
        sym = find_sym(info, "_ZN12PanelManager11removePanelEi");
        if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                             (void*)hook_remove_panel, (void**)&g_orig_remove_panel);
    }
    if (g_orig_remove_panel) { g_hooked |= 0x40; LOGI("hooked removePanel"); }

    if (!got_hook(info, "_ZN12PanelManager8addPanelEP5Panel",
                  (void*)hook_add_panel, (void**)&g_orig_add_panel)) {
        sym = find_sym(info, "_ZN12PanelManager8addPanelEP5Panel");
        if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                             (void*)hook_add_panel, (void**)&g_orig_add_panel);
    }
    if (g_orig_add_panel) { g_hooked |= 8; LOGI("hooked addPanel"); }

    if (!got_hook(info, "_ZN12PanelManager18createPanelSurfaceEiiif",
                  (void*)hook_create_surface, (void**)&g_orig_create_surface)) {
        sym = find_sym(info, "_ZN12PanelManager18createPanelSurfaceEiiif");
        if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                             (void*)hook_create_surface, (void**)&g_orig_create_surface);
    }
    if (g_orig_create_surface) { g_hooked |= 0x20; LOGI("hooked createPanelSurface"); }

    if (!got_hook(info, "_ZN8XREngine7onFrameEv", (void*)hook_on_frame, (void**)&g_orig_on_frame)) {
        sym = find_sym(info, "_ZN8XREngine7onFrameEv");
        if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                             (void*)hook_on_frame, (void**)&g_orig_on_frame);
    }
    if (g_orig_on_frame) { g_hooked |= 0x80; LOGI("hooked onFrame"); }

    if (!g_orig_set_visible && !g_orig_set_visible3) {
        if (!got_hook(info, "_ZN12PanelManager15setPanelVisibleEib",
                      (void*)hook_set_panel_visible, (void**)&g_orig_set_visible)) {
            sym = find_sym(info, "_ZN12PanelManager15setPanelVisibleEib");
            if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                                 (void*)hook_set_panel_visible, (void**)&g_orig_set_visible);
        }
    }
    if (!g_orig_set_visible && !g_orig_set_visible3) {
        if (!got_hook(info, "_ZN12PanelManager15setPanelVisibleEibi",
                      (void*)hook_set_panel_visible3, (void**)&g_orig_set_visible3)) {
            sym = find_sym(info, "_ZN12PanelManager15setPanelVisibleEibi");
            if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                                 (void*)hook_set_panel_visible3, (void**)&g_orig_set_visible3);
        }
    }
    if (g_orig_set_visible || g_orig_set_visible3) { g_hooked |= 0x200; }

    if (!g_orig_scene_draw && !g_orig_draw_models) {
        if (!got_hook(info, "_ZN5Scene4drawEv",
                      (void*)hook_scene_draw, (void**)&g_orig_scene_draw)) {
            sym = find_sym(info, "_ZN5Scene4drawEv");
            if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                                 (void*)hook_scene_draw, (void**)&g_orig_scene_draw);
        }
        if (!g_orig_scene_draw) {
            if (!got_hook(info, "_ZN5Scene10drawModelsEv",
                          (void*)hook_draw_models, (void**)&g_orig_draw_models)) {
                sym = find_sym(info, "_ZN5Scene10drawModelsEv");
                if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                                     (void*)hook_draw_models, (void**)&g_orig_draw_models);
            }
            if (!g_orig_render_before_model) {
                if (!got_hook(info, "_ZN5Scene16renderBeforModelEv",
                              (void*)hook_render_before_model, (void**)&g_orig_render_before_model)) {
                    sym = find_sym(info, "_ZN5Scene16renderBeforModelEv");
                    if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                                         (void*)hook_render_before_model, (void**)&g_orig_render_before_model);
                }
            }
            if (g_orig_draw_models) LOGI("hooked Scene::drawModels");
            if (g_orig_render_before_model) LOGI("hooked Scene::renderBeforModel");
        }
    }
    if (g_orig_scene_draw || g_orig_draw_models || g_orig_render_before_model) g_hooked |= 0x800;
    sym = find_sym(info, "_ZNK7xevol3d4math7xCamera8toMatrixERN3glm3matILi4ELi4EfLNS2_9qualifierE0EEES6_NS1_8Eye_TypeE");
    if (sym) g_cam_to_matrix = (cam_to_matrix_fn)(info->dlpi_addr + sym->st_value);
    sym = find_sym(info, "_ZN9BaseLayer10setVisibleEb");
    if (sym) g_set_layer_visible = (layer_visible_fn)(info->dlpi_addr + sym->st_value);

    if (!g_orig_blend_sep) {
        blend_sep_fn real = (blend_sep_fn)dlsym(RTLD_DEFAULT, "glBlendFuncSeparate");
        if (!real) {
            void* gl = dlopen("libGLESv2.so", RTLD_NOW | RTLD_GLOBAL);
            if (gl) real = (blend_sep_fn)dlsym(gl, "glBlendFuncSeparate");
        }
        got_hook(info, "glBlendFuncSeparate", (void*)hook_gl_blend_func_separate,
                 (void**)&g_orig_blend_sep);
        if (real) g_orig_blend_sep = real;
        if (g_orig_blend_sep) { g_hooked |= 0x1000; LOGI("hooked glBlendFuncSeparate"); }
    }
    if (!g_orig_blend_func) {
        void (*real)(GLe, GLe) = (void (*)(GLe, GLe))dlsym(RTLD_DEFAULT, "glBlendFunc");
        if (!real) {
            void* gl = dlopen("libGLESv2.so", RTLD_NOW | RTLD_GLOBAL);
            if (gl) real = (void (*)(GLe, GLe))dlsym(gl, "glBlendFunc");
        }
        got_hook(info, "glBlendFunc", (void*)hook_gl_blend_func, (void**)&g_orig_blend_func);
        if (real) g_orig_blend_func = real;
        if (g_orig_blend_func) LOGI("hooked glBlendFunc");
    }
    if (!g_orig_blend_eq_sep) {
        void (*real)(GLe, GLe) = (void (*)(GLe, GLe))dlsym(RTLD_DEFAULT, "glBlendEquationSeparate");
        if (!real) {
            void* gl = dlopen("libGLESv2.so", RTLD_NOW | RTLD_GLOBAL);
            if (gl) real = (void (*)(GLe, GLe))dlsym(gl, "glBlendEquationSeparate");
        }
        got_hook(info, "glBlendEquationSeparate", (void*)hook_gl_blend_equation_separate,
                 (void**)&g_orig_blend_eq_sep);
        if (real) g_orig_blend_eq_sep = real;
        if (g_orig_blend_eq_sep) LOGI("hooked glBlendEquationSeparate");
    }
    if (!g_orig_blend_eq) {
        void (*real)(GLe) = (void (*)(GLe))dlsym(RTLD_DEFAULT, "glBlendEquation");
        if (!real) {
            void* gl = dlopen("libGLESv2.so", RTLD_NOW | RTLD_GLOBAL);
            if (gl) real = (void (*)(GLe))dlsym(gl, "glBlendEquation");
        }
        got_hook(info, "glBlendEquation", (void*)hook_gl_blend_equation, (void**)&g_orig_blend_eq);
        if (real) g_orig_blend_eq = real;
        if (g_orig_blend_eq) LOGI("hooked glBlendEquation");
    }
    if (!g_orig_disable) {
        void (*real)(GLe) = (void (*)(GLe))dlsym(RTLD_DEFAULT, "glDisable");
        if (!real) {
            void* gl = dlopen("libGLESv2.so", RTLD_NOW | RTLD_GLOBAL);
            if (gl) real = (void (*)(GLe))dlsym(gl, "glDisable");
        }
        got_hook(info, "glDisable", (void*)hook_gl_disable, (void**)&g_orig_disable);
        if (real) g_orig_disable = real;
        if (g_orig_disable) LOGI("hooked glDisable");
    }

    /* Virtual function: no GOT slot, use the atomic 4-byte branch. */
    sym = find_sym(info, "_ZN9QuadLayer16fillLayerContentEv");
    if (sym) {
        void* fn = (void*)(info->dlpi_addr + sym->st_value);
        int ok = branch_hook(fn, (void*)hook_fill_layer, (void**)&g_orig_fill_layer);
        if (!ok) {
            LOGW("branch_hook failed for fillLayerContent, trying inline");
            ok = inline_hook(fn, (void*)hook_fill_layer, (void**)&g_orig_fill_layer);
        }
        if (ok) { g_hooked |= 0x10; LOGI("hooked fillLayerContent"); }
    }

    sym = find_sym(info, "_ZN11XRTransform16setWorldPositionERKN3glm3vecILi3EfLNS0_9qualifierE0EEE");
    if (sym) g_set_world_pos = (set_position_fn)(info->dlpi_addr + sym->st_value);
    sym = find_sym(info, "_ZN11XRTransform19setWorldOrientationERKN3glm3quaIfLNS0_9qualifierE0EEE");
    if (sym) g_set_world_quat = (set_orientation_fn)(info->dlpi_addr + sym->st_value);
    sym = find_sym(info, "_ZN11XRTransform19getWorldOrientationEv");
    if (sym) g_get_world_quat = (pt_quat (*)(void*))(info->dlpi_addr + sym->st_value);
    sym = find_sym(info, "_ZN11XRTransformC1ERKS_");
    if (sym) g_xform_copy_ctor = (copy_ctor_fn)(info->dlpi_addr + sym->st_value);
    sym = find_sym(info, "_ZN8XREngine15getHeadPositionEv");
    if (sym) g_head_pos = (head_pos_fn)(info->dlpi_addr + sym->st_value);
    sym = find_sym(info, "_ZN8XREngine15getHeadRotationEv");
    if (sym) g_head_rot = (head_rot_fn)(info->dlpi_addr + sym->st_value);

    /* Hand tracking: pointer capture via getIsHighConfidence() PLT, bone reads
     * via getBoneWorldPose(). */
    sym = find_sym(info, "_ZNK15HandInputSource16getBoneWorldPoseEj");
    if (sym) g_get_bone_pose = (get_bone_pose_fn)(info->dlpi_addr + sym->st_value);
    sym = find_sym(info, "_ZN12PanelManager12getPanelByIdEi");
    if (sym) g_get_panel_by_id = (get_panel_by_id_fn)(info->dlpi_addr + sym->st_value);
    if (!g_orig_hand_update) {
        sym = find_sym(info, "_ZN4Hand6updateEPN7xevol3d5async16xClasicTimeClockEb");
        if (sym) {
            void* fn = (void*)(info->dlpi_addr + sym->st_value);
            int ok = branch_hook(fn, (void*)hook_hand_update, (void**)&g_orig_hand_update);
            if (!ok) ok = inline_hook(fn, (void*)hook_hand_update, (void**)&g_orig_hand_update);
            if (ok) { LOGI("hooked Hand::update"); }
            else LOGW("failed to hook Hand::update");
        }
    }

    if (!g_orig_high_conf) {
        if (!got_hook(info, "_ZN15HandInputSource19getIsHighConfidenceEv",
                      (void*)hook_get_high_conf, (void**)&g_orig_high_conf)) {
            sym = find_sym(info, "_ZN15HandInputSource19getIsHighConfidenceEv");
            if (sym) inline_hook((void*)(info->dlpi_addr + sym->st_value),
                                 (void*)hook_get_high_conf, (void**)&g_orig_high_conf);
        }
    }
    if (g_orig_high_conf) { g_hooked |= 0x100; }
    if (!g_orig_update_pose) {
        sym = find_sym(info, "_ZN15HandInputSource10updatePoseEl7XrPosef");
        if (sym) {
            void* fn = (void*)(info->dlpi_addr + sym->st_value);
            int ok = branch_hook(fn, (void*)hook_update_pose, (void**)&g_orig_update_pose);
            if (!ok)
                ok = inline_hook(fn, (void*)hook_update_pose, (void**)&g_orig_update_pose);
            if (ok) LOGI("hooked HandInputSource::updatePose");
        }
    }
    if (g_orig_update_pose) { g_hooked |= 0x400; }
    return 1;
}

static void write_debug(const char* why) {
    char buf[4096];
    int n = snprintf(buf, sizeof buf, "why=%s pid=%d hooked=0x%x fill=%u frame=%u vis=%u\n",
                     why, (int)getpid(), g_hooked, g_fill_n, g_frame_n, g_vis_calls);
    int shown = 0;
    n += snprintf(buf + n, sizeof buf - n, "layers:");
    for (int i = 0; i < PT_MAX_LAYERS && n < (int)sizeof buf - 64 && shown < 24; i++) {
        if (!g_layers[i].id) continue;
        n += snprintf(buf + n, sizeof buf - n, " %d(L%p)", g_layers[i].id, g_layers[i].layer);
        shown++;
    }
    n += snprintf(buf + n, sizeof buf - n, "\n");
    for (int i = 0; i < PT_MAX && n < (int)sizeof buf - 128; i++) {
        volatile pt_slot* sl = g_state ? &g_state->slot[i] : NULL;
        void* lyr = sl && sl->id > 0 ? layer_get(sl->id) : NULL;
        void* cur = lyr ? *(void**)((char*)lyr + 0x8) : NULL;
        float lw = lyr ? *(float*)((char*)lyr + g_layout.quad_size_off) : 0.0f;
        float lh = lyr ? *(float*)((char*)lyr + g_layout.quad_size_off + 4) : 0.0f;
        n += snprintf(buf + n, sizeof buf - n,
                      "slot%d en=%d id=%d layer=%p cur=%p own=%p applied=%d size=%.3fx%.3f\n", i,
                      sl ? sl->enable : -1, sl ? sl->id : -1, lyr, cur, g_own[i],
                      g_last_valid[i], lw, lh);
    }
    uint32_t w = g_event_w;
    uint32_t total = sizeof g_events / sizeof g_events[0];
    n += snprintf(buf + n, sizeof buf - n, "events:");
    for (int k = 0; k < 12 && n < (int)sizeof buf - 48; k++) {
        uint32_t idx = (w + total - 1 - k) % total;
        pt_event* e = &g_events[idx];
        if (!e->kind) continue;
        n += snprintf(buf + n, sizeof buf - n, " %u:%d/%p@%u",
                      e->kind, e->id, e->layer, e->ms);
    }
    n += snprintf(buf + n, sizeof buf - n, "\n");
    if (g_touch && n < (int)sizeof buf - 512) {
        volatile pt_touch_state* t = g_touch;
        uint32_t nowms = now_ms();
        n += snprintf(buf + n, sizeof buf - n,
                      "touch frame=%u hands=%d valid=%d,%d side=%d,%d hand_ms=%u/%u age=%u/%u\n",
                      t->frame, t->hand_count, t->hand_valid[0], t->hand_valid[1],
                      g_hand_side[0], g_hand_side[1],
                      g_hand_ms[0], g_hand_ms[1],
                      g_hand_ms[0] ? nowms - g_hand_ms[0] : 0,
                      g_hand_ms[1] ? nowms - g_hand_ms[1] : 0);
        if (g_get_bone_pose) {
            static float last_src[PT_TOUCH_HANDS][3];
            static float last_dst[PT_TOUCH_HANDS][3];
            static uint32_t last_ms[PT_TOUCH_HANDS];
            for (int h = 0; h < PT_TOUCH_HANDS && n < (int)sizeof buf - 200; h++) {
                void* src = __atomic_load_n(&g_hand_src[h], __ATOMIC_RELAXED);
                if (!src) continue;
                const pt_bone_pose* b = g_get_bone_pose(src, 10); /* index tip */
                const float* sp = (const float*)((const char*)src + 0x270 + 10 * 0x28);
                void* arr = *(void**)((const char*)src + g_layout.bone_arr_off);
                float sx = sp[4], sy = sp[5], sz = sp[6];
                if (sx * sx + sy * sy + sz * sz > 0.0025f) {
                    last_src[h][0] = sx; last_src[h][1] = sy; last_src[h][2] = sz;
                    last_dst[h][0] = b ? b->pos[0] : 0.f;
                    last_dst[h][1] = b ? b->pos[1] : 0.f;
                    last_dst[h][2] = b ? b->pos[2] : 0.f;
                    last_ms[h] = nowms;
                }
                n += snprintf(buf + n, sizeof buf - n,
                              "raw hand%d dst=(%.3f,%.3f,%.3f) src=(%.3f,%.3f,%.3f) arr=%p last_src=(%.3f,%.3f,%.3f) last_dst=(%.3f,%.3f,%.3f) age=%u\n",
                              h, b ? b->pos[0] : 0.f, b ? b->pos[1] : 0.f, b ? b->pos[2] : 0.f,
                              sx, sy, sz, arr,
                              last_src[h][0], last_src[h][1], last_src[h][2],
                              last_dst[h][0], last_dst[h][1], last_dst[h][2],
                              last_ms[h] ? nowms - last_ms[h] : 0);
            }
        }
        for (int i = 0; i < PT_TOUCH_TIPS && n < (int)sizeof buf - 160; i++) {
            n += snprintf(buf + n, sizeof buf - n,
                          "tip%d d=%d p=%d uv=(%.2f,%.2f) l=(%.3f,%.3f,%.3f) w=(%.3f,%.3f,%.3f)\n",
                          i, t->tip[i].down, t->tip[i].panel_id, t->tip[i].u, t->tip[i].v,
                          t->tip[i].lx, t->tip[i].ly, t->tip[i].lz,
                          t->world[i][0], t->world[i][1], t->world[i][2]);
        }
        if (n < (int)sizeof buf - 160) {
            for (int s = 0; s < PT_MAX; s++) {
                if (!g_touch_ready[s]) continue;
                n += snprintf(buf + n, sizeof buf - n,
                              "panel%d id=%d pos=(%.3f,%.3f,%.3f) dq=(%.3f,%.3f,%.3f,%.3f)\n",
                              s, g_touch_panel_id[s], g_touch_pos[s][0], g_touch_pos[s][1],
                              g_touch_pos[s][2], g_delta_q[s][0], g_delta_q[s][1],
                              g_delta_q[s][2], g_delta_q[s][3]);
            }
        }
    }
    int fd = open(kDebugPath, O_WRONLY | O_CREAT | O_TRUNC, 0666);
    if (fd < 0) return;
    ssize_t written = write(fd, buf, (size_t)n);
    (void)written;
    close(fd);
}

static void* worker(void* arg) {
    (void)arg;

    while (!boot_completed()) sleep(1);
    sleep(3);

    char boot_id[64] = {0};
    if (!read_boot_id(boot_id, sizeof boot_id)) snprintf(boot_id, sizeof boot_id, "unknown");
    if (guard_active(boot_id)) {
        LOGE("previous hook attempt on this boot did not survive; staying inert");
        return NULL;
    }
    guard_write(boot_id);

    ensure_state();
    ensure_touch();
    ensure_ui();

    for (int i = 0; i < 300 && (g_hooked & 0xfb) != 0xfb; i++) {
        dl_iterate_phdr(find_cb, NULL);
        if ((g_hooked & 0xfb) == 0xfb) break;
        usleep(100 * 1000);
    }
    LOGI("resolve mask=0x%x base=%p layer=%p frame=%p pos=%p quat=%p ctor=%p new=%p hand=%p bones=%p",
         g_hooked, g_lib_base, (void*)g_orig_add_panel, (void*)g_orig_fill_layer,
         (void*)g_set_world_pos, (void*)g_set_world_quat,
         (void*)g_xform_copy_ctor, (void*)g_operator_new,
         (void*)g_orig_high_conf, (void*)g_get_bone_pose);

    int stable = 0;
    uint32_t next_debug = 0;
    for (;;) {
        /* Hand touch must not depend on the engine frame loop: XRShell only
         * renders on demand, so it may be idle while the user is touching.
         * This poll only reads hand bones / the last applied panel transform
         * and writes the shared touch file; no engine state is mutated. */
        if (g_state && g_touch) update_touch();
        usleep(8 * 1000);

        uint32_t ms = now_ms();
        if ((uint32_t)(ms - next_debug) < 1000) continue;
        next_debug = ms;
        if (!g_state) ensure_state();
        if (!g_touch) ensure_touch();
        if (!g_ui) ensure_ui();
        if ((g_hooked & 0xfb) == 0xfb && stable < 20) {
            if (++stable >= 20) {
                guard_clear();
                LOGI("hooks stable, crash guard cleared");
            }
        }
        write_debug("tick");
    }
    return NULL;
}

__attribute__((constructor)) static void panelhook_ctor(void) {
    LOGI("payload loaded pid=%d", (int)getpid());
}

__attribute__((visibility("default"))) void panelhook_main(void) {
    static int started;
    if (started) return;
    started = 1;

    g_operator_new = (op_new_fn)dlsym(RTLD_DEFAULT, "_Znwm");
    if (!g_operator_new) g_operator_new = (op_new_fn)dlsym(RTLD_DEFAULT, "_Znwj");

    pthread_t th;
    if (pthread_create(&th, NULL, worker, NULL) != 0) {
        LOGE("pthread_create failed");
        return;
    }
    pthread_detach(th);
    LOGI("worker started");
}
