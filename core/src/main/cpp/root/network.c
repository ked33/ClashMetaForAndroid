#include "root.h"
#ifdef __ANDROID__
#include <android/log.h>
#endif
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
#define STRING_VALUE(x) #x
#define PRIORITY(x) STRING_VALUE(x)

char table[12], replies[12], prefix[16];
static char dns_table[12];
static uint32_t dns_id;
static bool dns_owned, dns_v4, dns_v6;
static char retry_iface[IFNAMSIZ];
bool route_conflict;
static bool owned;
static const char *families[] = {"-4", "-6"};

enum table_probe_result {
    TABLE_AVAILABLE,
    TABLE_MISSING,
    TABLE_ERROR,
};

// Android legacy ip6tables reports VERSION_PROBLEM (3) for both ENOENT and
// incompatible modules. Never treat a lock timeout or a permission error as absence.
static bool missing_ip6_table(int status, const char *output, const char *type) {
    if (status != 3 && status != 1) return false;
    char diagnostic[96];
    snprintf(diagnostic, sizeof(diagnostic), "can't initialize ip6tables table `%s': Table does not exist", type);
    return strstr(output, diagnostic) != NULL;
}

static enum table_probe_result probe_table(bool v6, const char *type) {
    char output[65536] = {0}, match[48];
    int status = list_table(output, sizeof(output), v6 ? IPT6 : IPT, type, NULL);
    if (strlen(output) == sizeof(output)-1) return TABLE_ERROR;
    if (status) {
        if (v6 && missing_ip6_table(status, output, type)) return TABLE_MISSING;
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "IPv%d %s probe failed (%d)", v6 ? 6 : 4, type, status);
#endif
        return TABLE_ERROR;
    }
    snprintf(match, sizeof(match), "-N %s", prefix);
    if (strstr(output, match)) {
        route_conflict = true;
        return TABLE_ERROR;
    }
    return TABLE_AVAILABLE;
}

static bool check_firewall(void) {
    cfg.ip6 = (struct ip6_tables){0};
    if (probe_table(false, "nat") != TABLE_AVAILABLE ||
        probe_table(false, "filter") != TABLE_AVAILABLE) return false;
    if (!cfg.ipv6) return true;

    enum table_probe_result nat = cfg.dns ? probe_table(true, "nat") : TABLE_MISSING;
    if (nat == TABLE_ERROR) return false;
    enum table_probe_result filter = probe_table(true, "filter");
    if (filter == TABLE_ERROR) return false;
    cfg.ip6.nat = nat == TABLE_AVAILABLE;
    cfg.ip6.filter = filter == TABLE_AVAILABLE;
#ifdef __ANDROID__
    if (cfg.dns && !cfg.ip6.nat)
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "IPv6 NAT unavailable, using routed DNS only");
    if (!cfg.ip6.filter)
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "IPv6 filter unavailable: cannot proxy dual-stack tethering");
#endif
    return true;
}

bool restore(bool v6, const char *data) {
    const char *cmd = v6 ? "/system/bin/ip6tables-restore" : "/system/bin/iptables-restore";
    return execute(NULL, 0, data, (const char *const[]){cmd, "-w", "2", "--noflush", NULL}) == 0;
}

static bool chain_remove(const char *tool, const char *type, const char *hook, const char *suffix) {
    char name[32];
    snprintf(name, sizeof(name), "%s%s", prefix, suffix);
    char output[512] = {0};
    int status = list_table(output, sizeof(output), tool, type, name);
    if (status != 0) {
        if (strlen(output) == sizeof(output)-1) return false;
        if (!strcmp(tool, IPT6) && missing_ip6_table(status, output, type)) return true;
        return status == 1 && strstr(output, "No chain/target/match by that name");
    }
    run(tool, "-w", "2", "-t", type, "-D", hook, "-j", name);
    return run(tool, "-w", "2", "-t", type, "-F", name) &&
           run(tool, "-w", "2", "-t", type, "-X", name);
}

bool remove_chains(const char *suffix) {
    bool clean = true;
    for (int i = 0; i < 2; ++i) {
        if (i && !cfg.ipv6) break;
        const char *tool = i ? IPT6 : IPT;
        if (!i || cfg.ip6.nat)
            clean &= chain_remove(tool, "nat", "PREROUTING", suffix);
        if (!i || cfg.ip6.filter)
            clean &= chain_remove(tool, "filter", "FORWARD", suffix);
    }
    return clean;
}

bool client_rule(bool add, bool v6, const char *iface) {
    return run(IP, v6 ? "-6" : "-4", "rule", add ? "add" : "del",
               "pref", CLIENT_PRIORITY, "iif", iface, "table", table);
}

static bool empty_table(const char *family, const char *id) {
    char output[64] = {0};
    int rc = execute(output, sizeof(output), NULL,
                     (const char *const[]){IP, family, "route", "show", "table", id, NULL});
    // iproute2 returns 2 when the kernel has not allocated the FIB table yet.
    return (rc == 0 || rc == 2) && !output[0];
}

static bool run_batch(const char *family, const char *batch) {
    return !execute(NULL, 0, batch, (const char *const[]){IP, family, "-force", "-batch", "-", NULL});
}

// Android 12's ip rule flush does not apply selectors. Delete only our own
// priorities and table IDs, including detached iif rules after a link vanishes.
static bool remove_rules(const char *family, const char *id, bool returning) {
    bool dns = !strcmp(id, dns_table);
    size_t cap = (MAX_RANGES + 8) * (dns ? 4 * 192 : 128);
    char *rules = malloc(cap);
    if (!rules) return false;
    const char *const list[] = {IP, family, "rule", "list", "table", id, NULL};
    bool clean = execute(rules, cap, NULL, list) == 0 && strlen(rules) < cap - 1;
    size_t used = 0;
    char *line, *rest = rules;
    char batch[8192];
    while (clean && (line = strsep(&rest, "\n"))) {
        char priority[12], target[16];
        char *lookup = strstr(line, "lookup ");
        if (!lookup || sscanf(line, "%11[0-9]:", priority) != 1 ||
            sscanf(lookup, "lookup %15s", target) != 1 || strcmp(target, id)) continue;
        if (dns ? (strcmp(priority, PRIORITY(DNS_LOOKUP_PRIORITY)) &&
                   strcmp(priority, PRIORITY(DNS_RETRY_PRIORITY))) :
            returning ? strcmp(priority, RETURN_PRIORITY) :
            (strcmp(priority, LOCAL_PRIORITY) && strcmp(priority, CLIENT_PRIORITY) &&
             strcmp(priority, PORTAL_PRIORITY))) continue;
        used += snprintf(batch + used, sizeof(batch)-used, "rule del pref %s table %s\n", priority, id);
        if (sizeof(batch) - used < 64) {
            clean = run_batch(family, batch);
            used = 0;
        }
    }
    if (clean && used) clean = run_batch(family, batch);
    // A partial deletion must never clear the journal.
    if (clean) clean = execute(rules, cap, NULL, list) == 0 && !rules[0];
    free(rules);
    return clean;
}

static bool remove_owned(struct ip6_tables ip6, bool with_dns) {
    bool clean = true;
    // Withdraw the retry policy before its alternative IPv4 path disappears.
    if (with_dns) for (int i = 1; i >= 0; --i) {
        const char *family = families[i];
        clean &= remove_rules(family, dns_table, false);
        if (!empty_table(family, dns_table))
            clean &= run(IP, family, "route", "flush", "table", dns_table) && empty_table(family, dns_table);
    }
    for (int i = 0; i < 2; ++i) {
        const char *family = families[i];
        const char *tool = i ? IPT6 : IPT;
        clean &= remove_rules(family, table, false);
        clean &= remove_rules(family, replies, true);
        if (!i || ip6.nat) {
            clean &= chain_remove(tool, "nat", "OUTPUT", "D");
            clean &= chain_remove(tool, "nat", "PREROUTING", "W");
            clean &= chain_remove(tool, "nat", "PREROUTING", "U");
        }
        if (!i || ip6.filter) {
            clean &= chain_remove(tool, "filter", "FORWARD", "W");
            clean &= chain_remove(tool, "filter", "FORWARD", "U");
        }
        for (int r = 0; r < 2; ++r) {
            const char *id = r ? replies : table;
            if (!empty_table(family, id))
                clean &= run(IP, family, "route", "flush", "table", id) && empty_table(family, id);
        }
    }
    return clean;
}

bool cleanup_network(void) {
    if (!owned) return true;
    if (remove_owned(cfg.ip6, dns_owned) && !unlink("active")) {
        owned = false;
        return true;
    }
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "Routing cleanup incomplete");
#endif
    return false;
}

static bool reserved_priority(const char *rules) {
    while (*rules) {
        char priority[12];
        if (sscanf(rules, "%11[0-9]:", priority) == 1 &&
            (!strcmp(priority, PORTAL_PRIORITY) || !strcmp(priority, LOCAL_PRIORITY) ||
             !strcmp(priority, CLIENT_PRIORITY) || !strcmp(priority, RETURN_PRIORITY) ||
             (dns_owned && (!strcmp(priority, PRIORITY(DNS_LOOKUP_PRIORITY)) ||
                            !strcmp(priority, PRIORITY(DNS_RETRY_PRIORITY)))))) return true;
        rules += strcspn(rules, "\n");
        if (*rules) ++rules;
    }
    return false;
}

// Keep the one-byte journal prefix and boot ID compatible with legacy 4/6 markers.
// Never use a new session's table selection to clean up a previous session.
static char journal_mode(struct ip6_tables ip6) {
    if (ip6.nat) return ip6.filter ? '6' : 'N';
    return ip6.filter ? 'F' : '4';
}

// Kernel rules and tc filters do not survive a reboot. The global setting does.
static bool recover_previous(const char *boot) {
    char previous[38] = {0};
    int marker = open("active", O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (marker < 0 && errno != ENOENT) return false;
    if (marker >= 0) {
        ssize_t n = read(marker, previous, sizeof(previous)-1);
        close(marker);
        // The high bit records that the additional DNS table passed conflict checks.
        bool with_dns = (previous[0] & 0x80) != 0;
        previous[0] &= 0x7f;
        if ((n != 1 && n != 37) || !previous[0] || !strchr("46NF", previous[0])) return false;
        if (n == 37 && *boot && strcmp(previous+1, boot)) {
            unlink("tc-wifi");
            unlink("tc-usb");
        } else {
            struct ip6_tables ip6 = {
                .nat = previous[0] == '6' || previous[0] == 'N',
                .filter = previous[0] == '6' || previous[0] == 'F',
            };
            if (!remove_owned(ip6, with_dns)) return false;
        }
        if (unlink("active")) return false;
    }
    recover_sharing();
    return true;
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
    dns_id = 1000000000U + uid;
    snprintf(dns_table, sizeof(dns_table), "%u", dns_id);
    dns_owned = cfg.dns && cfg.count;
    if (dns_owned && (!strcmp(table, dns_table) || !strcmp(replies, dns_table))) goto conflict;
    char boot[37] = {0};
    int bootfd = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
    if (bootfd >= 0) {
        if (read(bootfd, boot, 36) != 36) boot[0] = 0;
        close(bootfd);
    }
    if (!recover_previous(boot)) return false;

    for (int i = 0; i < 2; ++i) {
        char output[65536];
        if (!capture(output, IP, families[i], "rule", "list") ||
            strlen(output) == sizeof(output)-1) return false;
        if (reserved_priority(output)) goto conflict;
        const char *ids[] = {table, replies, dns_table};
        for (int r = 0; r < (dns_owned ? 3 : 2); ++r) {
            const char *id = ids[r];
            if (!capture(output, IP, families[i], "rule", "list", "table", id)) return false;
            if (output[0] || !empty_table(families[i], id)) goto conflict;
        }
    }
    if (!check_firewall()) return false;
    int marker = open("active-new", O_CREAT | O_TRUNC | O_WRONLY | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (marker < 0) return false;
    char mode = journal_mode(cfg.ip6);
    if (dns_owned) mode |= 0x80;
    bool saved = send_full(marker, &mode, 1) &&
                 send_full(marker, boot, strlen(boot)) && !fsync(marker);
    close(marker);
    if (!saved || rename("active-new", "active")) return false;
    owned = true;
    return true;
conflict:
    route_conflict = true;
    return false;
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
    // Without NAT only DNS that reaches the TUN listener can be intercepted.
    if (!cfg.dns || !cfg.count || (v6 && (!cfg.ipv6 || !cfg.ip6.nat))) return true;
    // Two rules per interval, including 10-digit UIDs and the IPv6 destination.
    size_t size = 512 + cfg.count * 2 * 160;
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

static bool activate_dns(bool v6, bool *ready) {
    const char *family = families[v6];
    enum dns_result result = install_dns_rules(v6, dns_id);
    if (result == DNS_ERROR) return false;
    if (result == DNS_LEGACY) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "IPv%d DNS port routing unavailable", v6 ? 6 : 4);
#endif
        return remove_rules(family, dns_table, false);
    }
    // With IPv6 disabled the lookup table stays empty. Its verified selectors
    // still let us request fallback for scoped DNS without routing IPv6 data.
    if (!v6 || cfg.ipv6) {
        if (!run(IP, family, "route", "add", "default", "dev", TUN_NAME, "table", dns_table))
            return false;
    }
    *ready = true;
    return true;
}

bool update_dns_retry(const char *iface) {
    if (!dns_v4 || !dns_v6 || !strcmp(iface, retry_iface)) return true;
    if (*retry_iface && !set_dns_retry(dns_id, retry_iface, false)) return false;
    if (*iface && !set_dns_retry(dns_id, iface, true)) return false;
    strcpy(retry_iface, iface);
    return true;
}

bool activate_routes(void) {
    dns_v4 = dns_v6 = false;
    retry_iface[0] = 0;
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
    return !dns_owned || (activate_dns(false, &dns_v4) && activate_dns(true, &dns_v6));
}
