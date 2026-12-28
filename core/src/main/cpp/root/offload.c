#include "root.h"
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/bpf.h>
#include <linux/if_ether.h>
#include <linux/pkt_cls.h>
#include <linux/rtnetlink.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

// Android 12 attaches two direct-action programs to each tethering ingress.
// Only detach a known tether_upstream program if we can reopen the exact pinned object.
#define INGRESS 0xfffffff2U
struct filter {
    struct tcmsg tc;
    char iface[IFNAMSIZ], name[256];
    uint32_t id;
};
struct snapshot {
    struct filter filters[2];
    unsigned count;
};
static const char *journals[] = {"tc-wifi", "tc-usb"};

static int open_netlink(void) {
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    struct timeval timeout = {.tv_sec = 1};
    if (fd >= 0) setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    return fd;
}

static int get_index(int fd, const char *name) {
    struct ifreq req = {0};
    snprintf(req.ifr_name, IFNAMSIZ, "%s", name);
    return ioctl(fd, SIOCGIFINDEX, &req) ? -1 : req.ifr_ifindex;
}

int link_index(const char *iface) {
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 0;
    int index = get_index(fd, iface);
    close(fd);
    return index;
}

static bool known_program(const struct filter *f) {
    bool v6 = f->tc.tcm_info == ((1U << 16) | htons(ETH_P_IPV6));
    bool v4 = f->tc.tcm_info == ((2U << 16) | htons(ETH_P_IP));
    if ((!v4 && !v6) || !f->id || !f->tc.tcm_handle || f->tc.tcm_parent != INGRESS) return false;
    const char *base = v6 ? "prog_offload_schedcls_tether_upstream6_" :
                            "prog_offload_schedcls_tether_upstream4_";
    if (strncmp(f->name, base, strlen(base))) return false;
    const char *link = f->name + strlen(base);
    return !strcmp(link, "ether:[*fsobj]") || !strcmp(link, "rawip:[*fsobj]") ||
           !strcmp(link, "ether") || !strcmp(link, "rawip");
}

static int open_program(const struct filter *f) {
    char path[320];
    const char *base = f->name;
    if (!known_program(f)) return -1;
    snprintf(path, sizeof(path), "/sys/fs/bpf/tethering/%.*s", (int)strcspn(base, ":"), base);
    union bpf_attr attr = {0};
    attr.pathname = (uintptr_t)path;
    int fd = syscall(__NR_bpf, BPF_OBJ_GET, &attr, sizeof(attr));
    if (fd < 0) return -1;
    struct bpf_prog_info info = {0};
    memset(&attr, 0, sizeof(attr));
    attr.info.bpf_fd = fd;
    attr.info.info_len = sizeof(info);
    attr.info.info = (uintptr_t)&info;
    if (syscall(__NR_bpf, BPF_OBJ_GET_INFO_BY_FD, &attr, sizeof(attr)) || !f->id || info.id != f->id) {
        close(fd);
        return -1;
    }
    return fd;
}

static bool parse_filter(struct nlmsghdr *h, struct snapshot *out, const char *iface) {
    if (h->nlmsg_len < NLMSG_LENGTH(sizeof(struct tcmsg))) return false;
    struct tcmsg *t = NLMSG_DATA(h);
    int size = (int)h->nlmsg_len - NLMSG_LENGTH(sizeof(*t));
    bool bpf = false;
    struct rtattr *opts = NULL;
    for (struct rtattr *a = TCA_RTA(t); RTA_OK(a, size); a = RTA_NEXT(a, size)) {
        if (a->rta_type == TCA_KIND && RTA_PAYLOAD(a) >= 4 && !memcmp(RTA_DATA(a), "bpf", 4)) bpf = true;
        if ((a->rta_type & NLA_TYPE_MASK) == TCA_OPTIONS) opts = a;
    }
    if (!bpf) return true;
    if (!opts) return false;
    struct filter f = {.tc = *t};
    uint32_t flags = 0;
    strcpy(f.iface, iface);
    size = RTA_PAYLOAD(opts);
    for (struct rtattr *a = RTA_DATA(opts); RTA_OK(a, size); a = RTA_NEXT(a, size)) {
        if (a->rta_type == TCA_BPF_NAME && RTA_PAYLOAD(a) <= sizeof(f.name)) {
            memcpy(f.name, RTA_DATA(a), RTA_PAYLOAD(a));
            f.name[sizeof(f.name)-1] = 0;
        }
        if (a->rta_type == TCA_BPF_ID && RTA_PAYLOAD(a) == 4) memcpy(&f.id, RTA_DATA(a), 4);
        if (a->rta_type == TCA_BPF_FLAGS && RTA_PAYLOAD(a) == 4) memcpy(&flags, RTA_DATA(a), 4);
    }
    uint32_t info = f.tc.tcm_info;
    bool v6 = info == ((1U << 16) | htons(ETH_P_IPV6));
    bool v4 = info == ((2U << 16) | htons(ETH_P_IP));
    if (!v4 && !v6) return !strstr(f.name, "tether_upstream");
    // Unknown filters in Android's tethering slots are not safe to modify.
    if (flags != TCA_BPF_FLAG_ACT_DIRECT || !known_program(&f)) return false;
    if (out->count == 2) return false;
    out->filters[out->count++] = f;
    return true;
}

static bool request(int fd, struct nlmsghdr *h) {
    struct sockaddr_nl kernel = {.nl_family = AF_NETLINK};
    return sendto(fd, h, h->nlmsg_len, 0, (struct sockaddr *)&kernel, sizeof(kernel)) == (ssize_t)h->nlmsg_len;
}

static bool inspect(int fd, const char *iface, struct snapshot *out) {
    int index = get_index(fd, iface);
    if (index <= 0) return false;
    struct { struct nlmsghdr h; struct tcmsg tc; } query = {
        .h = {.nlmsg_len = sizeof(query), .nlmsg_type = RTM_GETTFILTER, .nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP},
        .tc = {.tcm_ifindex = index, .tcm_parent = INGRESS}
    };
    if (!request(fd, &query.h)) return false;
    for (;;) {
        char buf[16384];
        int n = recv(fd, buf, sizeof(buf), 0);
        if (n <= 0) return false;
        for (struct nlmsghdr *h = (void *)buf; NLMSG_OK(h,n); h = NLMSG_NEXT(h,n)) {
            if (h->nlmsg_flags & NLM_F_DUMP_INTR) return false;
            if (h->nlmsg_type == NLMSG_DONE) {
                int error = 0;
                if (h->nlmsg_len >= NLMSG_LENGTH(sizeof(error))) memcpy(&error, NLMSG_DATA(h), sizeof(error));
                return !error;
            }
            if (h->nlmsg_type == NLMSG_ERROR) {
                int err = ((struct nlmsgerr *)NLMSG_DATA(h))->error;
                return err == -ENOENT;
            }
            if (h->nlmsg_type == RTM_NEWTFILTER && !parse_filter(h, out, iface)) return false;
        }
    }
}

static struct rtattr *append(struct nlmsghdr *h, int type, const void *data, size_t size) {
    struct rtattr *a = (struct rtattr *)((char *)h + NLMSG_ALIGN(h->nlmsg_len));
    a->rta_type = type;
    a->rta_len = RTA_LENGTH(size);
    if (size) memcpy(RTA_DATA(a), data, size);
    h->nlmsg_len += RTA_ALIGN(a->rta_len);
    return a;
}

static bool change(int fd, const struct filter *f, int program, bool add) {
    struct { struct nlmsghdr h; struct tcmsg tc; char data[512]; } msg = {
        .h = {.nlmsg_len = NLMSG_LENGTH(sizeof(struct tcmsg)), .nlmsg_type = add ? RTM_NEWTFILTER : RTM_DELTFILTER,
              .nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK | (add ? NLM_F_CREATE | NLM_F_EXCL : 0)},
        .tc = f->tc
    };
    if (!f->tc.tcm_handle || f->tc.tcm_parent != INGRESS) return false;
    append(&msg.h, TCA_KIND, "bpf", 4);
    if (add) {
        uint32_t direct = TCA_BPF_FLAG_ACT_DIRECT;
        struct rtattr *opts = append(&msg.h, TCA_OPTIONS | NLA_F_NESTED, NULL, 0);
        append(&msg.h, TCA_BPF_FD, &program, sizeof(program));
        append(&msg.h, TCA_BPF_NAME, f->name, strlen(f->name)+1);
        append(&msg.h, TCA_BPF_FLAGS, &direct, sizeof(direct));
        opts->rta_len = ((char *)&msg + msg.h.nlmsg_len) - (char *)opts;
    }
    if (!request(fd, &msg.h)) return false;
    char buf[1024];
    int n = recv(fd, buf, sizeof(buf), 0);
    struct nlmsghdr *reply = (void *)buf;
    return NLMSG_OK(reply, n) && reply->nlmsg_type == NLMSG_ERROR && !((struct nlmsgerr *)NLMSG_DATA(reply))->error;
}

static bool save(int type, const struct snapshot *state) {
    int f = open("tc-new", O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC | O_WRONLY, 0600);
    if (f < 0) return false;
    bool ok = send_full(f, state, sizeof(*state)) && !fsync(f);
    close(f);
    return ok && !rename("tc-new", journals[type]);
}

static bool load(int type, struct snapshot *state) {
    int f = open(journals[type], O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (f < 0) return errno == ENOENT;
    bool ok = read_full(f, state, sizeof(*state)) && state->count <= 2;
    close(f);
    for (unsigned i = 0; ok && i < state->count; ++i) {
        const struct filter *item = &state->filters[i];
        ok = memchr(item->name, 0, sizeof(item->name)) && memchr(item->iface, 0, sizeof(item->iface)) &&
             known_program(item) && item->tc.tcm_ifindex == state->filters[0].tc.tcm_ifindex &&
             !strcmp(item->iface, state->filters[0].iface);
    }
    return ok;
}

bool pause_offload(const char *iface, int type) {
    int fd = open_netlink();
    if (fd < 0) return false;
    struct snapshot live = {0}, saved = {0};
    bool ok = inspect(fd, iface, &live);
    if (ok && live.count) ok = load(type, &saved);
    if (ok && live.count && saved.count)
        ok = saved.filters[0].tc.tcm_ifindex == live.filters[0].tc.tcm_ifindex &&
             !strcmp(saved.filters[0].iface, iface);
    // Check that both pinned objects can be reopened before touching either filter.
    int programs[2] = {-1, -1};
    for (unsigned i = 0; ok && i < live.count; ++i) {
        struct filter *f = &live.filters[i];
        programs[i] = open_program(f);
        if (programs[i] < 0) { ok = false; break; }
        unsigned slot = 0;
        while (slot < saved.count && saved.filters[slot].tc.tcm_info != f->tc.tcm_info) ++slot;
        if (slot < 2) {
            saved.filters[slot] = *f;
            if (slot == saved.count) ++saved.count;
        } else ok = false;
    }
    if (ok && live.count) ok = save(type, &saved);
    for (unsigned i = 0; i < live.count; ++i) {
        if (ok) ok = change(fd, &live.filters[i], programs[i], false);
        if (programs[i] >= 0) close(programs[i]);
    }
    if (ok && live.count) {
        struct snapshot check = {0};
        ok = inspect(fd, iface, &check) && !check.count;
    }
    close(fd);
    return ok;
}

bool resume_offload(int type) {
    struct snapshot saved = {0};
    if (!load(type, &saved)) return false;
    if (!saved.count) return true;
    struct filter *first = &saved.filters[0];
    int present = still_tethered(first->iface, first->tc.tcm_ifindex, type);
    if (present < 0) return false;
    if (!present) return !unlink(journals[type]);
    int fd = open_netlink();
    if (fd < 0) return false;
    bool ok = true;
    for (unsigned i = 0; i < saved.count; ++i) {
        struct filter *f = &saved.filters[i];
        if (get_index(fd, f->iface) != f->tc.tcm_ifindex) continue;
        struct snapshot live = {0};
        if (!inspect(fd, f->iface, &live)) { ok = false; break; }
        bool present = false;
        for (unsigned j = 0; j < live.count; ++j)
            if (live.filters[j].tc.tcm_info == f->tc.tcm_info) present = true;
        if (present) continue;
        int program = open_program(f);
        if (program < 0) { ok = false; break; }
        if (!change(fd, f, program, true)) ok = false;
        close(program);
    }
    close(fd);
    return ok && !unlink(journals[type]);
}
