#include "root.h"
#include <arpa/inet.h>
#include <linux/inet_diag.h>
#include <linux/netlink.h>
#include <linux/sock_diag.h>
#include <netinet/in.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

struct query {
    uint8_t proto, bytes;
    uint16_t source, target;
    uint8_t ip[32];
};

static int lookup(int netlink, const struct query *q, bool wildcard, bool mapped) {
    struct {
        struct nlmsghdr header;
        struct inet_diag_req_v2 req;
    } message = {0};
    static unsigned sequence;
    message.header.nlmsg_len = sizeof(message);
    message.header.nlmsg_type = SOCK_DIAG_BY_FAMILY;
    message.header.nlmsg_flags = NLM_F_REQUEST;
    message.header.nlmsg_seq = ++sequence;
    message.req.sdiag_family = mapped || q->bytes == 16 ? AF_INET6 : AF_INET;
    message.req.sdiag_protocol = q->proto;
    message.req.idiag_states = ~0U;
    struct inet_diag_sockid *id = &message.req.id;
    id->idiag_sport = q->source;
    id->idiag_dport = wildcard ? 0 : q->target;
    id->idiag_cookie[0] = id->idiag_cookie[1] = INET_DIAG_NOCOOKIE;
    if (mapped) {
        id->idiag_src[2] = htonl(0xffff);
        if (!wildcard) id->idiag_dst[2] = htonl(0xffff);
    }
    memcpy(id->idiag_src + (mapped ? 3 : 0), q->ip, q->bytes);
    if (!wildcard) memcpy(id->idiag_dst + (mapped ? 3 : 0), q->ip + q->bytes, q->bytes);
    // Linux UDP inet_diag exact lookup takes the remote tuple first.
    if (q->proto == IPPROTO_UDP) {
        struct inet_diag_sockid tmp = *id;
        id->idiag_sport = tmp.idiag_dport;
        id->idiag_dport = tmp.idiag_sport;
        memcpy(id->idiag_src, tmp.idiag_dst, sizeof(id->idiag_src));
        memcpy(id->idiag_dst, tmp.idiag_src, sizeof(id->idiag_dst));
    }
    struct sockaddr_nl kernel = {.nl_family = AF_NETLINK};
    if (sendto(netlink, &message, sizeof(message), 0, (void *)&kernel, sizeof(kernel)) < 0) return -1;
    union { struct nlmsghdr header; char buf[2048]; } reply;
    int n = recv(netlink, &reply, sizeof(reply), 0);
    if (n < (int)NLMSG_LENGTH(sizeof(struct inet_diag_msg)) ||
        reply.header.nlmsg_type != SOCK_DIAG_BY_FAMILY || reply.header.nlmsg_seq != sequence) return -1;
    const struct inet_diag_msg *diag = NLMSG_DATA(&reply.header);
    return diag->idiag_uid;
}

void *uid_server(void *arg) {
    int fd = *(int *)arg;
    int nl = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_SOCK_DIAG);
    struct timeval timeout = {.tv_usec = 40000};
    if (nl >= 0) setsockopt(nl, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    struct {
        struct query key;
        int uid;
        time_t expires;
    } cache[128] = {0};
    struct query q;
    for (;;) {
        memset(&q, 0, sizeof(q));
        if (!read_full(fd, &q, offsetof(struct query, ip)) ||
            (q.proto != IPPROTO_TCP && q.proto != IPPROTO_UDP) ||
            (q.bytes != 4 && q.bytes != 16) || !read_full(fd, q.ip, 2 * q.bytes)) break;
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        unsigned slot = (ntohs(q.source) ^ ntohs(q.target)) % 128;
        int uid = -1;
        if (cache[slot].expires > now.tv_sec && !memcmp(&cache[slot].key, &q, sizeof(q))) {
            uid = cache[slot].uid;
        } else if (nl >= 0) {
            uid = lookup(nl, &q, false, false);
            if (uid < 0 && q.bytes == 4) uid = lookup(nl, &q, false, true);
            if (uid < 0 && q.proto == IPPROTO_UDP) uid = lookup(nl, &q, true, false);
            if (uid >= 0) {
                cache[slot].key = q;
                cache[slot].uid = uid;
                cache[slot].expires = now.tv_sec + 2;
            }
        }
        uint32_t value = htonl((uint32_t)uid);
        if (!send_full(fd, &value, sizeof(value))) break;
    }
    if (nl >= 0) close(nl);
    return NULL;
}
