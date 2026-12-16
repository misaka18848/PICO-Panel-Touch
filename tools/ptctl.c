// ptctl - adb control surface for PICO Panel Touch.
//
// Talks to the payload inside com.picoxr.xrshell through the shared state file
// it mmaps. Run as root:
//
//   su -c 'ptctl list'
//   su -c 'ptctl set 12 0.2 0 -0.8 0 0 0 1 0.30 0.19'
//   su -c 'ptctl size 12 0.30 0.19'
//   su -c 'ptctl off 12'
//
// The state file lives in xrshell's data dir because that is the only shared
// path both uid 1000 (payload) and root (this tool) can open without touching
// SELinux policy.
#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define PT_MAGIC 0x50545054u
#define PT_VERSION 2u
#define PT_MAX 8

typedef struct {
    int32_t enable;
    int32_t id;
    uint32_t epoch;
    float pos[3];
    float quat[4];
    float w, h;
} pt_slot;

typedef struct {
    uint32_t magic;
    uint32_t version;
    uint32_t seq;
    uint32_t epoch;
    pt_slot slot[PT_MAX];
} pt_state;

_Static_assert(sizeof(pt_slot) == 48, "pt_slot ABI");
_Static_assert(sizeof(pt_state) == 400, "pt_state ABI");

static const char* kDefaultPath =
    "/data/user/0/com.picoxr.xrshell/files/pt_state.bin";

static int open_state(const char* path, pt_state** out) {
    int fd = open(path, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) {
        fprintf(stderr, "open %s: %s\n", path, strerror(errno));
        return -1;
    }
    if (ftruncate(fd, sizeof(pt_state)) != 0) {
        fprintf(stderr, "ftruncate: %s\n", strerror(errno));
        close(fd);
        return -1;
    }
    void* p = mmap(NULL, sizeof(pt_state), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        fprintf(stderr, "mmap: %s\n", strerror(errno));
        close(fd);
        return -1;
    }
    pt_state* st = (pt_state*)p;
    if (st->magic != PT_MAGIC || st->version != PT_VERSION) {
        memset(st, 0, sizeof(*st));
        st->magic = PT_MAGIC;
        st->version = PT_VERSION;
        for (int i = 0; i < PT_MAX; i++) st->slot[i].id = -1;
    }
    *out = st;
    return fd;
}

static int find_slot(pt_state* st, int id) {
    for (int i = 0; i < PT_MAX; i++)
        if (st->slot[i].id == id) return i;
    for (int i = 0; i < PT_MAX; i++)
        if (st->slot[i].id < 0) return i;
    return -1;
}

static void bump(pt_state* st) { st->seq++; }

int main(int argc, char** argv) {
    const char* path = getenv("PT_STATE");
    if (!path || !*path) path = kDefaultPath;

    if (argc < 2) {
        fprintf(stderr,
                "usage:\n"
                "  ptctl list\n"
                "  ptctl set <id> <x> <y> <z> <qx> <qy> <qz> <qw> [w h]\n"
                "  ptctl size <id> <w> <h>\n"
                "  ptctl off <id>|all\n"
                "state: %s\n", path);
        return 2;
    }

    pt_state* st = NULL;
    int fd = open_state(path, &st);
    if (fd < 0) return 1;

    const char* cmd = argv[1];
    int rc = 0;

    if (strcmp(cmd, "list") == 0) {
        printf("magic=0x%08x version=%u seq=%u epoch=%u\n", st->magic, st->version, st->seq, st->epoch);
        for (int i = 0; i < PT_MAX; i++) {
            pt_slot* s = &st->slot[i];
            if (s->id < 0 && !s->enable) continue;
            printf("slot%d id=%d en=%d epoch=%u pos=(%.3f %.3f %.3f) q=(%.3f %.3f %.3f %.3f) size=(%.3f %.3f)\n",
                   i, s->id, s->enable, s->epoch, s->pos[0], s->pos[1], s->pos[2],
                   s->quat[0], s->quat[1], s->quat[2], s->quat[3], s->w, s->h);
        }
    } else if (strcmp(cmd, "set") == 0 && argc >= 10) {
        int id = atoi(argv[2]);
        int slot = find_slot(st, id);
        if (slot < 0) { fprintf(stderr, "no free slot\n"); rc = 1; }
        else {
            pt_slot* s = &st->slot[slot];
            s->id = id;
            s->epoch = st->epoch;
            for (int i = 0; i < 3; i++) s->pos[i] = strtof(argv[3 + i], NULL);
            for (int i = 0; i < 4; i++) s->quat[i] = strtof(argv[6 + i], NULL);
            if (argc >= 12) {
                s->w = strtof(argv[10], NULL);
                s->h = strtof(argv[11], NULL);
            } else if (s->w <= 0.0f || s->h <= 0.0f) {
                s->w = s->h = 0.0f; /* keep engine size */
            }
            s->enable = 1;
            bump(st);
            printf("slot%d id=%d enabled\n", slot, id);
        }
    } else if (strcmp(cmd, "size") == 0 && argc >= 5) {
        int id = atoi(argv[2]);
        int slot = find_slot(st, id);
        if (slot < 0) { fprintf(stderr, "unknown id %d\n", id); rc = 1; }
        else {
            st->slot[slot].id = id;
            st->slot[slot].epoch = st->epoch;
            st->slot[slot].w = strtof(argv[3], NULL);
            st->slot[slot].h = strtof(argv[4], NULL);
            bump(st);
            printf("slot%d id=%d size=%.3fx%.3f\n", slot, id,
                   st->slot[slot].w, st->slot[slot].h);
        }
    } else if (strcmp(cmd, "off") == 0 && argc >= 3) {
        if (strcmp(argv[2], "all") == 0) {
            for (int i = 0; i < PT_MAX; i++) st->slot[i].enable = 0;
            printf("all disabled\n");
        } else {
            int id = atoi(argv[2]);
            for (int i = 0; i < PT_MAX; i++) {
                if (st->slot[i].id == id) {
                    st->slot[i].enable = 0;
                    printf("slot%d id=%d disabled\n", i, id);
                }
            }
        }
        bump(st);
    } else {
        fprintf(stderr, "bad arguments\n");
        rc = 2;
    }

    msync((void*)st, sizeof(pt_state), MS_SYNC);
    munmap((void*)st, sizeof(pt_state));
    close(fd);
    return rc;
}
