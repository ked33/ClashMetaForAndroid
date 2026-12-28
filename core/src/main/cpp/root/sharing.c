#include "root.h"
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

enum { OFF, WAITING, ACTIVE, FAILED, ACCELERATED, RESTORE_FAILED };
static const char *suffix[] = {"W", "U"};
struct downstream {
    char name[IFNAMSIZ];
    int index;
    unsigned count;
    char cidr[MAX_ADDR][64];
};
static struct downstream active[2];
static unsigned installed_routes[2], installed_rules[2];
static bool rolling_back[2];
static bool waiting_restart;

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
    if (access(HW_JOURNAL, F_OK) == 0) return false;
    int fd = open("hw-new", O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return false;
    bool saved = send_full(fd, old, strlen(old)) && !fsync(fd);
    close(fd);
    if (!saved || rename("hw-new", HW_JOURNAL)) return false;
    return run(SETTINGS, "put", "global", HW_KEY, "1") &&
           hw_value(old, sizeof(old)) && !strcmp(old, "1");
}

static bool resume_hardware(void) {
    int fd = open(HW_JOURNAL, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT;
    char old[32] = {0}, current[32];
    ssize_t n = read(fd, old, sizeof(old)-1);
    close(fd);
    if (n <= 0 || !hw_value(current, sizeof(current))) return false;
    if (!strcmp(current, "1")) {
        bool ok = !strcmp(old, "null") ? run(SETTINGS, "delete", "global", HW_KEY) :
            !strcmp(old, "0") && run(SETTINGS, "put", "global", HW_KEY, "0");
        if (!ok || !hw_value(current, sizeof(current)) || strcmp(old, current)) return false;
    }
    return !unlink(HW_JOURNAL);
}

void recover_sharing(void) {
    resume_hardware();
    resume_offload(0);
    resume_offload(1);
}

// Android dumps Java regexes such as wlan\d and rndis\d. POSIX ERE has no
// \d escape. Keep the full-string semantics of Java String.matches().
static bool match_pattern(const char *pattern, const char *name) {
    char expr[1536] = "^(";
    size_t n = 2;
    bool bracket = false;
    while (*pattern) {
        if (n + 8 > sizeof(expr)) return false;
        if (*pattern == '\\' && pattern[1] == 'd') {
            const char *digits = bracket ? "0-9" : "[0-9]";
            memcpy(expr+n, digits, strlen(digits));
            n += strlen(digits);
            pattern += 2;
        } else if (*pattern == '\\' && pattern[1]) {
            expr[n++] = *pattern++;
            expr[n++] = *pattern++;
        } else if (!bracket && !strncmp(pattern, "(?:", 3)) {
            expr[n++] = '(';
            pattern += 3;
        } else {
            if (*pattern == '[') bracket = true;
            if (*pattern == ']') bracket = false;
            expr[n++] = *pattern++;
        }
    }
    strcpy(expr+n, ")$");
    regex_t regex;
    if (regcomp(&regex, expr, REG_EXTENDED | REG_NOSUB)) return false;
    bool hit = !regexec(&regex, name, 0, NULL, 0);
    regfree(&regex);
    return hit;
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
    // TetheringConfiguration uses ", " between entries. Keep commas in {1,2}.
    char *part = list + 1;
    while (*part) {
        char *next = strstr(part, ", ");
        if (next) *next = 0;
        if (match_pattern(part, name)) return true;
        if (!next) break;
        part = next + 2;
    }
    return false;
}

static bool discover(const char *dump, struct downstream devices[2], bool *any) {
    const char *p = strstr(dump, "Tether state:");
    if (!p || !strstr(p, "Upstream wanted:")) return false;
    while ((p = strchr(p, '\n'))) {
        ++p;
        while (*p == ' ') ++p;
        if (!strncmp(p, "Upstream wanted:", 16) || !strncmp(p, "Hardware offload:", 17)) break;
        char iface[IFNAMSIZ] = {0};
        int end = 0;
        if (sscanf(p, "%15[a-zA-Z0-9_.-] - TetheredState - lastError = 0%n", iface, &end) != 1 ||
            !end || (p[end] && p[end] != '\r' && p[end] != '\n')) continue;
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

static bool read_tethering(char *dump, size_t cap) {
    return !execute(dump, cap, NULL, (const char *const[]){DUMPSYS, "-t", "3", "tethering", "--short", NULL});
}

// A former hotspot interface can keep its index when it becomes a Wi-Fi uplink.
// Never put a tethering program back on it after that transition.
int still_tethered(const char *iface, int index, int type) {
    char dump[65536];
    struct downstream devices[2] = {0};
    bool any = false;
    if (!read_tethering(dump, sizeof(dump)) || !discover(dump, devices, &any)) return -1;
    if (devices[type].index < 0) return -1;
    return devices[type].index == index && !strcmp(devices[type].name, iface) &&
           !strstr(dump, "Current upstream interface(s): null");
}

static bool addresses(struct downstream *d) {
    char output[8192];
    if (d->index <= 0 || !capture(output, IP, "-o", "addr", "show", "dev", d->name) ||
        strlen(output) == sizeof(output)-1) return false;
    char *line, *rest = output;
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
    }
    return d->count > 0;
}

static bool has_family(const struct downstream *d, bool v6) {
    for (unsigned i = 0; i < d->count; ++i)
        if ((strchr(d->cidr[i], ':') != NULL) == v6) return true;
    return false;
}

static bool firewall(const struct downstream *d, int type, bool v6) {
    if (!has_family(d, v6)) return true;
    char rules[2048], chain[32];
    snprintf(chain, sizeof(chain), "%s%s", prefix, suffix[type]);
    snprintf(rules, sizeof(rules),
        "*filter\n:%s - [0:0]\n"
        "-A %s -i %s -o " TUN_NAME " -j ACCEPT\n"
        "-A %s -i " TUN_NAME " -o %s -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT\n"
        "-I FORWARD 1 -j %s\nCOMMIT\n",
        chain, chain, d->name, chain, d->name, chain);
    if (!restore(v6, rules)) return false;
    if (!cfg.dns || (v6 && !cfg.ip6.nat)) return true;
    // Gateway DNS is locally delivered and only covered when DNAT is available.
    snprintf(rules, sizeof(rules),
        "*nat\n:%s - [0:0]\n"
        "-A %s -i %s -p udp --dport 53 -j DNAT --to-destination %s\n"
        "-A %s -i %s -p tcp --dport 53 -j DNAT --to-destination %s\n"
        "-I PREROUTING 1 -j %s\nCOMMIT\n",
        chain, chain, d->name, v6 ? DNS6 : DNS4, chain, d->name, v6 ? DNS6 : DNS4, chain);
    return restore(v6, rules);
}

static bool detach(int type) {
    struct downstream *d = &active[type];
    if (!d->name[0]) return resume_offload(type);
    for (int i = 0; i < 2; ++i) {
        if ((installed_rules[type] & (1U << i)) && client_rule(false, i, d->name))
            installed_rules[type] &= ~(1U << i);
    }
    bool clean = remove_chains(suffix[type]);
    for (unsigned i = 0; i < d->count; ++i) {
        if (!(installed_routes[type] & (1U << i))) continue;
        if (link_index(d->name) != d->index ||
            run(IP, strchr(d->cidr[i], ':') ? "-6" : "-4", "route", "del", d->cidr[i],
                "dev", d->name, "table", replies)) installed_routes[type] &= ~(1U << i);
    }
    clean &= resume_offload(type);
    rolling_back[type] = !clean || installed_rules[type] || installed_routes[type];
    if (!rolling_back[type]) memset(d, 0, sizeof(*d));
    return !rolling_back[type];
}

static int attach(struct downstream *d, int type) {
    if (!d->name[0]) return detach(type) ? WAITING : RESTORE_FAILED;
    // A late IPv6 prefix must invalidate an IPv4-only attachment. Check before
    // installing either family's rules so failure only affects this interface.
    if (!addresses(d) || (!cfg.ip6.filter && has_family(d, true)))
        return detach(type) ? FAILED : RESTORE_FAILED;
    if (rolling_back[type] || memcmp(d, &active[type], sizeof(*d))) {
        if (!detach(type)) return RESTORE_FAILED;
        active[type] = *d;
        for (unsigned j = 0; j < d->count; ++j) {
            if (!run(IP, strchr(d->cidr[j], ':') ? "-6" : "-4", "route", "add", d->cidr[j],
                     "dev", d->name, "table", replies)) goto fail;
            installed_routes[type] |= 1U << j;
        }
        if (!firewall(d, type, false) || !firewall(d, type, true)) goto fail;
        // Keep both policy rules, including the IPv6 rejection route when disabled.
        for (int i = 0; i < 2; ++i) {
            if (!client_rule(true, i, d->name)) goto fail;
            installed_rules[type] |= 1U << i;
        }
    }
    if (!pause_offload(d->name, type)) {
        return detach(type) ? ACCELERATED : RESTORE_FAILED;
    }
    return ACTIVE;
fail:
    return detach(type) ? FAILED : RESTORE_FAILED;
}

bool update_sharing(int fd, int mask) {
    char states[2] = {'0', '0'};
    if (!mask) {
        for (int i = 0; i < 2; ++i) if (!detach(i)) states[i] += RESTORE_FAILED;
        if (!resume_hardware()) states[0] = states[1] = '0' + RESTORE_FAILED;
        waiting_restart = false;
    } else {
        struct downstream devices[2] = {0};
        bool any = false;
        char dump[65536];
        bool ok = read_tethering(dump, sizeof(dump)) && discover(dump, devices, &any);
        const char *hardware = ok ? strstr(dump, "Hardware offload:") : NULL;
        if (ok && !any) waiting_restart = false;
        bool hw = hardware && strstr(hardware, "Offload HALs started");
        if (hw && ((mask & 1 && devices[0].name[0]) || (mask & 2 && devices[1].name[0]))) {
            if (!waiting_restart) {
                if (pause_hardware()) waiting_restart = true;
                else resume_hardware();
            }
        }
        // Settings can report 'disabled' before a running HAL actually stops.
        bool safe = hardware && !hw && !waiting_restart &&
            (strstr(hardware, "Offload HALs not started") || strstr(hardware, "Offload disabled"));
        for (int i = 0; i < 2; ++i) {
            if (!(mask & (1 << i))) {
                if (!detach(i)) states[i] += RESTORE_FAILED;
            } else if (!ok || (!safe && devices[i].name[0])) {
                states[i] += detach(i) ? (ok ? ACCELERATED : FAILED) : RESTORE_FAILED;
            } else states[i] += attach(&devices[i], i);
        }
    }
    return send_full(fd, states, sizeof(states));
}

bool stop_sharing(void) {
    if (!*prefix) return true; // The session lock and journal directory were never acquired.
    bool clean = detach(0);
    clean &= detach(1);
    clean &= resume_hardware();
    waiting_restart = false;
    return clean;
}
