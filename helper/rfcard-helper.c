/*
 * rfcard-helper: the root half of RFCard Studio. It reads and writes the RF card override in a Qualcomm modem's file
 * system and restarts the modem, with DIAG command packets. The app starts it through su and talks to it on its
 * standard input and output, one line each way; it ends when its input does, so it never outlives the app.
 *
 *   hello               -> ok <version> <dci|qrtr>
 *   stat <path>         -> ok <size> | none
 *   read <path>         -> ok <hex of the whole file> | none
 *   write <path> <at> <hex>  -> ok       from offset 0 the file is made anew
 *   delete <path>       -> ok            (a file that is not there is fine)
 *   commit              -> ok [<token>]  flash sync started; without a token there is nothing to wait for
 *   synced <token>      -> ok yes | ok no
 *   restart             -> ok            the modem crashes a second later and the kernel restarts it
 *   mode low | online   -> ok
 * A failure answers "err <errno or 0> <what failed>".
 *
 * Only files under /rfc/, the RF calibration files /nv/item_files/rfnv/000NNNNN, the LTE band limits
 * (/nv/item_files/modem/lte/ML1/update_band_range) and the LTE channel blacklists
 * (/nv/item_files/modem/lte/rrc/efs/blacklist_freq_list, one per SIM slot) can be read. Only an RF card's
 * pair (/rfc/NNNN_0_res.dat, /rfc/NNNN_0_cmn.dat) and those blacklists can be written or deleted, a blacklist only whole
 * and only as a short list of LTE channels: the modem's other NV items, IMEI and calibration cannot be changed
 * whatever the app asks. The calibration is read to tell which variant of the NV backup the modem
 * restored (the sub-band twins' calibration comes from the backups, never from writes here).
 *
 * Derived from Efira's efira-diagd (GPL-3.0).
 */
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <sys/system_properties.h>
#else
#define PROP_VALUE_MAX 92
#define __system_property_get(name, value) ((value)[0] = 0)
#endif

#define HELPER_VERSION "4"
#define FILE_MAX (1024 * 1024)
#define LINE_MAX_BYTES (2 * FILE_MAX + 256)

static long now_ms(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (long)now.tv_sec * 1000 + (long)(now.tv_nsec / 1000000);
}

#include "qrtr.h"
#ifndef NO_LIBDIAG      /* the host test has no vendor library */
#include "dci.h"
static int through_dci;
#endif

/* Sends one command packet; the answer goes into [rsp]. Returns its length, -1 when none came. */
static int diag_cmd(const unsigned char *req, int n, unsigned char *rsp, int room) {
#ifndef NO_LIBDIAG
    if (through_dci) return dci_cmd(req, n, rsp, room);
#endif
    return qrtr_cmd(req, n, rsp, room);
}

#include "efs.h"

static FILE *out;       /* the app; standard output itself goes to standard error, since libdiag prints */

static void fail(int err, const char *what) { fprintf(out, "err %d %s\n", err < 0 ? 0 : err, err < 0 ? "no answer from the modem" : what); }

/* ── What may be touched ───────────────────────────────────────────────────────────────────────────────────── */

/* /nv/item_files/rfnv/000 and five digits, nothing more. */
static int rfnv_file(const char *path) {
    static const char dir[] = "/nv/item_files/rfnv/000";
    if (strncmp(path, dir, sizeof dir - 1)) return 0;
    const char *digits = path + sizeof dir - 1;
    for (int i = 0; i < 5; i++) if (digits[i] < '0' || digits[i] > '9') return 0;
    return digits[5] == 0;
}

/* The channels the modem does not camp on, as little-endian 32-bit EARFCNs; the second file is SIM slot 2's. */
static int blacklist_file(const char *path) {
    static const char name[] = "/nv/item_files/modem/lte/rrc/efs/blacklist_freq_list";
    return !strncmp(path, name, sizeof name - 1) && (!path[sizeof name - 1] || !strcmp(path + sizeof name - 1, "_Subscription01"));
}

static int readable(const char *path) {
    if (rfnv_file(path) || blacklist_file(path) || !strcmp(path, "/nv/item_files/modem/lte/ML1/update_band_range")) return 1;
    return !strncmp(path, "/rfc/", 5) && strlen(path) < EFS_PATH && !strstr(path, "..") && !strstr(path, "//");
}

static int writable(const char *path) {
    if (strncmp(path, "/rfc/", 5)) return 0;
    for (int i = 5; i < 9; i++) if (path[i] < '0' || path[i] > '9') return 0;
    return !strcmp(path + 9, "_0_res.dat") || !strcmp(path + 9, "_0_cmn.dat");
}

#define CHANNELS_MAX 16
#define EARFCN_END 262144

static int channel_list(const unsigned char *data, int n) {
    if (n % 4 || n > 4 * CHANNELS_MAX) return 0;
    for (int i = 0; i < n; i += 4) {
        uint32_t earfcn = data[i] | (uint32_t)data[i + 1] << 8 | (uint32_t)data[i + 2] << 16 | (uint32_t)data[i + 3] << 24;
        if (earfcn >= EARFCN_END) return 0;
    }
    return 1;
}

/* ── The commands ──────────────────────────────────────────────────────────────────────────────────────────── */

static int hex_digit(char c) {
    return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
}

/* The bytes of a hex text; their count, below 0 if it is not hex or too long. */
static int from_hex(const char *h, unsigned char *into, int room) {
    int n = 0;
    for (; *h; h += 2) {
        int hi = hex_digit(h[0]), lo = hi < 0 ? -1 : hex_digit(h[1]);
        if (lo < 0 || n >= room) return -1;
        into[n++] = (unsigned char)(hi << 4 | lo);
    }
    return n;
}

static void do_stat(const char *path) {
    int size = 0, err = readable(path) ? efs_stat_size(path, &size) : 13;
    if (err == EFS_ENOENT) fprintf(out, "none\n");
    else if (err) fail(err, "stat");
    else fprintf(out, "ok %d\n", size);
}

static void do_read(const char *path) {
    static unsigned char data[FILE_MAX];
    int got = 0, err = readable(path) ? efs_read(path, data, sizeof data, &got) : 13;
    if (err == EFS_ENOENT) { fprintf(out, "none\n"); return; }
    if (err) { fail(err, "read"); return; }
    fputs("ok ", out);
    for (int i = 0; i < got; i++) fprintf(out, "%02x", data[i]);
    fputc('\n', out);
}

static void do_write(const char *path, const char *at, const char *hex) {
    static unsigned char data[FILE_MAX];
    int blacklist = blacklist_file(path);
    if (!blacklist && !writable(path)) { fail(13, "not an RF card file"); return; }
    long from = at ? strtol(at, NULL, 10) : -1;
    int n = hex ? from_hex(hex, data, sizeof data) : -1;
    if (from < 0 || from > FILE_MAX || n <= 0) { fail(22, "bad write"); return; }
    if (blacklist && (from || !channel_list(data, n))) { fail(22, "not a list of channels"); return; }
    int err = efs_write(path, (int)from, data, n);
    if (err) fail(err, "write");
    else fputs("ok\n", out);
}

static void do_delete(const char *path) {
    if (!blacklist_file(path) && !writable(path)) { fail(13, "not an RF card file"); return; }
    int err = efs_unlink(path);
    if (err && err != EFS_ENOENT) fail(err, "delete");
    else fputs("ok\n", out);
}

/* Syncs the file system and tells the modem to re-read its items, as after every write (traced on an X52): the sync,
 * then two DIAG subsystem 0x55 commands (their meaning isn't public). */
static void do_commit(void) {
    uint32_t token = 0;
    int started = efs_sync_start(&token);
    if (started < 0) { fail(-1, "sync"); return; }
    unsigned char refresh[13] = { 0x4B, 0x55, 0x0A, 0, 6, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF }, answer[256];
    diag_cmd(refresh, 13, answer, sizeof answer);
    refresh[4] = 4;
    diag_cmd(refresh, 13, answer, sizeof answer);
    if (started == 1) fprintf(out, "ok %u\n", token);
    else fputs("ok\n", out);
}

static void do_synced(const char *token) {
    int said = token ? efs_synced((uint32_t)strtoul(token, NULL, 10)) : -1;
    if (said < 0) fail(0, "sync status");
    else fputs(said ? "ok yes\n" : "ok no\n", out);
}

/* EFS synced, modem offline (DIAG 0x29 mode 0), then DIAG subsystem 0x25 (debug) command 3 with 00 01: a deliberate
 * error. The kernel then restarts the modem alone where its recovery is on; the app checks that first. */
static void do_restart(void) {
    unsigned char answer[256];
    unsigned char sync[8] = { 0x4B, efs_subsystem, EFS_SYNC, 0, 0, 0, '/', 0 };
    unsigned char offline[3] = { 0x29, 0, 0 }, crash[6] = { 0x4B, 0x25, 0x03, 0x00, 0x00, 0x01 };
    diag_cmd(sync, 8, answer, sizeof answer);
    if (diag_cmd(offline, 3, answer, sizeof answer) < 0) { fail(-1, "offline"); return; }
    diag_cmd(crash, 6, answer, sizeof answer);
    fputs("ok\n", out);
}

static void do_mode(const char *which) {
    int mode = which && !strcmp(which, "low") ? 5 : which && !strcmp(which, "online") ? 4 : -1;
    unsigned char q[3] = { 0x29, (unsigned char)mode, 0 }, answer[256];
    if (mode < 0) { fail(22, "mode"); return; }
    int n = diag_cmd(q, 3, answer, sizeof answer);
    if (n < 3 || answer[0] != 0x29 || answer[1] != mode) fail(n < 0 ? -1 : 0, "the modem refused the mode");
    else fputs("ok\n", out);
}

static void serve(char *line) {
    char *rest = line, *word[4] = { NULL };
    for (int i = 0; i < 4 && (word[i] = strsep(&rest, " ")) != NULL; i++) { }
    const char *command = word[0] ? word[0] : "", *path = word[1] ? word[1] : "";
#ifndef NO_LIBDIAG
    const char *route = through_dci ? "dci" : "qrtr";
#else
    const char *route = "qrtr";
#endif
    if (!strcmp(command, "hello")) fprintf(out, "ok " HELPER_VERSION " %s\n", route);
    else if (!strcmp(command, "stat")) do_stat(path);
    else if (!strcmp(command, "read")) do_read(path);
    else if (!strcmp(command, "write")) do_write(path, word[2], word[3]);
    else if (!strcmp(command, "delete")) do_delete(path);
    else if (!strcmp(command, "commit")) do_commit();
    else if (!strcmp(command, "synced")) do_synced(word[1]);
    else if (!strcmp(command, "restart")) do_restart();
    else if (!strcmp(command, "mode")) do_mode(word[1]);
    else fail(22, "unknown command");
    fflush(out);
}

/* Where the helper runs, for the error when no route reaches the modem: a root manager may start it with another
 * SELinux context, user or view of the files than a root shell gets (seen on a OnePlus 15R, 2026-12-16). */
static const char *where_am_i(void) {
    static char text[320];
    char context[96] = "?", platform[PROP_VALUE_MAX] = "", model[PROP_VALUE_MAX] = "";
    int fd = open("/proc/self/attr/current", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        ssize_t n = read(fd, context, sizeof context - 1);
        context[n > 0 ? n : 0] = 0;
        context[strcspn(context, "\n")] = 0;
        close(fd);
    }
    __system_property_get("ro.board.platform", platform);
    __system_property_get("ro.product.model", model);
    int router = access("/vendor/bin/diag-router", F_OK) ? errno : 0;
    snprintf(text, sizeof text, "uid %d, %s, %s %s, diag-router %s", (int)getuid(), context,
             platform[0] ? platform : "?", model[0] ? model : "?", router ? strerror(router) : "there");
    return text;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    out = fdopen(dup(STDOUT_FILENO), "w");
    if (!out) return 1;
    dup2(STDERR_FILENO, STDOUT_FILENO);
    /* "qrtr" as the only argument skips libdiag, as on a phone without one, for testing. */
    int skip = argc > 1 && !strcmp(argv[1], "qrtr");
#ifndef NO_LIBDIAG
    through_dci = !skip && dci_start();
    if (!through_dci && !qrtr_find()) {
#else
    (void)skip;
    if (!qrtr_find()) {
#endif
#ifndef NO_LIBDIAG
        fprintf(out, "err 0 this phone gives no way to the modem's DIAG commands (dci: %s; qrtr: %s; %s)\n",
                skip ? "skipped" : dci.why[0] ? dci.why : "?", qrtr.why, where_am_i());
#else
        fprintf(out, "err 0 this phone gives no way to the modem's DIAG commands (qrtr: %s; %s)\n", qrtr.why, where_am_i());
#endif
        fflush(out);
        return 1;
    }
    char *line = NULL;
    size_t room = 0;
    for (ssize_t n; (n = getline(&line, &room, stdin)) > 0;) {
        if (line[n - 1] == '\n') line[--n] = 0;
        if (n > LINE_MAX_BYTES) { fail(22, "too long"); fflush(out); continue; }
        serve(line);
    }
#ifndef NO_LIBDIAG
    if (through_dci) dci_stop();
#endif
    qrtr_lost();
    return 0;
}
