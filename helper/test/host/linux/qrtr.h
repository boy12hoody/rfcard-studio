/* For building rfcard-helper.c on a computer (tests only): what it uses of Linux's <linux/qrtr.h> and of the socket
 * family behind it. */
#pragma once
#include <stdint.h>
#ifndef AF_QIPCRTR
#define AF_QIPCRTR 42
#endif
#define QRTR_PORT_CTRL 0xfffffffeu
enum { QRTR_TYPE_NEW_SERVER = 4, QRTR_TYPE_NEW_LOOKUP = 10 };
struct sockaddr_qrtr { unsigned short sq_family; uint32_t sq_node; uint32_t sq_port; };
struct qrtr_ctrl_pkt {
    uint32_t cmd;
    union {
        struct { uint32_t service, instance, node, port; } server;
        struct { uint32_t node, port; } client;
    };
} __attribute__((__packed__));
