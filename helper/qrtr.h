/* Command packets to the modem straight over QRTR, for phones where the vendor's libdiag gives no DCI client (no DIAG
 * device in the kernel, or no library). The modem still serves DIAG as a QRTR service: a command goes as one datagram
 * and its answer comes back as one. Part of rfcard-helper.c, whose diag_cmd sends through here when there is no DCI
 * client. From Efira (GPL-3.0).
 *
 * The service is 4097. Each processor that speaks DIAG has one server per channel, instance = 64 x processor +
 * channel. The modem is processor 0 and command packets are channel 1, so the wanted server is instance 1. The other
 * processors (the DSPs: 65, 257, 385) take packets too, but none has the modem's file system behind it.
 *
 * A request goes on the wire as is: no frame, no CRC, no escaping. The answer comes framed,
 *   [0x7E][0x01][u16 length][the packet][0x7E]
 * and from some modems with four more bytes in front: [a byte][0x00][u16 length of what follows]. The byte is 0x07 on
 * an X52 (before every answer) and reportedly 0x08 on an SM8850.
 *
 * Nothing in an answer names its request, so three rules keep answers apart: whatever waits in the socket is dropped
 * before a request goes out; of what follows, only a packet that can answer this request is taken (one that starts
 * like the request, or the modem's refusal 0x13-0x18, 0x42 with the request behind it); and a command left unanswered
 * gives up the socket, so a late answer finds nobody. */
#ifndef RFCARD_QRTR_H
#define RFCARD_QRTR_H

#include <linux/qrtr.h>

#define QRTR_DIAG 4097               /* the DIAG service */
#define QRTR_CHANNELS 64             /* instances per processor, one per channel */
#define QRTR_MODEM 0                 /* the modem's processor number */
#define QRTR_COMMANDS 1              /* the channel that takes command packets */
#define QRTR_LOOKUP_MS 1000          /* the name service answers at once; this is for one that does not */
#define QRTR_ANSWER_MS 2000          /* the same wait as for a command over DCI */
#define QRTR_LISTED 48               /* an X52 lists 26 */

/* Socket calls go through these names so a test can put a fake modem behind them (test/helper_test.c). */
#ifndef qrtr_socket
#define qrtr_socket socket
#define qrtr_getsockname getsockname
#define qrtr_sendto sendto
#define qrtr_recvfrom recvfrom
#define qrtr_poll poll
#define qrtr_close close
#endif

struct qrtr_server { uint32_t instance, node, port; };

static struct {
    int fd;                                  /* the socket they go through; -1 while there is none */
    int found;                               /* [modem] is where the modem's command server was last found */
    struct sockaddr_qrtr modem;
    struct qrtr_server listed[QRTR_LISTED];  /* the DIAG servers the name service named last */
    int nlisted;
    char why[192];                           /* why no modem command server was found, for the error the app shows */
} qrtr = { .fd = -1 };

/* Waits at most [wait_ms] for one datagram and its sender. Returns its length, 0 when none came, below 0 when the
 * socket is unusable. */
static int qrtr_wait(int fd, void *into, size_t room, long wait_ms, struct sockaddr_qrtr *from) {
    struct pollfd waits = { .fd = fd, .events = POLLIN };
    int ready = qrtr_poll(&waits, 1, wait_ms < 0 ? 0 : (int)wait_ms);
    if (ready == 0 || (ready < 0 && errno == EINTR)) return 0;
    if (ready < 0) return -1;
    socklen_t size = sizeof *from;
    memset(from, 0, sizeof *from);
    ssize_t got = qrtr_recvfrom(fd, into, room, MSG_DONTWAIT, (struct sockaddr *)from, &size);
    if (got < 0) return errno == EAGAIN || errno == EINTR ? 0 : -1;
    return (int)got;
}

/* Lists a service's servers from the phone's name service, which sends one packet per server and ends with an empty
 * one. It is asked on a dedicated socket, since it would keep reporting servers coming and going on that socket.
 * Returns how many were written to [list], below 0 when it could not be asked. A full list still takes the server of
 * instance [wanted], in its last slot. */
static int qrtr_lookup(uint32_t service, uint32_t wanted, struct qrtr_server *list, int room) {
    int fd = qrtr_socket(AF_QIPCRTR, SOCK_DGRAM | SOCK_CLOEXEC, 0), count = -1;
    if (fd < 0) return -1;
    struct sockaddr_qrtr names, from;
    socklen_t size = sizeof names;
    struct qrtr_ctrl_pkt ask, told;
    memset(&names, 0, sizeof names);
    memset(&ask, 0, sizeof ask);
    ask.cmd = QRTR_TYPE_NEW_LOOKUP;
    ask.server.service = service;
    /* The name service sits at the control port of the phone's own node; the socket's own address names that node. */
    if (qrtr_getsockname(fd, (struct sockaddr *)&names, &size) == 0) {
        names.sq_port = QRTR_PORT_CTRL;
        if (qrtr_sendto(fd, &ask, sizeof ask, 0, (const struct sockaddr *)&names, sizeof names) == (ssize_t)sizeof ask) {
            count = 0;
            for (long until = now_ms() + QRTR_LOOKUP_MS, left; (left = until - now_ms()) > 0;) {
                int got = qrtr_wait(fd, &told, sizeof told, left, &from);
                if (got < 0) break;
                if (got < (int)sizeof told || told.cmd != QRTR_TYPE_NEW_SERVER) continue;
                if (!told.server.service && !told.server.instance && !told.server.node && !told.server.port) break;
                if (told.server.service != service) continue;
                if (count >= room && (told.server.instance != wanted || list[room - 1].instance == wanted)) continue;
                if (count >= room) count = room - 1;
                list[count++] = (struct qrtr_server){ told.server.instance, told.server.node, told.server.port };
            }
        }
    }
    int why = errno;                /* the caller reports it; close() may overwrite errno */
    qrtr_close(fd);
    errno = why;
    return count;
}

/* Looks up the DIAG servers and settles where modem commands go: 1 when the modem has such a server. With two
 * claiming to be the modem (a second modem on its own node), the first listed wins. */
static int qrtr_find(void) {
    qrtr.found = 0;
    int listed = qrtr_lookup(QRTR_DIAG, QRTR_MODEM * QRTR_CHANNELS + QRTR_COMMANDS, qrtr.listed, QRTR_LISTED);
    qrtr.nlisted = listed < 0 ? 0 : listed;
    if (listed < 0) {
        snprintf(qrtr.why, sizeof qrtr.why, "name service not reachable (%s)", strerror(errno));
    } else {
        /* The DIAG servers it did name, as instance@node, so a phone that numbers them otherwise shows how. */
        int at = snprintf(qrtr.why, sizeof qrtr.why, "%d DIAG servers", listed);
        for (int i = 0; i < listed && at > 0 && at < (int)sizeof qrtr.why; i++)
            at += snprintf(qrtr.why + at, sizeof qrtr.why - (size_t)at, "%s%u@%u", i ? " " : ": ", qrtr.listed[i].instance, qrtr.listed[i].node);
    }
    for (const struct qrtr_server *s = qrtr.listed; s < qrtr.listed + qrtr.nlisted && !qrtr.found; s++) {
        if (s->instance != QRTR_MODEM * QRTR_CHANNELS + QRTR_COMMANDS || !s->port) continue;
        memset(&qrtr.modem, 0, sizeof qrtr.modem);
        qrtr.modem.sq_family = AF_QIPCRTR;
        qrtr.modem.sq_node = s->node;
        qrtr.modem.sq_port = s->port;
        qrtr.found = 1;
    }
    return qrtr.found;
}

/* Finds the packet in a modem datagram, framed at the start or after the four-byte prefix. Returns its length and
 * start; below 0 when the datagram holds no whole frame. */
static int qrtr_unframe(const unsigned char *datagram, int n, const unsigned char **packet) {
    for (int at = 0; at <= 4; at += 4) {
        const unsigned char *frame = datagram + at;
        if (n - at < 5 || frame[0] != 0x7E || frame[1] != 0x01) continue;
        int length = frame[2] | frame[3] << 8;
        if (4 + length + 1 > n - at || frame[4 + length] != 0x7E) continue;
        *packet = frame + 4;
        return length;
    }
    return -1;
}

/* Whether a packet can answer a request: it starts like the request (for subsystem commands, 0x4B, including subsystem
 * and command), or it is the modem's refusal echoing the request or its start. */
static int qrtr_answers(const unsigned char *req, int n, const unsigned char *packet, int length) {
    if (n < 1 || length < 1) return 0;
    if (packet[0] == req[0]) {
        int same = req[0] == 0x4B ? 4 : 1;
        if (same > n) same = n;
        return length >= same && !memcmp(packet, req, (size_t)same);
    }
    if ((packet[0] >= 0x13 && packet[0] <= 0x18) || packet[0] == 0x42) {
        int same = length - 1 < n ? length - 1 : n;
        return same >= 1 && !memcmp(packet + 1, req, (size_t)same);
    }
    return 0;
}

/* A command that got no answer. The modem may have restarted with its server on another port, and a late answer may
 * still be on its way to this socket. So both are dropped: the next command finds the server again and asks on a
 * fresh socket. */
static int qrtr_lost(void) {
    if (qrtr.fd >= 0) qrtr_close(qrtr.fd);
    qrtr.fd = -1;
    qrtr.found = 0;
    return -1;
}

/* Sends one command packet to the modem; the answer goes into [rsp] (cut to [room]). Returns its length, -1 when none
 * came. */
static int qrtr_cmd(const unsigned char *req, int n, unsigned char *rsp, int room) {
    static unsigned char datagram[16384];
    struct sockaddr_qrtr from;
    if (n < 1 || (!qrtr.found && !qrtr_find())) return -1;
    if (qrtr.fd < 0 && (qrtr.fd = qrtr_socket(AF_QIPCRTR, SOCK_DGRAM | SOCK_CLOEXEC, 0)) < 0) return -1;
    while (qrtr_wait(qrtr.fd, datagram, sizeof datagram, 0, &from) > 0) { }
    /* Non-blocking: a modem that takes nothing more must not hang the helper, whose every wait is bounded. */
    if (qrtr_sendto(qrtr.fd, req, (size_t)n, MSG_DONTWAIT, (const struct sockaddr *)&qrtr.modem, sizeof qrtr.modem) != (ssize_t)n) return qrtr_lost();
    for (long until = now_ms() + QRTR_ANSWER_MS, left; (left = until - now_ms()) > 0;) {
        const unsigned char *packet = NULL;
        int got = qrtr_wait(qrtr.fd, datagram, sizeof datagram, left, &from);
        if (got < 0) break;
        if (got == 0) continue;
        int modems = from.sq_node == qrtr.modem.sq_node && from.sq_port == qrtr.modem.sq_port;
        int length = modems ? qrtr_unframe(datagram, got, &packet) : -1;
        if (length < 0 || !qrtr_answers(req, n, packet, length)) continue;
        if (length > room) length = room;
        memcpy(rsp, packet, (size_t)length);
        return length;
    }
    return qrtr_lost();
}

#endif
