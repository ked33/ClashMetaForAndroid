#include "root.h"
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

// After Android secure VPN / lockdown rules, before explicit networks and tethering.
#define LOCAL_PRIORITY "14561"
#define PORTAL_PRIORITY "14560"
#define CLIENT_PRIORITY "14562"
#define RETURN_PRIORITY "14563"

char table[12], replies[12], prefix[16];
static bool owned;
static const char *families[] = {"-4", "-6"};

bool restore(bool v6, const char *data) {
    const char *cmd = v6 ? "/system/bin/ip6tables-restore" : "/system/bin/iptables-restore";
    return execute(NULL, 0, data, (const char *const[]){cmd, "-w", "2", "--noflush", NULL}) == 0;
}

static void chain_remove(const char *tool, const char *type, const char *hook, const char *suffix) {
    char name[32];
    snprintf(name, sizeof(name), "%s%s", prefix, suffix);
    if (!run(tool, "-w", "2", "-t", type, "-S", name)) return;
    run(tool, "-w", "2", "-t", type, "-D", hook, "-j", name);
    run(tool, "-w", "2", "-t", type, "-F", name);
    run(tool, "-w", "2", "-t", type, "-X", name);
}

void remove_chains(const char *suffix) {
    for (int i = 0; i < 2; ++i) {
        const char *tool = i ? IPT6 : IPT;
        chain_remove(tool, "nat", "PREROUTING", suffix);
        chain_remove(tool, "filter", "FORWARD", suffix);
    }
}

bool client_rule(bool add, bool v6, const char *iface) {
    return run(IP, v6 ? "-6" : "-4", "rule", add ? "add" : "del",
               "pref", CLIENT_PRIORITY, "iif", iface, "table", table);
}

static bool remove_owned(void) {
    bool clean = true;
    for (int i = 0; i < 2; ++i) {
        const char *family = families[i];
        const char *tool = i ? IPT6 : IPT;
        char rules[65536];
        if (!capture(rules, IP, family, "rule", "list")) return false;
        char batch[65536];
        size_t used = 0;
        char *line, *rest = rules;
        while ((line = strsep(&rest, "\n"))) {
            char priority[12], target[16];
            char *lookup = strstr(line, "lookup ");
            if (!lookup || sscanf(line, "%11[0-9]:", priority) != 1 ||
                sscanf(lookup, "lookup %15s", target) != 1) continue;
            if (!strcmp(target, table)) {
                if (strcmp(priority, LOCAL_PRIORITY) && strcmp(priority, CLIENT_PRIORITY) &&
                    strcmp(priority, PORTAL_PRIORITY)) continue;
            } else if (strcmp(target, replies) || strcmp(priority, RETURN_PRIORITY)) continue;
            int n = snprintf(batch + used, sizeof(batch)-used, "rule del pref %s table %s\n", priority, target);
            if (n < 0 || (size_t)n >= sizeof(batch)-used) return false;
            used += n;
        }
        if (used && execute(NULL, 0, batch, (const char *const[]){IP, family, "-force", "-batch", "-", NULL})) clean = false;
        chain_remove(tool, "nat", "OUTPUT", "D");
        chain_remove(tool, "nat", "PREROUTING", "W");
        chain_remove(tool, "nat", "PREROUTING", "U");
        chain_remove(tool, "filter", "FORWARD", "W");
        chain_remove(tool, "filter", "FORWARD", "U");
        run(IP, family, "route", "flush", "table", table);
        run(IP, family, "route", "flush", "table", replies);
    }
    return clean;
}

void cleanup_network(void) {
    if (!owned) return;
    if (remove_owned()) unlink("active");
    else __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "Routing cleanup incomplete");
}

static bool claim(uid_t uid) {
    char path[80];
    snprintf(path, sizeof(path), "/data/local/cmfa-network-%u", uid);
    umask(0077);
    if (mkdir(path, 0700) && errno != EEXIST) return false;
    int dir = open(path, O_RDONLY | O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW);
    struct stat st;
    if (dir < 0 || fstat(dir, &st) || st.st_uid != 0 || (st.st_mode & 0077) ||
        flock(dir, LOCK_EX | LOCK_NB) || fchdir(dir)) return false;
    // Keep the directory lock until exit. Only a prior session with this UID can own this journal.
    snprintf(prefix, sizeof(prefix), "CMFA%u", uid);
    snprintf(table, sizeof(table), "%u", 630000U + uid * 2);
    snprintf(replies, sizeof(replies), "%u", 630001U + uid * 2);
    recover_sharing();
    if (access("active", F_OK) == 0) {
        if (!remove_owned()) return false;
    }
    for (int i = 0; i < 2; ++i) {
        char output[65536], match[48];
        for (int r = 0; r < 2; ++r) {
            const char *id = r ? replies : table;
            output[0] = 0;
            capture(output, IP, families[i], "route", "show", "table", id);
            if (output[0]) return false;
            if (!capture(output, IP, families[i], "rule", "list")) return false;
            snprintf(match, sizeof(match), "lookup %s", id);
            if (strstr(output, match)) return false;
        }
        for (int filter = 0; filter < 2; ++filter) {
            if (i && !cfg.ipv6 && !filter) continue;
            if (!capture(output, i ? IPT6 : IPT, "-w", "2", "-t", filter ? "filter" : "nat", "-S")) return false;
            snprintf(match, sizeof(match), "-N %s", prefix);
            if (strstr(output, match)) return false;
        }
    }
    int marker = open("active", O_CREAT | O_WRONLY | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (marker < 0) return false;
    close(marker);
    owned = true;
    return true;
}

static bool add_routes(bool v6) {
    const char *family = v6 ? "-6" : "-4";
    const char *portal = v6 ? DNS6 : DNS4;
    const char *exempt4[] = {"0.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16", "224.0.0.0/4", "255.255.255.255/32",
                             "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", NULL};
    const char *exempt6[] = {"::1/128", "fe80::/10", "ff00::/8", "fc00::/7", NULL};
    const char **exempt = v6 ? exempt6 : exempt4;
    char batch[2048];
    size_t n = 0;
    for (int i = 0; exempt[i]; ++i) {
        if (!cfg.bypass && i >= (v6 ? 3 : 5) && !(v6 && !cfg.ipv6)) break;
        n += snprintf(batch + n, sizeof(batch)-n, "route add throw %s table %s\n", exempt[i], table);
    }
    if (v6 && !cfg.ipv6) {
        snprintf(batch + n, sizeof(batch)-n, "route add unreachable default table %s\n", table);
    } else {
        snprintf(batch + n, sizeof(batch)-n, "route add %s dev " TUN_NAME " table %s\n"
            "route add default dev " TUN_NAME " table %s\n", portal, table, table);
    }
    return !execute(NULL, 0, batch, (const char *const[]){IP, family, "-batch", "-", NULL});
}

bool prepare_network(uid_t uid) {
    if (!claim(uid)) return false;
    if (!run(IP, "link", "set", "dev", TUN_NAME, "mtu", "9000", "up") ||
        !run(IP, "-4", "addr", "add", "172.19.0.1/30", "dev", TUN_NAME)) return false;
    if (cfg.ipv6 && !run(IP, "-6", "addr", "add", "fdfe:dcba:9876::1/126", "dev", TUN_NAME, "nodad")) return false;
    return add_routes(false) && add_routes(true);
}

static bool dns_output(bool v6) {
    if (!cfg.dns || !cfg.count || (v6 && !cfg.ipv6)) return true;
    size_t size = 512 + cfg.count * 240;
    char *rules = malloc(size);
    if (!rules) return false;
    int n = snprintf(rules, size, "*nat\n:%sD - [0:0]\n", prefix);
    for (unsigned i = 0; i < cfg.count; ++i) {
        for (int udp = 0; udp < 2; ++udp) {
            n += snprintf(rules + n, size-n, "-A %sD -p %s --dport 53 -m owner --uid-owner %u-%u -j DNAT --to-destination %s\n",
                prefix, udp ? "udp" : "tcp", cfg.uid[i].first, cfg.uid[i].last, v6 ? DNS6 : DNS4);
        }
    }
    snprintf(rules + n, size-n, "-I OUTPUT 1 -j %sD\nCOMMIT\n", prefix);
    bool ok = restore(v6, rules);
    free(rules);
    return ok;
}

bool activate_routes(void) {
    for (int i = 0; i < 2; ++i) {
        const char *family = families[i];
        size_t size = 512 + cfg.count * 100;
        char *batch = malloc(size);
        if (!batch) return false;
        int n = 0;
        // System/Mixed TCP forwarder replies to the TUN peer from CMFA's excluded UID.
        if (!i || cfg.ipv6)
            n += snprintf(batch, size, "rule add pref " PORTAL_PRIORITY " iif lo to %s table %s\n", i ? DNS6 : DNS4, table);
        n += snprintf(batch + n, size-n, "rule add pref " RETURN_PRIORITY " iif " TUN_NAME " table %s\n", replies);
        for (unsigned j = 0; j < cfg.count; ++j) {
            n += snprintf(batch + n, size-n, "rule add pref " LOCAL_PRIORITY " iif lo uidrange %u-%u table %s\n",
                cfg.uid[j].first, cfg.uid[j].last, table);
        }
        int result = execute(NULL, 0, batch, (const char *const[]){IP, family, "-batch", "-", NULL});
        free(batch);
        if (result || !dns_output(i)) return false;
    }
    return true;
}
