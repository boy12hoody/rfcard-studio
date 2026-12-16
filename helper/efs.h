/* The modem's file system (EFS) over DIAG command packets: stat, read, write and delete a regular file, and sync to
 * flash. Part of rfcard-helper.c, after its diag_cmd. From Efira (GPL-3.0). */
#ifndef RFCARD_EFS_H
#define RFCARD_EFS_H

/* EFS2 commands, numbered as phone modems number them. */
enum { EFS_OPEN = 2, EFS_CLOSE = 3, EFS_READ = 4, EFS_WRITE = 5, EFS_UNLINK = 8, EFS_STAT = 15, EFS_SYNC = 48, EFS_SYNC_STATUS = 49 };

#define EFS_PATH 64
#define EFS_CHUNK 512                   /* of one READ or WRITE packet */
#define EFS_NO_ANSWER (-1)
#define EFS_ENOENT 2

static unsigned char efs_rsp[8192];

struct efs_req { unsigned char b[4 + 16 + EFS_CHUNK + EFS_PATH]; int n; };

/* The file system is DIAG subsystem 0x13; a modem that uses the alternate one (0x3E) is detected when the first
 * command on 0x13 goes unanswered. */
static unsigned char efs_subsystem = 0x13;
static int efs_settled;

static void req_begin(struct efs_req *q, int command) {
    q->b[0] = 0x4B; q->b[1] = efs_subsystem; q->b[2] = (unsigned char)command; q->b[3] = 0;
    q->n = 4;
}
static void req_bytes(struct efs_req *q, const void *p, size_t n) {
    if (q->n + n > sizeof q->b) n = sizeof q->b - (size_t)q->n;
    memcpy(q->b + q->n, p, n);
    q->n += (int)n;
}
static void req_u16(struct efs_req *q, uint16_t v) { req_bytes(q, &v, 2); }
static void req_u32(struct efs_req *q, uint32_t v) { req_bytes(q, &v, 4); }
static void req_text(struct efs_req *q, const char *s) { req_bytes(q, s, strlen(s) + 1); }
static int32_t efs_i32(int at) { int32_t v; memcpy(&v, efs_rsp + at, 4); return v; }

static int efs_answered(const struct efs_req *q, int n) {
    return n >= 4 && efs_rsp[0] == 0x4B && efs_rsp[1] == q->b[1] && efs_rsp[2] == q->b[2];
}

/* Sends the request; returns the reply length, below 0 if the modem gave no reply to this command. */
static int efs_ask(struct efs_req *q) {
    q->b[1] = efs_subsystem;
    int n = diag_cmd(q->b, q->n, efs_rsp, (int)sizeof efs_rsp);
    if (efs_answered(q, n)) { efs_settled = 1; return n; }
    if (efs_settled) return -1;
    q->b[1] = efs_subsystem == 0x13 ? 0x3E : 0x13;
    n = diag_cmd(q->b, q->n, efs_rsp, (int)sizeof efs_rsp);
    if (!efs_answered(q, n)) return -1;
    efs_subsystem = q->b[1];
    efs_settled = 1;
    return n;
}

/* ── File system calls: 0 on success, else the modem's errno; EFS_NO_ANSWER on no reply ───────────────────────── */

static int efs_unlink(const char *path) {
    struct efs_req q;
    req_begin(&q, EFS_UNLINK);
    req_text(&q, path);
    return efs_ask(&q) < 8 ? EFS_NO_ANSWER : efs_i32(4);
}

static int efs_stat_size(const char *path, int *size) {
    struct efs_req q;
    req_begin(&q, EFS_STAT);
    req_text(&q, path);
    int n = efs_ask(&q);
    if (n >= 8 && efs_i32(4)) return efs_i32(4);
    if (n < 32) return EFS_NO_ANSWER;
    *size = efs_i32(12);
    return 0;
}

static int efs_open(const char *path, int32_t flags, int32_t mode, int32_t *file) {
    struct efs_req q;
    req_begin(&q, EFS_OPEN);
    req_u32(&q, (uint32_t)flags);
    req_u32(&q, (uint32_t)mode);
    req_text(&q, path);
    if (efs_ask(&q) < 12) return EFS_NO_ANSWER;
    *file = efs_i32(4);
    int err = efs_i32(8);
    return *file >= 0 ? 0 : err ? err : EFS_NO_ANSWER;
}

static int efs_close(int32_t file) {
    struct efs_req q;
    req_begin(&q, EFS_CLOSE);
    req_u32(&q, (uint32_t)file);
    return efs_ask(&q) < 8 ? EFS_NO_ANSWER : efs_i32(4);
}

/* The whole file, at most [max] bytes, its length in [got]. A read that fails part way fails the whole: a short file
 * must never pass for the file. */
static int efs_read(const char *path, unsigned char *data, int max, int *got) {
    int32_t file;
    int err = efs_open(path, 0, 0, &file);
    *got = 0;
    if (err) return err;
    while (*got < max) {
        struct efs_req q;
        int32_t want = max - *got < EFS_CHUNK ? max - *got : EFS_CHUNK;
        req_begin(&q, EFS_READ);
        req_u32(&q, (uint32_t)file);
        req_u32(&q, (uint32_t)want);
        req_u32(&q, (uint32_t)*got);
        int n = efs_ask(&q);
        if (n < 20) { err = EFS_NO_ANSWER; break; }
        if (efs_i32(16)) { err = efs_i32(16); break; }
        int32_t bytes = efs_i32(12);
        if (bytes <= 0) break;
        if (bytes > n - 20) bytes = n - 20;
        if (bytes > want) bytes = want;
        if (bytes <= 0) { err = EFS_NO_ANSWER; break; }
        memcpy(data + *got, efs_rsp + 20, (size_t)bytes);
        *got += bytes;
    }
    efs_close(file);
    return err;
}

/* Writes bytes from [at] on; from 0 the file is created anew. The modem reads the RF card as a regular file (OPEN /
 * WRITE), not as an item. */
static int efs_write(const char *path, int at, const unsigned char *data, int size) {
    int32_t file;
    if (at == 0) efs_unlink(path);
    int err = efs_open(path, at == 0 ? 0x241 : 0x41, 0666, &file);      /* O_WRONLY | O_CREAT, and O_TRUNC at the start */
    if (err) return err;
    for (int done = 0; done < size && !err;) {
        struct efs_req q;
        int piece = size - done < EFS_CHUNK ? size - done : EFS_CHUNK;
        req_begin(&q, EFS_WRITE);
        req_u32(&q, (uint32_t)file);
        req_u32(&q, (uint32_t)(at + done));
        req_bytes(&q, data + done, (size_t)piece);
        if (efs_ask(&q) < 20) err = EFS_NO_ANSWER;
        else if (efs_i32(16)) err = efs_i32(16);
        else if (efs_i32(12) <= 0) err = EFS_NO_ANSWER;
        else done += efs_i32(12) < piece ? efs_i32(12) : piece;
    }
    int closed = efs_close(file);
    return err ? err : closed;
}

/* Starts the flash sync. Below 0: no reply; 1: the modem gave a [token] to poll it with; 2: nothing to sync (errno
 * 306); 0: any other reply. */
static int efs_sync_start(uint32_t *token) {
    struct efs_req q;
    req_begin(&q, EFS_SYNC);
    req_u16(&q, 0);
    req_text(&q, "/");
    int n = efs_ask(&q);
    if (n < 8) return -1;
    if (n < 14) return 0;
    *token = (uint32_t)efs_i32(6);
    return efs_i32(10) == 0 ? 1 : efs_i32(10) == 306 ? 2 : 0;
}

/* Whether the sync for a token is done: 1 yes, 0 not yet, below 0 when the modem does not say. */
static int efs_synced(uint32_t token) {
    struct efs_req q;
    req_begin(&q, EFS_SYNC_STATUS);
    req_u16(&q, 0);
    req_u32(&q, token);
    req_text(&q, "/");
    if (efs_ask(&q) < 11 || efs_i32(7)) return -1;
    return efs_rsp[6] != 0;
}

#endif
