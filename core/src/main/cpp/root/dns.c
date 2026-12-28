#include "root.h"
#include <errno.h>
#include <linux/fib_rules.h>
#include <linux/rtnetlink.h>
#include <netinet/in.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

// Android's ip tool may predate dport support. Use the socket UID assigned by
// DnsResolver, which can differ from the creator credentials seen by xt_owner.
struct dns_rule {
    struct nlmsghdr header;
    struct fib_rule_hdr rule;
    unsigned char attrs[128];
};

static void put(struct dns_rule *msg, int type, const void *data, size_t len) {
    struct rtattr *attr = (void *)((char *)msg + msg->header.nlmsg_len);
    attr->rta_type = type;
    attr->rta_len = RTA_LENGTH(len);
    memcpy(RTA_DATA(attr), data, len);
    msg->header.nlmsg_len += RTA_SPACE(len);
}

static void make_rule(struct dns_rule *msg, uint32_t seq, uint32_t table_id, bool v6,
                      struct uid_range range, uint8_t proto, const char *retry, bool add) {
    *msg = (struct dns_rule){
        .header = {
            .nlmsg_len = NLMSG_LENGTH(sizeof(struct fib_rule_hdr)),
            .nlmsg_type = add ? RTM_NEWRULE : RTM_DELRULE,
            .nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK |
                (add ? NLM_F_CREATE | NLM_F_EXCL | NLM_F_ECHO : 0),
            .nlmsg_seq = seq,
        },
        .rule = {
            .family = v6 ? AF_INET6 : AF_INET,
            .action = retry ? FR_ACT_UNREACHABLE : FR_ACT_TO_TBL,
            .dst_len = retry ? 10 : 0,
        },
    };
    uint32_t priority = retry ? DNS_RETRY_PRIORITY : DNS_LOOKUP_PRIORITY;
    const struct fib_rule_uid_range uid = {range.first, range.last};
    const struct fib_rule_port_range ports = {53, 53};
    put(msg, FRA_TABLE, &table_id, sizeof(table_id));
    put(msg, FRA_PRIORITY, &priority, sizeof(priority));
    put(msg, FRA_IIFNAME, "lo", sizeof("lo"));
    put(msg, FRA_UID_RANGE, &uid, sizeof(uid));
    put(msg, FRA_IP_PROTO, &proto, sizeof(proto));
    put(msg, FRA_DPORT_RANGE, &ports, sizeof(ports));
    if (retry) {
        // A scoped link-local socket is pinned to the physical device. Fail
        // connect() promptly so DnsResolver can try the alternate server.
        const uint8_t link_local[16] = {0xfe, 0x80};
        put(msg, FRA_DST, link_local, sizeof(link_local));
        put(msg, FRA_OIFNAME, retry, strlen(retry) + 1);
    }
}

// An ACK alone is insufficient: older kernels silently ignore new attributes.
// Require every selector in the kernel's serialization, independent of order.
static bool matches_dns_rule(const struct dns_rule *request, const struct nlmsghdr *echo) {
    if (echo->nlmsg_type != RTM_NEWRULE || echo->nlmsg_len < NLMSG_LENGTH(sizeof(request->rule)))
        return false;
    const struct fib_rule_hdr *rule = NLMSG_DATA(echo);
    if (rule->family != request->rule.family || rule->action != request->rule.action ||
        rule->dst_len != request->rule.dst_len) return false;
    int left = NLMSG_PAYLOAD(&request->header, sizeof(*rule));
    for (const struct rtattr *want = (const void *)request->attrs; RTA_OK(want, left);
         want = RTA_NEXT(want, left)) {
        int size = NLMSG_PAYLOAD(echo, sizeof(*rule));
        const struct rtattr *got = (const void *)((const char *)rule + NLMSG_ALIGN(sizeof(*rule)));
        for (; RTA_OK(got, size); got = RTA_NEXT(got, size))
            if (got->rta_type == want->rta_type) break;
        if (!RTA_OK(got, size) || got->rta_len != want->rta_len ||
            memcmp(RTA_DATA(got), RTA_DATA(want), RTA_PAYLOAD(want))) return false;
    }
    return left == 0;
}

static enum dns_result exchange(int fd, const struct dns_rule *msg) {
    struct sockaddr_nl kernel = {.nl_family = AF_NETLINK};
    if (sendto(fd, msg, msg->header.nlmsg_len, 0, (void *)&kernel, sizeof(kernel)) < 0)
        return DNS_ERROR;
    bool verified = msg->header.nlmsg_type == RTM_DELRULE;
    for (;;) {
        union { struct nlmsghdr header; char data[2048]; } buf;
        struct sockaddr_nl from = {0};
        socklen_t len = sizeof(from);
        ssize_t count = recvfrom(fd, &buf, sizeof(buf), MSG_TRUNC, (void *)&from, &len);
        if (count <= 0 || count > (ssize_t)sizeof(buf) || from.nl_pid) return DNS_ERROR;
        unsigned size = count;
        for (struct nlmsghdr *h = &buf.header; NLMSG_OK(h, size); h = NLMSG_NEXT(h, size)) {
            if (h->nlmsg_seq != msg->header.nlmsg_seq) return DNS_ERROR;
            if (h->nlmsg_type == RTM_NEWRULE) {
                verified = matches_dns_rule(msg, h);
            } else if (h->nlmsg_type == NLMSG_ERROR && h->nlmsg_len >= NLMSG_LENGTH(sizeof(struct nlmsgerr))) {
                int error = ((struct nlmsgerr *)NLMSG_DATA(h))->error;
                if (error == -EINVAL || error == -EOPNOTSUPP) return DNS_LEGACY;
                if (error) return DNS_ERROR;
                return verified ? DNS_READY : DNS_LEGACY;
            } else return DNS_ERROR;
        }
    }
}

static enum dns_result apply_rules(bool v6, uint32_t id, const char *retry, bool add) {
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    if (fd < 0) return DNS_ERROR;
    struct timeval timeout = {.tv_sec = 1};
    enum dns_result result = DNS_ERROR;
    uint32_t seq = 0;
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout))) goto done;
    for (unsigned i = 0; i < cfg.count; ++i) {
        for (int udp = 0; udp < 2; ++udp) {
            struct dns_rule msg;
            make_rule(&msg, ++seq, id, v6, cfg.uid[i], udp ? IPPROTO_UDP : IPPROTO_TCP, retry, add);
            result = exchange(fd, &msg);
            if (result != DNS_READY) goto done;
        }
    }
done:
    close(fd);
    return result;
}

enum dns_result install_dns_rules(bool v6, uint32_t id) {
    // The table must remain empty until every selector has been verified.
    return apply_rules(v6, id, NULL, true);
}

bool set_dns_retry(uint32_t id, const char *iface, bool enable) {
    return apply_rules(true, id, iface, enable) == DNS_READY;
}
