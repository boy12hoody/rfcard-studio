/*
 * helper_test.c: the helper's commands against a made-up modem behind the QRTR socket calls. Build and run (in helper/):
 *   cc -Wall -I test/host -DNO_LIBDIAG -o /tmp/helper_test test/helper_test.c && /tmp/helper_test
 */
#include <assert.h>
#include <stdarg.h>
#include <poll.h>
#include <stdint.h>
#include <sys/socket.h>
#include <linux/qrtr.h>         /* test/host's */
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif

static int fake_socket(int family, int type, int protocol);
static int fake_getsockname(int fd, struct sockaddr *at, socklen_t *size);
static ssize_t fake_sendto(int fd, const void *bytes, size_t n, int flags, const struct sockaddr *to, socklen_t size);
static ssize_t fake_recvfrom(int fd, void *into, size_t room, int flags, struct sockaddr *from, socklen_t *size);
static int fake_poll(struct pollfd *waits, nfds_t count, int ms);
static int fake_close(int fd);
#define qrtr_socket fake_socket
#define qrtr_getsockname fake_getsockname
#define qrtr_sendto fake_sendto
#define qrtr_recvfrom fake_recvfrom
#define qrtr_poll fake_poll
#define qrtr_close fake_close
#define main helper_main
#include "../rfcard-helper.c"
#undef main

/* ── The modem: a few files, and quirks a scene can switch on ─────────────────────────────────────────────── */

struct file { char path[80]; int size, there; unsigned char data[70000]; };
#define FILES 10
static struct file files[FILES];
static int opened = -1, subsystem = 0x13, prefix, silent, read_fails_at = -1, writes, crashed, mode_set;

static struct file *find(const char *path) {
    for (int i = 0; i < FILES; i++) if (files[i].there && !strcmp(files[i].path, path)) return &files[i];
    return NULL;
}
static struct file *make(const char *path, int size) {
    struct file *f = find(path);
    for (int i = 0; !f && i < FILES; i++) if (!files[i].there) f = &files[i];
    assert(f && size <= (int)sizeof f->data);
    snprintf(f->path, sizeof f->path, "%s", path);
    f->there = 1;
    f->size = size;
    for (int i = 0; i < size; i++) f->data[i] = (unsigned char)(i * 7 + size);
    return f;
}
static void put32(unsigned char *p, int32_t v) { memcpy(p, &v, 4); }
static int32_t get32(const unsigned char *p) { int32_t v; memcpy(&v, p, 4); return v; }

static int modem(const unsigned char *q, int n, unsigned char *a) {
    if (q[0] == 0x29) { mode_set = q[1]; memcpy(a, q, 3); return 3; }
    if (q[0] == 0x4B && q[1] == 0x25) { crashed = 1; memcpy(a, q, 4); return 4; }
    if (q[0] == 0x4B && q[1] == 0x55) { memcpy(a, q, 4); return 4; }
    if (q[0] != 0x4B || q[1] != subsystem) { a[0] = 0x13; memcpy(a + 1, q, (size_t)n); return n + 1; }
    memset(a, 0, 64);
    memcpy(a, q, 4);
    struct file *f;
    switch (q[2]) {
    case EFS_STAT:
        f = find((const char *)q + 4);
        put32(a + 4, f ? 0 : 2);
        put32(a + 12, f ? f->size : 0);
        return 32;
    case EFS_OPEN:
        f = find((const char *)q + 12);
        if (!f && (get32(q + 4) & 0x40)) f = make((const char *)q + 12, 0);
        if (f && (get32(q + 4) & 0x200)) f->size = 0;
        opened = f ? (int)(f - files) : -1;
        put32(a + 4, f ? 3 : -1);
        put32(a + 8, f ? 0 : 2);
        return 12;
    case EFS_READ: {
        int want = get32(q + 8), at = get32(q + 12);
        f = &files[opened];
        if (read_fails_at >= 0 && at >= read_fails_at) { put32(a + 16, 5); return 20; }
        int give = at >= f->size ? 0 : f->size - at < want ? f->size - at : want;
        put32(a + 12, give);
        memcpy(a + 20, f->data + at, (size_t)give);
        return 20 + give;
    }
    case EFS_WRITE: {
        int at = get32(q + 8), size = n - 12;
        f = &files[opened];
        assert(size <= EFS_CHUNK);
        memcpy(f->data + at, q + 12, (size_t)size);
        if (at + size > f->size) f->size = at + size;
        put32(a + 12, size);
        writes++;
        return 20;
    }
    case EFS_CLOSE: opened = -1; return 8;
    case EFS_UNLINK:
        f = find((const char *)q + 4);
        if (f) f->there = 0;
        put32(a + 4, f ? 0 : 2);
        return 8;
    case EFS_SYNC: put32(a + 6, 77); put32(a + 10, 0); return 14;
    case EFS_SYNC_STATUS: a[6] = get32(q + 6) == 77; return 11;
    }
    assert(!"unknown command");
    return 0;
}

/* ── QRTR: the phone is node 1; the name service lists a DSP's server before the modem's ────────────────────── */

static struct { struct sockaddr_qrtr from; int n; unsigned char b[9000]; } queue[8];
static int queued;

static int fake_socket(int family, int type, int protocol) { (void)family; (void)type; (void)protocol; queued = 0; return 1000; }
static int fake_close(int fd) { (void)fd; queued = 0; return 0; }
static int fake_getsockname(int fd, struct sockaddr *at, socklen_t *size) {
    (void)fd; (void)size;
    struct sockaddr_qrtr me = { .sq_family = AF_QIPCRTR, .sq_node = 1, .sq_port = 5 };
    memcpy(at, &me, sizeof me);
    return 0;
}
static void arrives(int node, int port, const void *b, int n) {
    queue[queued].from = (struct sockaddr_qrtr){ .sq_family = AF_QIPCRTR, .sq_node = (unsigned)node, .sq_port = (unsigned)port };
    queue[queued].n = n;
    memcpy(queue[queued++].b, b, (size_t)n);
}
static ssize_t fake_sendto(int fd, const void *bytes, size_t n, int flags, const struct sockaddr *to, socklen_t size) {
    (void)fd; (void)flags; (void)size;
    const struct sockaddr_qrtr *at = (const struct sockaddr_qrtr *)to;
    if (at->sq_port == QRTR_PORT_CTRL) {
        static const unsigned listed[3][3] = { { 65, 5, 9 }, { 1, 0, 20 }, { 0, 0, 0 } };
        for (int i = 0; i < 3; i++) {
            struct qrtr_ctrl_pkt told;
            memset(&told, 0, sizeof told);
            told.cmd = QRTR_TYPE_NEW_SERVER;
            told.server.service = i < 2 ? QRTR_DIAG : 0;
            told.server.instance = listed[i][0];
            told.server.node = listed[i][1];
            told.server.port = listed[i][2];
            arrives(1, (int)QRTR_PORT_CTRL, &told, sizeof told);
        }
        return (ssize_t)n;
    }
    assert(at->sq_node == 0 && at->sq_port == 20);
    if (silent) { silent--; return (ssize_t)n; }
    unsigned char packet[8200], framed[8300];
    int length = modem(bytes, (int)n, packet), k = 0;
    if (prefix) { framed[k++] = 7; framed[k++] = 0; framed[k++] = (unsigned char)(length + 5); framed[k++] = (unsigned char)((length + 5) >> 8); }
    framed[k++] = 0x7E; framed[k++] = 1; framed[k++] = (unsigned char)length; framed[k++] = (unsigned char)(length >> 8);
    memcpy(framed + k, packet, (size_t)length);
    k += length;
    framed[k++] = 0x7E;
    arrives(5, 9, framed, k);       /* another server's datagram is not the answer */
    arrives(0, 20, framed, k);
    return (ssize_t)n;
}
static int fake_poll(struct pollfd *waits, nfds_t count, int ms) {
    (void)waits; (void)count;
    if (!queued && ms > 0) usleep((useconds_t)ms * 1000);
    return queued > 0;
}
static ssize_t fake_recvfrom(int fd, void *into, size_t room, int flags, struct sockaddr *from, socklen_t *size) {
    (void)fd; (void)flags; (void)size;
    assert(queued);
    int n = queue[0].n < (int)room ? queue[0].n : (int)room;
    memcpy(into, queue[0].b, (size_t)n);
    memcpy(from, &queue[0].from, sizeof queue[0].from);
    memmove(queue, queue + 1, sizeof queue[0] * (size_t)--queued);
    return n;
}

/* ── The scenes ────────────────────────────────────────────────────────────────────────────────────────────── */

static char *said;
static size_t said_n;

static const char *ask(const char *format, ...) {
    static char line[300000];
    va_list ap;
    va_start(ap, format);
    vsnprintf(line, sizeof line, format, ap);
    va_end(ap);
    free(said);
    said = NULL;
    out = open_memstream(&said, &said_n);
    serve(line);
    fclose(out);
    assert(said_n && said[said_n - 1] == '\n' && strchr(said, '\n') == said + said_n - 1);      /* one line each */
    said[said_n - 1] = 0;
    return said;
}
#define SAYS(expected, ...) do { const char *s = ask(__VA_ARGS__); if (strcmp(s, expected)) { fprintf(stderr, "line %d: %.200s\n", __LINE__, s); return 1; } } while (0)

static void hex_of(const unsigned char *b, int n, char *into) { for (int i = 0; i < n; i++) snprintf(into + 2 * i, 3, "%02x", b[i]); into[2 * n] = 0; }

int main(void) {
    static char hex[150000];
    assert(qrtr_find());
    SAYS("ok 4 qrtr", "hello");

    /* Reading: whole files, with either framing; a missing one is "none". */
    for (prefix = 0; prefix < 2; prefix++) {
        struct file *f = make("/rfc/0542_0_res.dat", 29331);
        SAYS("ok 29331", "stat /rfc/0542_0_res.dat");
        const char *got = ask("read /rfc/0542_0_res.dat");
        hex_of(f->data, f->size, hex);
        assert(!strncmp(got, "ok ", 3) && !strcmp(got + 3, hex));
        SAYS("none", "read /rfc/0999_0_res.dat");
        SAYS("none", "stat /rfc/0999_0_res.dat");
    }
    /* A read that breaks off part way must not pass for the file. */
    read_fails_at = 1024;
    SAYS("err 5 read", "read /rfc/0542_0_res.dat");
    read_fails_at = -1;

    /* Writing in two pieces over an older, longer file. */
    unsigned char data[20000];
    for (int i = 0; i < 20000; i++) data[i] = (unsigned char)(i * 13);
    hex_of(data, 16384, hex);
    SAYS("ok", "write /rfc/0542_0_res.dat 0 %s", hex);
    hex_of(data + 16384, 20000 - 16384, hex);
    SAYS("ok", "write /rfc/0542_0_res.dat 16384 %s", hex);
    struct file *f = find("/rfc/0542_0_res.dat");
    assert(f && f->size == 20000 && !memcmp(f->data, data, 20000));
    SAYS("ok 77", "commit");
    SAYS("ok yes", "synced 77");
    SAYS("ok no", "synced 78");
    SAYS("ok", "delete /rfc/0542_0_res.dat");
    SAYS("ok", "delete /rfc/0542_0_res.dat");
    assert(!find("/rfc/0542_0_res.dat"));

    /* Nothing outside the RF card pair is written or deleted, nothing outside /rfc/ read. */
    make("/nv/item_files/x", 4);
    make("/rfc/rffe_scan/rffe_scan.dat", 100);
    writes = 0;
    static const char *const OUT[] = {
        "/nv/item_files/x", "/rfc/rffe_scan/rffe_scan.dat", "/rfc/0542_0_res.dat.x", "/rfc/054_0_res.dat", "/rfc/05420_res.dat",
        "/rfc/../nv/item_files/x", "/rfc/0542_0_res.da", "", "/",
    };
    for (size_t i = 0; i < sizeof OUT / sizeof OUT[0]; i++) {
        SAYS("err 13 not an RF card file", "write %s 0 00", OUT[i]);
        SAYS("err 13 not an RF card file", "delete %s", OUT[i]);
    }
    assert(!writes && find("/nv/item_files/x") && find("/rfc/rffe_scan/rffe_scan.dat"));
    SAYS("err 13 read", "read /nv/item_files/x");
    SAYS("err 13 read", "read /rfc/../nv/item_files/x");
    /* The RF calibration files are readable, nothing else of rfnv, and none of them writable. */
    make("/nv/item_files/rfnv/00029620", 12074);
    make("/nv/item_files/rfnv/rfnv.bl", 8);
    SAYS("ok 12074", "stat /nv/item_files/rfnv/00029620");
    SAYS("none", "read /nv/item_files/rfnv/00029621");
    static const char *const RFNV_OUT[] = {
        "/nv/item_files/rfnv/rfnv.bl", "/nv/item_files/rfnv/0002962", "/nv/item_files/rfnv/000296200",
        "/nv/item_files/rfnv/00029a20", "/nv/item_files/rfnv/10029620", "/nv/item_files/rfnv/", "/nv/item_files/rfnv/000/../x",
    };
    for (size_t i = 0; i < sizeof RFNV_OUT / sizeof RFNV_OUT[0]; i++) SAYS("err 13 read", "read %s", RFNV_OUT[i]);
    writes = 0;
    SAYS("err 13 not an RF card file", "write /nv/item_files/rfnv/00029620 0 00");
    SAYS("err 13 not an RF card file", "delete /nv/item_files/rfnv/00029620");
    assert(!writes && find("/nv/item_files/rfnv/00029620"));
    /* So are the LTE band limits, that one item only. */
    make("/nv/item_files/modem/lte/ML1/update_band_range", 40);
    SAYS("ok 40", "stat /nv/item_files/modem/lte/ML1/update_band_range");
    SAYS("err 13 read", "read /nv/item_files/modem/lte/ML1/update_band_range_Subscription01");
    SAYS("err 13 read", "read /nv/item_files/modem/lte/ML1/x");
    writes = 0;
    SAYS("err 13 not an RF card file", "write /nv/item_files/modem/lte/ML1/update_band_range 0 00");
    SAYS("err 13 not an RF card file", "delete /nv/item_files/modem/lte/ML1/update_band_range");
    assert(!writes && find("/nv/item_files/modem/lte/ML1/update_band_range"));
    /* The channel blacklists, one per SIM slot, take a short list of channels, whole, and nothing else. */
#define BLACKLIST "/nv/item_files/modem/lte/rrc/efs/blacklist_freq_list"
    SAYS("none", "read " BLACKLIST);
    SAYS("ok", "write " BLACKLIST " 0 58250000");
    SAYS("ok 58250000", "read " BLACKLIST);
    SAYS("ok", "write " BLACKLIST "_Subscription01 0 5825000018240000");
    SAYS("ok 5825000018240000", "read " BLACKLIST "_Subscription01");
    SAYS("ok 58250000", "read " BLACKLIST);
    writes = 0;
    SAYS("err 22 not a list of channels", "write " BLACKLIST " 4 58250000");
    SAYS("err 22 not a list of channels", "write " BLACKLIST " 0 582500");
    SAYS("err 22 not a list of channels", "write " BLACKLIST " 0 00000400");
    memset(hex, '0', 8 * 17);
    hex[8 * 17] = 0;
    SAYS("err 22 not a list of channels", "write " BLACKLIST " 0 %s", hex);
    SAYS("err 22 bad write", "write " BLACKLIST " 0");
    SAYS("err 13 not an RF card file", "write " BLACKLIST "_Subscription02 0 58250000");
    SAYS("err 13 not an RF card file", "write " BLACKLIST "x 0 58250000");
    SAYS("err 13 not an RF card file", "delete " BLACKLIST "x");
    SAYS("err 13 read", "read /nv/item_files/modem/lte/rrc/efs/band_scan_range");
    assert(!writes);
    SAYS("ok 58250000", "read " BLACKLIST);
    SAYS("ok", "delete " BLACKLIST);
    SAYS("none", "stat " BLACKLIST);
    SAYS("ok 8", "stat " BLACKLIST "_Subscription01");
    SAYS("err 22 bad write", "write /rfc/0542_0_res.dat 0 0g");
    SAYS("err 22 bad write", "write /rfc/0542_0_res.dat 0 000");
    SAYS("err 22 bad write", "write /rfc/0542_0_res.dat 0");
    SAYS("err 22 bad write", "write /rfc/0542_0_res.dat -1 00");
    SAYS("err 22 unknown command", "nonsense");
    SAYS("err 22 unknown command", "");

    /* A command left unanswered fails, and the next one finds the modem again. */
    silent = 1;
    SAYS("err 0 no answer from the modem", "stat /rfc/0542_0_res.dat");
    SAYS("none", "stat /rfc/0542_0_res.dat");

    /* The alternate file system subsystem, found by the first command. */
    subsystem = 0x3E;
    efs_subsystem = 0x13;
    efs_settled = 0;
    SAYS("ok 100", "stat /rfc/rffe_scan/rffe_scan.dat");
    assert(efs_subsystem == 0x3E);

    SAYS("ok", "mode low");
    assert(mode_set == 5);
    SAYS("ok", "mode online");
    assert(mode_set == 4);
    SAYS("err 22 mode", "mode sideways");
    SAYS("ok", "restart");
    assert(crashed && mode_set == 0);
    puts("helper_test: ok");
    return 0;
}
