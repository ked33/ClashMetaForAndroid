#include "root.h"
#include <android/log.h>
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/rtnetlink.h>
#include <regex.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

#define DUMPSYS "/system/bin/dumpsys"
#define HW_KEY "tether_offload_disabled"
#define HW_JOURNAL "hardware"
#define MAX_ADDR 12

enum { OFF, WAITING, ACTIVE, FAILED, ACCELERATED };
static const char *suffix[] = {"W", "U"};
struct downstream {
    char name[IFNAMSIZ];
    int index;
    unsigned count;
    char cidr[MAX_ADDR][64];
};
static struct downstream active[2];
static bool waiting_restart;

static int link_index(const char *iface) {
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 0;
    struct ifreq req = {0};
    snprintf(req.ifr_name, sizeof(req.ifr_name), "%s", iface);
    int index = ioctl(fd, SIOCGIFINDEX, &req) ? 0 : req.ifr_ifindex;
    close(fd);
    return index;
}

int watch_links(void) {
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, NETLINK_ROUTE);
    struct sockaddr_nl addr = {
        .nl_family = AF_NETLINK,
        .nl_groups = RTMGRP_LINK | RTMGRP_IPV4_IFADDR | RTMGRP_IPV6_IFADDR | RTMGRP_TC
    };
    if (fd < 0 || bind(fd, (struct sockaddr *)&addr, sizeof(addr))) {
        if (fd >= 0) close(fd);
        return -1;
    }
    return fd;
}

bool watch_update(int fd) {
    char data[8192];
    int n;
    bool changed = false;
    while ((n = recv(fd, data, sizeof(data), 0)) > 0) {
        for (struct nlmsghdr *h = (void *)data; NLMSG_OK(h, n); h = NLMSG_NEXT(h, n)) {
            if (h->nlmsg_type == RTM_NEWLINK || h->nlmsg_type == RTM_DELLINK ||
                h->nlmsg_type == RTM_NEWADDR || h->nlmsg_type == RTM_DELADDR ||
                h->nlmsg_type == RTM_NEWTFILTER) changed = true;
        }
    }
    return changed || errno == ENOBUFS;
}

static bool hw_value(char *s, size_t cap) {
    if (execute(s, cap, NULL, (const char *const[]){SETTINGS, "get", "global", HW_KEY, NULL})) return false;
    s[strcspn(s, "\r\n")] = 0;
    return !strcmp(s, "0") || !strcmp(s, "1") || !strcmp(s, "null");
}

static bool pause_hardware(void) {
    char old[32];
    if (!hw_value(old, sizeof(old)) || !strcmp(old, "1")) return false;
    int fd = open(HW_JOURNAL, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return false;
    bool saved = send_full(fd, old, strlen(old)) && !fsync(fd);
    close(fd);
    if (!saved) { unlink(HW_JOURNAL); return false; }
    return run(SETTINGS, "put", "global", HW_KEY, "1") &&
           hw_value(old, sizeof(old)) && !strcmp(old, "1");
}

static void resume_hardware(void) {
    int fd = open(HW_JOURNAL, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return;
    char old[32] = {0}, current[32];
    ssize_t n = read(fd, old, sizeof(old)-1);
    close(fd);
    if (n <= 0 || !hw_value(current, sizeof(current))) return;
    if (!strcmp(current, "1")) {
        bool ok = !strcmp(old, "null") ? run(SETTINGS, "delete", "global", HW_KEY) :
            !strcmp(old, "0") && run(SETTINGS, "put", "global", HW_KEY, "0");
        if (!ok || !hw_value(current, sizeof(current)) || strcmp(old, current)) return;
    }
    unlink(HW_JOURNAL);
}

void recover_sharing(void) {
    resume_hardware();
    resume_offload(0);
    resume_offload(1);
}

// Accept only interfaces listed by Android in TetheredState and exactly one downstream class.
static bool matches(const char *dump, const char *label, const char *name) {
    const char *p = strstr(dump, label);
    if (!p) return false;
    p += strlen(label);
    char list[512];
    size_t n = strcspn(p, "\r\n");
    if (n >= sizeof(list) || *p != '[') return false;
    memcpy(list, p, n);
    list[n] = 0;
    char *end = strrchr(list, ']');
    if (!end) return false;
    *end = 0;
    char *part, *rest = list + 1;
    while ((part = strsep(&rest, ","))) {
        while (*part == ' ') ++part;
        if (!*part) continue;
        char expr[520];
        snprintf(expr, sizeof(expr), "^(%s)$", part);
        regex_t pattern;
        if (regcomp(&pattern, expr, REG_EXTENDED | REG_NOSUB)) continue;
        bool hit = !regexec(&pattern, name, 0, NULL, 0);
        regfree(&pattern);
        if (hit) return true;
    }
    return false;
}

static bool discover(const char *dump, struct downstream devices[2], bool *any) {
    const char *p = strstr(dump, "Tether state:");
    if (!p) return false;
    while ((p = strchr(p, '\n'))) {
        ++p;
        while (*p == ' ') ++p;
        if (!strncmp(p, "Upstream wanted:", 16) || !strncmp(p, "Hardware offload:", 17)) break;
        char iface[IFNAMSIZ] = {0};
        int end = 0;
        if (sscanf(p, "%15[a-zA-Z0-9_.-] - TetheredState - lastError = 0%n", iface, &end) != 1 || !end) continue;
        *any = true;
        if (!isalnum((unsigned char)iface[0]) || !strcmp(iface, TUN_NAME) || !strcmp(iface, "lo")) continue;
        bool wifi = matches(dump, "tetherableWifiRegexs: ", iface);
        bool usb = matches(dump, "tetherableUsbRegexs: ", iface) || matches(dump, "tetherableNcmRegexs: ", iface);
        if (wifi == usb) continue;
        struct downstream *d = &devices[usb ? 1 : 0];
        if (d->name[0]) { d->index = -1; continue; }
        strcpy(d->name, iface);
        d->index = link_index(iface);
    }
    return true;
}

static bool addresses(struct downstream *d) {
    char output[8192];
    if (d->index <= 0 || !capture(output, IP, "-o", "addr", "show", "dev", d->name)) return false;
    char *line, *rest = output;
    bool ipv4 = false;
    while ((line = strsep(&rest, "\n"))) {
        char addr[64];
        if (sscanf(line, "%*d: %*s %*s %63s", addr) != 1) continue;
        bool v6 = strchr(addr, ':') != NULL;
        if (v6 && !cfg.ipv6) continue;
        char *slash = strchr(addr, '/');
        if (!slash) continue;
        *slash++ = 0;
        int bits = atoi(slash), width = v6 ? 128 : 32;
        int af = v6 ? AF_INET6 : AF_INET;
        unsigned char raw[16];
        if (bits < (v6 ? 48 : 8) || bits >= width || inet_pton(af, addr, raw) != 1) continue;
        if (v6 && raw[0] == 0xfe && (raw[1] & 0xc0) == 0x80) continue;
        for (int bit = bits; bit < width; ++bit) raw[bit/8] &= ~(128 >> (bit % 8));
        if (!inet_ntop(af, raw, addr, sizeof(addr))) return false;
        char net[64];
        snprintf(net, sizeof(net), "%.48s/%d", addr, bits);
        bool duplicate = false;
        for (unsigned i = 0; i < d->count; ++i) if (!strcmp(d->cidr[i], net)) duplicate = true;
        if (duplicate) continue;
        if (d->count == MAX_ADDR) return false;
        strcpy(d->cidr[d->count++], net);
        if (!v6) ipv4 = true;
    }
    return ipv4;
}

static bool firewall(const struct downstream *d, int type, bool v6) {
    char rules[2048], chain[32];
    snprintf(chain, sizeof(chain), "%s%s", prefix, suffix[type]);
    if (v6 && !cfg.ipv6) return true; // the policy table rejects public IPv6
    snprintf(rules, sizeof(rules),
        "*filter\n:%s - [0:0]\n"
        "-A %s -i %s -o " TUN_NAME " -j ACCEPT\n"
        "-A %s -i " TUN_NAME " -o %s -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT\n"
        "-I FORWARD 1 -j %s\nCOMMIT\n",
        chain, chain, d->name, chain, d->name, chain);
    if (!restore(v6, rules)) return false;
    // DNAT also catches Android's gateway DNS, which would otherwise be delivered locally.
    snprintf(rules, sizeof(rules),
        "*nat\n:%s - [0:0]\n"
        "-A %s -i %s -p udp --dport 53 -j DNAT --to-destination %s\n"
        "-A %s -i %s -p tcp --dport 53 -j DNAT --to-destination %s\n"
        "-I PREROUTING 1 -j %s\nCOMMIT\n",
        chain, chain, d->name, v6 ? DNS6 : DNS4, chain, d->name, v6 ? DNS6 : DNS4, chain);
    return restore(v6, rules);
}

static void detach(int type) {
    struct downstream *d = &active[type];
    if (!d->name[0]) return;
    for (int i = 0; i < 2; ++i) client_rule(false, i, d->name);
    remove_chains(suffix[type]);
    for (unsigned i = 0; i < d->count; ++i)
        run(IP, strchr(d->cidr[i], ':') ? "-6" : "-4", "route", "del", d->cidr[i], "dev", d->name, "table", replies);
    resume_offload(type);
    memset(d, 0, sizeof(*d));
}

static int attach(struct downstream *d, int type) {
    if (!d->name[0]) { detach(type); return WAITING; }
    if (!addresses(d)) { detach(type); return FAILED; }
    if (memcmp(d, &active[type], sizeof(*d))) {
        detach(type);
        active[type] = *d;
        for (unsigned j = 0; j < d->count; ++j) {
            if (!run(IP, strchr(d->cidr[j], ':') ? "-6" : "-4", "route", "add", d->cidr[j],
                     "dev", d->name, "table", replies)) goto fail;
        }
        if (!firewall(d, type, false) || !firewall(d, type, true) ||
            !client_rule(true, false, d->name) || !client_rule(true, true, d->name)) goto fail;
    }
    if (!pause_offload(d->name, type)) {
        detach(type);
        return ACCELERATED;
    }
    return ACTIVE;
fail:
    detach(type);
    return FAILED;
}

bool update_sharing(int fd, int mask) {
    char states[2] = {'0', '0'};
    if (!mask) stop_sharing();
    else {
        struct downstream devices[2] = {0};
        bool any = false;
        char dump[65536];
        bool ok = capture(dump, DUMPSYS, "-t", "3", "tethering") && discover(dump, devices, &any);
        if (ok && !any) waiting_restart = false;
        bool hw = ok && strstr(dump, "Offload HALs started");
        if (hw && ((mask & 1 && devices[0].name[0]) || (mask & 2 && devices[1].name[0]))) {
            if (!waiting_restart && pause_hardware()) waiting_restart = true;
        }
        // Settings can report 'disabled' before a running HAL actually stops.
        bool safe = ok && !hw && !waiting_restart &&
            (strstr(dump, "Offload HALs not started") || strstr(dump, "Offload disabled"));
        for (int i = 0; i < 2; ++i) {
            if (!(mask & (1 << i))) detach(i);
            else if (!ok || (!safe && devices[i].name[0])) {
                detach(i);
                states[i] += ok ? ACCELERATED : FAILED;
            } else states[i] += attach(&devices[i], i);
        }
    }
    return send_full(fd, states, sizeof(states));
}

void stop_sharing(void) {
    detach(0);
    detach(1);
    if (*prefix) resume_hardware();
    waiting_restart = false;
}
