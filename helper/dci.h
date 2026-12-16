/* Command packets to the modem through the vendor's libdiag.so, over its Diag Consumer Interface: the helper registers
 * as one more consumer, takes no logging session and changes nobody else's masks. Part of rfcard-helper.c, which falls
 * back to QRTR (qrtr.h) where the library gives no client. From Efira (GPL-3.0). */
#ifndef RFCARD_DCI_H
#define RFCARD_DCI_H

#include <android/dlext.h>
#include <dlfcn.h>
#include <sys/system_properties.h>

#define LIBDIAG "/vendor/lib64/libdiag.so"
#define DIAG_PROC_MSM 0               /* the SoC itself */
#define DIAG_PROC_MDM 1               /* an external modem: the X55 beside a Snapdragon 865 */
#define DIAG_CON_MPSS (1 << 1)        /* the modem among a processor's peripherals */
#define DCI_NO_ERROR 1001
#define DCI_ANSWER_S 2

static struct {
    int (*init)(void *);
    int (*deinit)(void);
    int (*client_open)(int *client, uint16_t *peripherals, int processor, void *signal_number);
    int (*client_close)(int *client);
    int (*send)(int client, unsigned char *req, int n, unsigned char *rsp, int room,
                void (*answer)(unsigned char *, int, void *), void *data);
    int (*peripherals)(int processor, uint16_t *mask);       /* which of them support DCI; may be missing */
    int client, open;
    char why[192];                  /* why there is no DCI client, for the error the app shows */
} dci;

/* ── Opening libdiag ───────────────────────────────────────────────────────────────────────────────────────────
 * A program started from /data lives in the linker's default namespace, which may load from /vendor/lib64 on older
 * Android but not on newer; then through "sphal", the namespace the platform exports for vendor libraries; then with a
 * vendor program's search path (a Xiaomi SM8550 libdiag needs libraries that are only in the VNDK apex). */
static void *linker_call(const char *name) {
    static const char *const LINKER[] = { "/apex/com.android.runtime/lib64/bionic/libdl_android.so", "libdl_android.so" };
    void *linker = NULL;
    for (size_t i = 0; i < sizeof LINKER / sizeof LINKER[0] && !linker; i++) linker = dlopen(LINKER[i], RTLD_NOW);
    return linker ? dlsym(linker, name) : NULL;
}

static void *open_in_sphal(void) {
    struct android_namespace_t *(*exported)(const char *name);
    void *found = linker_call("android_get_exported_namespace");
    if (!found) return NULL;
    memcpy(&exported, &found, sizeof found);
    android_dlextinfo in;
    memset(&in, 0, sizeof in);
    in.library_namespace = exported("sphal");
    if (!in.library_namespace) return NULL;
    in.flags = ANDROID_DLEXT_USE_NAMESPACE;
    return android_dlopen_ext(LIBDIAG, RTLD_NOW, &in);
}

static void *open_with_vndk(void) {
    void (*search)(const char *path);
    void *found = linker_call("android_update_LD_LIBRARY_PATH");
    if (!found) return NULL;
    memcpy(&search, &found, sizeof found);
    char version[PROP_VALUE_MAX] = "", path[1024];
    __system_property_get("ro.vndk.version", version);
    size_t n = (size_t)snprintf(path, sizeof path,
                                "/odm/lib64:/vendor/lib64:/odm/lib64/vndk:/odm/lib64/vndk-sp:/vendor/lib64/vndk:/vendor/lib64/vndk-sp");
    if (version[0] && !strchr(version, '/'))
        snprintf(path + n, sizeof path - n, ":/apex/com.android.vndk.v%s/lib64:/system/lib64/vndk-%s:/system/lib64/vndk-sp-%s",
                 version, version, version);
    search(path);
    void *lib = dlopen(LIBDIAG, RTLD_NOW);
    if (!lib) search("");
    return lib;
}

static int dci_find(void *lib) {
    const struct { const char *name; void *into; } wanted[] = {
        { "Diag_LSM_Init", &dci.init }, { "Diag_LSM_DeInit", &dci.deinit },
        { "diag_register_dci_client", &dci.client_open }, { "diag_release_dci_client", &dci.client_close },
        { "diag_send_dci_async_req", &dci.send }, { "diag_get_dci_support_list_proc", &dci.peripherals },
    };
    for (size_t i = 0; i < sizeof wanted / sizeof wanted[0]; i++) {
        void *found = dlsym(lib, wanted[i].name);
        memcpy(wanted[i].into, &found, sizeof found);       /* each is a pointer to a function */
        if (!found && i < 5) return 0;
    }
    return 1;
}

static int dci_client(int processor) {
    int wake = SIGCONT;                     /* the signal the library has the kernel wake it with */
    uint16_t of = DIAG_CON_MPSS;
    int got = dci.client_open(&dci.client, &of, processor, &wake);
    if (got != DCI_NO_ERROR) snprintf(dci.why, sizeof dci.why, "client refused on processor %d (%d)", processor, got);
    return got == DCI_NO_ERROR;
}

/* Whether a processor's modem supports DCI: 1 yes, 0 no, -1 unknown. The library can say only once a client is
 * registered. */
static int dci_modem_on(int processor) {
    uint16_t mask = 0;
    if (!dci.peripherals || dci.peripherals(processor, &mask) != DCI_NO_ERROR) return -1;
    return (mask & DIAG_CON_MPSS) != 0;
}

/* Registers with the modem; 0 when the phone gives no DCI client. */
static int dci_start(void) {
    void *lib = dlopen(LIBDIAG, RTLD_NOW);
    if (!lib) lib = open_in_sphal();
    if (!lib) lib = open_with_vndk();
    if (!lib) {
        const char *error = dlerror();
        if (access(LIBDIAG, F_OK)) snprintf(dci.why, sizeof dci.why, "%s: %s", LIBDIAG, strerror(errno));
        else snprintf(dci.why, sizeof dci.why, "%s", error ? error : "libdiag does not load");
        return 0;
    }
    if (!dci_find(lib)) {
        snprintf(dci.why, sizeof dci.why, "libdiag has no DCI functions");
        return 0;
    }
    if (!dci.init(NULL)) {
        snprintf(dci.why, sizeof dci.why, "Diag_LSM_Init failed (%s /dev/diag)", access("/dev/diag", F_OK) ? "no" : "with");
        return 0;
    }
    if (!dci_client(DIAG_PROC_MSM)) {
        dci.deinit();
        return 0;
    }
    /* An external modem reaches the phone as a remote processor, and the SoC side has none. */
    if (dci_modem_on(DIAG_PROC_MSM) == 0 && dci_modem_on(DIAG_PROC_MDM) == 1) {
        dci.client_close(&dci.client);
        if (!dci_client(DIAG_PROC_MDM)) {
            dci.deinit();
            return 0;
        }
    }
    return dci.open = 1;
}

static void dci_stop(void) {
    if (!dci.open) return;
    dci.open = 0;
    dci.client_close(&dci.client);
    dci.deinit();
}

/* ── A command packet and its answer ────────────────────────────────────────────────────────────────────────── */

static pthread_mutex_t dci_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t dci_came = PTHREAD_COND_INITIALIZER;
static unsigned char dci_buf[8192];         /* libdiag fills it before the callback */
static unsigned char *dci_into;
static int dci_room, dci_got;
static uintptr_t dci_sent, dci_awaited;     /* the last command's number; the awaited one's (0: none) */

static void dci_answer(unsigned char *p, int len, void *data) {
    pthread_mutex_lock(&dci_lock);
    /* A late answer to a command already given up must not count as the next one's. */
    if (dci_awaited && dci_awaited == (uintptr_t)data && dci_got < 0) {
        if (len > dci_room) len = dci_room;
        if (len > 0) memcpy(dci_into, p, (size_t)len);
        dci_got = len < 0 ? 0 : len;
        pthread_cond_signal(&dci_came);
    }
    pthread_mutex_unlock(&dci_lock);
}

static int dci_cmd(const unsigned char *req, int n, unsigned char *rsp, int room) {
    pthread_mutex_lock(&dci_lock);
    if (++dci_sent == 0) ++dci_sent;
    uintptr_t mine = dci_awaited = dci_sent;
    dci_into = rsp;
    dci_room = room;
    dci_got = -1;
    pthread_mutex_unlock(&dci_lock);
    int sent = dci.send(dci.client, (unsigned char *)req, n, dci_buf, (int)sizeof dci_buf, dci_answer, (void *)mine);
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += DCI_ANSWER_S;
    pthread_mutex_lock(&dci_lock);
    while (sent == DCI_NO_ERROR && dci_got < 0) if (pthread_cond_timedwait(&dci_came, &dci_lock, &until) != 0) break;
    int got = sent == DCI_NO_ERROR ? dci_got : -1;
    dci_awaited = 0;
    pthread_mutex_unlock(&dci_lock);
    return got;
}

#endif
