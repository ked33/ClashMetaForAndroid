// Host tests use the production policy generators. No Android commands or root access.
#include <assert.h>
#include "../../main/cpp/root/dns.c"

// Exercise the real message encoder/decoder, but never open a routing socket.
static enum dns_result mock_install(bool v6, uint32_t id);
static bool mock_retry(uint32_t id, const char *iface, bool enable);
#define install_dns_rules mock_install
#define set_dns_retry mock_retry
#include "../../main/cpp/root/network.c"
#include "../../main/cpp/root/sharing.c"

struct config cfg;
static unsigned remaining, batches, wifi_changes, usb_rules;
static bool fail_delete, fail_usb_v6, fail_usb_pause;
static unsigned dual_stack, v6_only;
static bool fail_usb_filter, fail_usb_nat;
enum { WIFI_CHAIN = 1, USB_CHAIN = 2, DNS_CHAIN = 4 };
static struct table_mock {
    int status;
    const char *diagnostic;
    unsigned probes, cleanup, writes;
    unsigned chains, hooks;
} nat6, filter6, nat4, filter4;
static const char *no_nat =
    "ip6tables v1.8.7 (legacy): can't initialize ip6tables table `nat': "
    "Table does not exist (do you need to insmod?)\n"
    "Perhaps ip6tables or your kernel needs to be upgraded.\n";
static const char *no_filter =
    "ip6tables: can't initialize ip6tables table `filter': Table does not exist\n";
static const char *tethered, *offload, *setting;
static char states[3], policy[2048];
static size_t dns_size;
static enum dns_result support[2];
static unsigned lookups[2], retries;
static bool defaults[2];
static char retry_link[IFNAMSIZ];

static enum dns_result mock_install(bool v6, uint32_t id) {
    assert(id == dns_id && cfg.dns && cfg.count && !defaults[v6] && !lookups[v6]);
    // A legacy kernel can ACK the first rule after discarding its selectors.
    lookups[v6] = support[v6] == DNS_READY ? 2 * cfg.count : 1;
    return support[v6];
}

static bool mock_retry(uint32_t id, const char *iface, bool enable) {
    assert(id == dns_id && defaults[0] && lookups[1]);
    if (enable) {
        assert(!retries);
        strcpy(retry_link, iface);
        retries = cfg.count * 2;
    } else {
        assert(retries && !strcmp(iface, retry_link));
        retries = 0;
    }
    return true;
}

static const char *both =
    "  wlan0 - AvailableState - lastError = 0\n"
    "  wlan1 - TetheredState - lastError = 0\n"
    "  rndis0 - TetheredState - lastError = 0\n";

int link_index(const char *name) {
    return !strcmp(name, "wlan1") ? 10 : !strcmp(name, "rndis0") ? 11 : 0;
}

bool pause_offload(const char *iface, int type) {
    assert(link_index(iface) == type + 10);
    return !type || !fail_usb_pause;
}

bool resume_offload(int type) { (void)type; return true; }

bool send_full(int fd, const void *data, size_t len) {
    if (fd == -1) {
        assert(len == 2);
        memcpy(states, data, len);
        return true;
    }
    return write(fd, data, len) == (ssize_t)len;
}

static struct table_mock *mock_table(bool v6, const char *type) {
    assert(!strcmp(type, "nat") || !strcmp(type, "filter"));
    if (!strcmp(type, "nat")) return v6 ? &nat6 : &nat4;
    return v6 ? &filter6 : &filter4;
}

static unsigned chain_bit(const char *name) {
    size_t n = strlen(prefix);
    assert(!strncmp(name, prefix, n) && strlen(name) == n + 1);
    if (name[n] == 'D') return DNS_CHAIN;
    if (name[n] == 'W') return WIFI_CHAIN;
    assert(name[n] == 'U');
    return USB_CHAIN;
}

int list_table(char *out, size_t cap, const char *tool, const char *type, const char *chain) {
    assert(!strcmp(tool, IPT6) || !strcmp(tool, IPT));
    struct table_mock *mock = mock_table(!strcmp(tool, IPT6), type);
    if (chain) ++mock->cleanup;
    else ++mock->probes;
    if (mock->status || mock->diagnostic) {
        snprintf(out, cap, "%s", mock->diagnostic ? mock->diagnostic : "");
        return mock->status;
    }
    if (chain && !(mock->chains & chain_bit(chain))) {
        snprintf(out, cap, "ip6tables: No chain/target/match by that name.\n");
        return 1;
    }
    if (chain) snprintf(out, cap, "-N %s\n", chain);
    else snprintf(out, cap, "-P OUTPUT ACCEPT\n");
    return 0;
}

static int delete_chain_rule(const char *const argv[]) {
    struct table_mock *mock = mock_table(!strcmp(argv[0], IPT6), argv[4]);
    bool unlink_hook = !strcmp(argv[5], "-D");
    unsigned bit = chain_bit(argv[unlink_hook ? 8 : 6]);
    assert(!mock->status && (mock->chains & bit));
    if (unlink_hook) {
        const char *hook = bit == DNS_CHAIN ? "OUTPUT" :
            !strcmp(argv[4], "nat") ? "PREROUTING" : "FORWARD";
        assert(!strcmp(argv[6], hook) && !strcmp(argv[7], "-j"));
        if (!(mock->hooks & bit)) return 1;
        mock->hooks &= ~bit;
    } else if (!strcmp(argv[5], "-X")) {
        assert(!(mock->hooks & bit));
        mock->chains &= ~bit;
    } else assert(!strcmp(argv[5], "-F"));
    return 0;
}

int execute(char *out, size_t cap, const char *input, const char *const argv[]) {
    if (!strcmp(argv[0], SETTINGS)) {
        if (!strcmp(argv[1], "get")) snprintf(out, cap, "%s\n", setting);
        else if (!strcmp(argv[1], "delete")) setting = "null";
        else setting = !strcmp(argv[4], "1") ? "1" : "0";
        return 0;
    }
    if (!strcmp(argv[0], DUMPSYS)) {
        snprintf(out, cap, "tetherableWifiRegexs: [wlan\\d, softap\\d, ap_br_wlan\\d, ap_br_softap\\d]\n"
            "tetherableUsbRegexs: [usb\\d, rndis\\d]\nTether state:\n%s"
            "Upstream wanted: true\nHardware offload:\n  %s\n", tethered, offload);
        return 0;
    }
    if (strstr(argv[0], "tables-restore")) {
        assert(strstr(input, "\nCOMMIT\n"));
        bool v6 = strstr(argv[0], "ip6tables") != NULL;
        char type[16], name[32];
        assert(sscanf(input, "*%15s\n:%31s", type, name) == 2);
        bool nat = !strcmp(type, "nat");
        struct table_mock *mock = mock_table(v6, type);
        unsigned bit = chain_bit(name);
        assert(!mock->status && !(mock->chains & bit));
        ++mock->writes;
        if (nat) {
            assert(strstr(input, "-p tcp --dport 53") && strstr(input, "-p udp --dport 53"));
            assert(strstr(input, v6 ? DNS6 : DNS4));
            assert(strstr(input, bit == DNS_CHAIN ? "-I OUTPUT 1" : "-I PREROUTING 1"));
            if (v6 && fail_usb_nat && bit == USB_CHAIN) return 1;
        } else {
            assert(strstr(input, "-I FORWARD 1"));
            if (v6 && fail_usb_filter && strstr(input, "rndis0")) return 1;
        }
        mock->chains |= bit;
        mock->hooks |= bit;
        if (strstr(input, "-I OUTPUT")) dns_size = strlen(input);
        return 0;
    }
    if (!strcmp(argv[0], IPT) || !strcmp(argv[0], IPT6)) return delete_chain_rule(argv);
    assert(!strcmp(argv[0], IP));
    bool v6 = !strcmp(argv[1], "-6");
    if (input && !strcmp(argv[2], "-force") && strstr(input, "table 1000010000")) {
        if (fail_delete) return 1;
        while (*input) {
            unsigned pref;
            int used = 0;
            assert(sscanf(input, "rule del pref %u table 1000010000\n%n", &pref, &used) == 1 && used);
            if (pref == DNS_RETRY_PRIORITY) {
                assert(v6 && retries && defaults[0]);
                --retries;
            } else {
                assert(pref == DNS_LOOKUP_PRIORITY && lookups[v6]);
                --lookups[v6];
            }
            input += used;
        }
        return 0;
    }
    if (!input && (!strcmp(argv[2], "route") || !strcmp(argv[2], "rule")) &&
        argv[4] && !strcmp(argv[4], "table") && !strcmp(argv[5], "1000010000")) {
        if (!strcmp(argv[3], "list")) {
            size_t n = 0;
            out[0] = 0;
            if (v6) for (unsigned i = 0; i < retries; i++)
                n += snprintf(out+n, cap-n, "14558: from all to fe80::/10 oif wlan0 lookup 1000010000 unreachable\n");
            for (unsigned i = 0; i < lookups[v6]; i++)
                n += snprintf(out+n, cap-n, "14559: from all iif lo lookup 1000010000\n");
        } else if (!strcmp(argv[3], "show")) {
            snprintf(out, cap, "%s", defaults[v6] ? "default dev cmfa0\n" : "");
        } else {
            assert(!strcmp(argv[3], "flush") && defaults[v6]);
            defaults[v6] = false;
        }
        return 0;
    }
    if (!input && !strcmp(argv[2], "route") && !strcmp(argv[3], "add") && !strcmp(argv[4], "default")) {
        assert(!strcmp(argv[6], TUN_NAME) && !strcmp(argv[8], dns_table));
        assert(support[v6] == DNS_READY && lookups[v6] == 2 * cfg.count);
        defaults[v6] = true;
        return 0;
    }
    if (!strcmp(argv[1], "-o")) {
        int idx = link_index(argv[5]);
        assert(idx);
        unsigned bit = 1U << (idx - 10);
        size_t n = 0;
        if (!(v6_only & bit))
            n = snprintf(out, cap, "%d: %s inet 192.168.%d.1/24 scope global\n", idx, argv[5], idx);
        n += snprintf(out+n, cap-n, "%d: %s inet6 fe80::1/64 scope link\n", idx, argv[5]);
        if ((dual_stack | v6_only) & bit)
            snprintf(out+n, cap-n, "%d: %s inet6 2001:db8:%d::1/64 scope global\n", idx, argv[5], idx);
    } else if (input && !strcmp(argv[2], "-force")) {
        ++batches;
        if (fail_delete) return 1;
        const char *command = "rule del pref 14561 table 650000\n";
        while (*input) {
            assert(!strncmp(input, command, strlen(command)) && remaining);
            --remaining;
            input += strlen(command);
        }
    } else if (input) {
        snprintf(policy, sizeof(policy), "%s", input);
    } else if (!strcmp(argv[3], "list")) {
        size_t used = 0;
        out[0] = 0;
        for (unsigned i = 0; i < remaining; ++i) {
            used += snprintf(out+used, cap-used,
                "14561:\tfrom all iif lo uidrange %u-%u lookup 650000\n", i*2, i*2);
            assert(used < cap);
        }
    } else if (!strcmp(argv[3], "show")) {
        assert(!strcmp(argv[2], "route"));
        out[0] = 0;
    } else if (!strcmp(argv[2], "rule")) {
        bool add = !strcmp(argv[3], "add");
        if (!strcmp(argv[7], "wlan1")) ++wifi_changes;
        else {
            assert(!strcmp(argv[7], "rndis0"));
            if (add && fail_usb_v6 && !strcmp(argv[1], "-6")) return 1;
            if (add) ++usb_rules;
            else { assert(usb_rules); --usb_rules; }
        }
    } else {
        assert(!strcmp(argv[2], "route"));
        assert(!strcmp(argv[4], "192.168.10.0/24") || !strcmp(argv[4], "192.168.11.0/24") ||
               !strcmp(argv[4], "2001:db8:10::/64") || !strcmp(argv[4], "2001:db8:11::/64"));
    }
    return 0;
}

static void expect(int mask, const char *expected) {
    assert(update_sharing(-1, mask));
    assert(!strcmp(states, expected));
}

static void write_marker(uint8_t mode) {
    int marker = open("active", O_CREAT | O_EXCL | O_WRONLY, 0600);
    assert(marker >= 0 && send_full(marker, &mode, 1));
    close(marker);
}

static void expect_clean(void) {
    assert(!nat4.chains && !filter4.chains && !nat6.chains && !filter6.chains);
    assert(!installed_rules[0] && !installed_rules[1] && !usb_rules);
    assert(!installed_routes[0] && !installed_routes[1]);
    assert(!lookups[0] && !lookups[1] && !defaults[0] && !defaults[1] && !retries);
}

static void test_dns_messages(void) {
    struct dns_rule msg, reply;
    for (int i = 0; i < 3; i++) {
        const char *iface = i == 2 ? "wlan0" : NULL;
        make_rule(&msg, 1, 1000010000, i != 0, cfg.uid[0], IPPROTO_UDP, iface, true);
        assert(msg.rule.family == (i ? AF_INET6 : AF_INET));
        assert(msg.rule.action == (iface ? FR_ACT_UNREACHABLE : FR_ACT_TO_TBL));
        reply = msg;
        assert(matches_dns_rule(&msg, &reply.header));
        // Older kernels omit unknown attributes in their echo. Never publish a
        // default route if any of the UID/protocol/port selectors is lost.
        unsigned checked = 0;
        int len = NLMSG_PAYLOAD(&reply.header, sizeof(reply.rule));
        for (struct rtattr *a = (void *)reply.attrs; RTA_OK(a, len); a = RTA_NEXT(a, len)) {
            if (a->rta_type == FRA_DPORT_RANGE) {
                struct fib_rule_port_range *p = RTA_DATA(a);
                assert(p->start == 53 && p->end == 53);
                checked |= 1;
            } else if (a->rta_type == FRA_IP_PROTO) {
                assert(*(uint8_t *)RTA_DATA(a) == IPPROTO_UDP);
                checked |= 2;
            } else if (a->rta_type == FRA_UID_RANGE) {
                assert(!memcmp(RTA_DATA(a), &cfg.uid[0], sizeof(cfg.uid[0])));
                checked |= 4;
            } else if (a->rta_type == FRA_OIFNAME) {
                assert(iface && !strcmp(RTA_DATA(a), iface));
                checked |= 8;
            }
            int type = a->rta_type;
            a->rta_type = FRA_UNSPEC;
            assert(!matches_dns_rule(&msg, &reply.header));
            a->rta_type = type;
        }
        assert(checked == (iface ? 15 : 7));
        reply.header.nlmsg_len -= RTA_ALIGNTO;
        assert(!matches_dns_rule(&msg, &reply.header));
    }
}

static void test_dns_routes(void) {
    dns_id = 1000010000;
    strcpy(dns_table, "1000010000");
    dns_owned = true;
    assert(reserved_priority("14558: from all unreachable\n"));
    assert(reserved_priority("14559: from all lookup other\n"));
    cfg.ipv6 = cfg.dns = true;
    cfg.ip6 = (struct ip6_tables){0};
    support[0] = support[1] = DNS_READY;
    write_marker('4' | 0x80);
    assert(activate_routes() && defaults[0] && defaults[1]);
    assert(update_dns_retry("wlan0") && retries == 2);
    assert(update_dns_retry("wlan0") && update_dns_retry("rmnet0"));
    assert(retries == 2 && !strcmp(retry_link, "rmnet0"));
    assert(update_dns_retry("") && !retries);
    assert(update_dns_retry("wlan0"));

    // Simulate a crash followed by a new session with hijacking disabled.
    cfg.dns = dns_owned = false;
    assert(!reserved_priority("14558: from all unreachable\n"));
    assert(recover_previous("") && access("active", F_OK));
    assert(activate_routes());
    assert(update_dns_retry("wlan0"));
    expect_clean();

    cfg.dns = dns_owned = owned = true;
    cfg.ipv6 = false;
    write_marker('4' | 0x80);
    assert(activate_routes() && defaults[0] && !defaults[1]);
    assert(update_dns_retry("wlan0") && retries == 2);
    assert(cleanup_network());
    expect_clean();

    cfg.ipv6 = true;
    for (int v6 = 0; v6 < 2; v6++) {
        owned = true;
        write_marker('4' | 0x80);
        support[v6] = DNS_LEGACY;
        assert(activate_routes() && !lookups[v6] && !defaults[v6] && defaults[!v6]);
        assert(update_dns_retry("wlan0") && !retries);
        assert(cleanup_network());
        expect_clean();
        support[v6] = DNS_READY;
    }
    owned = true;
    write_marker('4' | 0x80);
    support[1] = DNS_ERROR;
    assert(!activate_routes() && defaults[0] && !defaults[1]);
    fail_delete = true;
    assert(!cleanup_network() && !access("active", F_OK));
    fail_delete = false;
    assert(cleanup_network());
    expect_clean();
    dns_owned = false;
}

static void test_probes(void) {
    cfg.ipv6 = false;
    assert(check_firewall() && !nat6.probes && !filter6.probes);
    cfg.ipv6 = true;
    cfg.dns = false;
    assert(check_firewall() && !nat6.probes && cfg.ip6.filter);
    cfg.dns = true;
    nat6 = (struct table_mock){.status = 1, .diagnostic = "Permission denied"};
    assert(!check_firewall());
    nat6 = (struct table_mock){.status = 3, .diagnostic = "Module is wrong version"};
    assert(!check_firewall());
    nat6 = (struct table_mock){.status = 4, .diagnostic = "xtables lock"};
    assert(!check_firewall());
    nat6 = (struct table_mock){.status = 127};
    assert(!check_firewall());
    nat6 = (struct table_mock){.status = 3, .diagnostic = no_filter};
    assert(!check_firewall());
    nat6 = (struct table_mock){.status = 4, .diagnostic = no_nat};
    assert(!check_firewall());
    filter6 = (struct table_mock){.status = 3, .diagnostic = "Permission denied"};
    nat6 = (struct table_mock){.status = 3, .diagnostic = no_nat};
    assert(!check_firewall());
    filter6 = (struct table_mock){0};
    nat6 = (struct table_mock){.diagnostic = "-N CMFA2147483647D\n"};
    assert(!check_firewall() && route_conflict);
    route_conflict = false;
    nat6 = (struct table_mock){.status = 1, .diagnostic = no_nat};
    assert(check_firewall() && !cfg.ip6.nat && cfg.ip6.filter);
    nat6 = (struct table_mock){0};
    assert(check_firewall() && cfg.ip6.nat && cfg.ip6.filter);
}

static void test_ipv6_sharing(void) {
    dual_stack = 3;
    nat6 = (struct table_mock){.status = 3, .diagnostic = no_nat};
    filter6 = (struct table_mock){0};
    nat4 = (struct table_mock){0};
    assert(check_firewall() && journal_mode(cfg.ip6) == 'F');
    write_marker(journal_mode(cfg.ip6));
    owned = true;
    assert(activate_routes() && strstr(policy, "uidrange") && strstr(policy, DNS6));
    assert(nat4.writes == 1 && !nat6.writes);
    expect(3, "22");
    assert(filter6.writes == 2 && !nat6.writes && nat4.writes == 3);
    assert(installed_routes[0] == 3 && installed_routes[1] == 3);
    expect(1, "20");
    fail_usb_filter = true;
    expect(3, "23");
    assert(!usb_rules && !installed_routes[1] && installed_rules[0] == 3);
    assert(filter6.chains == WIFI_CHAIN && filter4.chains == WIFI_CHAIN);
    assert(nat4.chains == (WIFI_CHAIN | DNS_CHAIN));
    fail_usb_filter = false;
    expect(3, "22");
    // Prefix withdrawal and reappearance must update USB without disrupting Wi-Fi.
    unsigned changes = wifi_changes;
    dual_stack = 1;
    expect(3, "22");
    assert(filter6.chains == WIFI_CHAIN && installed_routes[1] == 1);
    dual_stack = 3;
    expect(3, "22");
    assert(filter6.chains == (WIFI_CHAIN | USB_CHAIN) && installed_routes[1] == 3);
    assert(wifi_changes == changes);
    assert(stop_sharing() && nat4.chains == DNS_CHAIN);
    assert(cleanup_network() && access("active", F_OK));
    assert(nat6.probes == 1 && !nat6.cleanup && !nat6.writes && filter6.cleanup);
    expect_clean();

    // A missing filter must not break an unrelated IPv4-only interface.
    filter6 = (struct table_mock){.status = 3, .diagnostic = no_filter};
    assert(check_firewall() && journal_mode(cfg.ip6) == '4');
    dual_stack = 0;
    expect(3, "22");
    dual_stack = 2;
    expect(3, "23");
    assert(!usb_rules && !installed_routes[1] && installed_rules[0] == 3);
    dual_stack = 3;
    expect(3, "33");
    assert(!filter6.writes && !filter6.cleanup && !installed_rules[0]);
    dual_stack = 0;
    expect(3, "22");
    expect(0, "00");
    expect_clean();

    nat6 = (struct table_mock){0};
    assert(check_firewall() && journal_mode(cfg.ip6) == 'N');
    filter6 = (struct table_mock){0};
    assert(check_firewall() && journal_mode(cfg.ip6) == '6');
    dual_stack = 1;
    v6_only = 2;
    fail_usb_nat = true;
    expect(3, "23");
    assert(filter6.chains == WIFI_CHAIN && nat6.chains == WIFI_CHAIN && !usb_rules);
    fail_usb_nat = false;
    expect(3, "22");
    assert(nat6.chains == (WIFI_CHAIN | USB_CHAIN) && filter6.chains == nat6.chains);
    assert(nat4.chains == WIFI_CHAIN && filter4.chains == WIFI_CHAIN);
    expect(0, "00");
    expect_clean();
    v6_only = 0;
    dual_stack = 3;
    cfg.dns = false;
    unsigned v4_writes = nat4.writes;
    nat6 = (struct table_mock){.status = 4, .diagnostic = "xtables lock"};
    assert(check_firewall() && activate_routes());
    expect(3, "22");
    assert(nat4.writes == v4_writes && filter6.chains == (WIFI_CHAIN | USB_CHAIN));
    expect(0, "00");
    assert(!nat6.probes && !nat6.cleanup && !nat6.writes);
    expect_clean();
    cfg.ipv6 = false;
    filter6 = (struct table_mock){.status = 127};
    assert(check_firewall() && activate_routes() && !strstr(policy, DNS6));
    expect(3, "22");
    assert(installed_routes[0] == 1 && installed_rules[0] == 3);
    expect(0, "00");
    assert(!filter6.probes && !filter6.cleanup && !filter6.writes);
    expect_clean();
    nat6 = filter6 = (struct table_mock){0};
    cfg.ipv6 = cfg.dns = true;
    dual_stack = 0;
    assert(check_firewall());
}

static void test_recovery(void) {
    write_marker('F');
    cfg.ipv6 = false;
    nat6 = (struct table_mock){0};
    filter6 = (struct table_mock){.status = 1, .diagnostic = "Permission denied",
                                 .chains = USB_CHAIN, .hooks = USB_CHAIN};
    assert(check_firewall() && !nat6.probes && !filter6.probes);
    assert(!recover_previous("") && !access("active", F_OK));
    assert(filter6.chains == USB_CHAIN);
    filter6.status = 0;
    filter6.diagnostic = NULL;
    assert(recover_previous("") && access("active", F_OK));
    assert(!nat6.cleanup && filter6.cleanup == 4);
    expect_clean();
    write_marker('N');
    nat6.chains = nat6.hooks = DNS_CHAIN;
    assert(recover_previous("") && nat6.cleanup == 3 && filter6.cleanup == 4);
    expect_clean();
    // An older version wrote '6' even when the IPv6 NAT table was missing.
    write_marker('6');
    nat6 = (struct table_mock){.status = 3, .diagnostic = no_nat};
    filter6.chains = filter6.hooks = WIFI_CHAIN;
    assert(recover_previous("") && nat6.cleanup && !nat6.writes && filter6.cleanup == 6);
    expect_clean();
}

int main(void) {
    assert(match_pattern("ap_br_wlan\\d", "ap_br_wlan0"));
    assert(!match_pattern("wlan\\d", "wlan0extra"));
    assert(matches("wifi: [foo, (?:wlan|ap)\\d{1,2}]", "wifi: ", "wlan12"));
    assert(!matches("wifi: [wlan\\d]", "wifi: ", "wland"));
    assert(reserved_priority("0: from all lookup local\n14560: from all lookup other\n"));
    assert(!reserved_priority("0: from all lookup local\n145610: from all lookup other\n"));
    strcpy(prefix, "CMFA2147483647");
    strcpy(table, "650000");
    strcpy(replies, "650001");
    assert(add_routes(true));
    assert(strstr(policy, "throw fc00::/7") && strstr(policy, "throw fe80::/10"));
    assert(strstr(policy, "unreachable default") && !strstr(policy, TUN_NAME));
    cfg.ipv6 = cfg.bypass = cfg.dns = true;
    test_probes();
    assert(add_routes(false));
    assert(strstr(policy, "throw 192.168.0.0/16") && strstr(policy, DNS4 " dev " TUN_NAME));
    assert(add_routes(true));
    assert(strstr(policy, DNS6 " dev " TUN_NAME) && strstr(policy, "default dev " TUN_NAME));
    cfg.count = MAX_RANGES;
    for (unsigned i = 0; i < cfg.count; ++i)
        cfg.uid[i].first = cfg.uid[i].last = 2000000000U + 2*i;
    assert(dns_output(true) && dns_size > 240 * MAX_RANGES);
    assert(chain_remove(IPT6, "nat", "OUTPUT", "D") && !nat6.chains);
    cfg.count = 1;
    remaining = MAX_RANGES;
    fail_delete = true;
    assert(!remove_rules("-4", table, false) && remaining == MAX_RANGES);
    fail_delete = false;
    assert(remove_rules("-4", table, false) && batches > 2 && !remaining);

    tethered = both;
    offload = "Offload HALs not started";
    setting = "null";
    expect(1, "20");
    assert(wifi_changes == 2 && !usb_rules);
    fail_usb_v6 = true;
    expect(3, "23");
    assert(!usb_rules);
    fail_usb_v6 = false;
    fail_usb_pause = true;
    expect(3, "24");
    assert(!usb_rules);
    fail_usb_pause = false;
    expect(3, "22");
    assert(usb_rules == 2);
    expect(1, "20");
    assert(wifi_changes == 2 && !usb_rules);
    expect(0, "00");
    assert(wifi_changes == 4);
    expect_clean();

    test_ipv6_sharing();

    offload = "Offload HALs started";
    expect(1, "40");
    assert(!strcmp(setting, "1"));
    offload = "Offload disabled";
    expect(1, "40"); // Setting alone does not stop an already active HAL.
    tethered = "";
    expect(1, "10");
    assert(!still_tethered("wlan1", 10, 0));
    tethered = both;
    expect(1, "20");
    expect(0, "00");
    assert(!strcmp(setting, "null"));
    setting = "0";
    assert(pause_hardware());
    recover_sharing();
    assert(!strcmp(setting, "0"));
    assert(pause_hardware());
    setting = "null"; // Preserve a user change made while the helper was running.
    recover_sharing();
    assert(!strcmp(setting, "null") && access(HW_JOURNAL, F_OK));
    assert(pause_hardware());
    int marker = open("active", O_CREAT | O_WRONLY, 0600);
    assert(marker >= 0 && send_full(marker, "400000000-0000-0000-0000-000000000000", 37));
    close(marker);
    // Nothing from the previous kernel should be deleted from the new routing tables.
    assert(recover_previous("10000000-0000-0000-0000-000000000000"));
    assert(!strcmp(setting, "null") && access("active", F_OK));
    test_recovery();
    test_dns_messages();
    test_dns_routes();
    puts("Root route, DNS, sharing and rollback tests passed");
}
