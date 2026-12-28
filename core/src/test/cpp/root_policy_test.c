// Host tests use the production policy generators. No Android commands or root access.
#include <assert.h>
#include "../../main/cpp/root/network.c"
#include "../../main/cpp/root/sharing.c"

struct config cfg;
static unsigned remaining, batches, wifi_changes, usb_rules;
static bool fail_delete, fail_usb_v6, fail_usb_pause;
static bool ipv6_nat_available = true, ipv6_filter_available = true;
static const char *tethered, *offload, *setting;
static char states[3], policy[2048];
static size_t dns_size;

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
        if (strstr(input, "-I OUTPUT")) dns_size = strlen(input);
        return 0;
    }
    if (!strcmp(argv[0], IPT)) return 0;
    if (!strcmp(argv[0], IPT6)) {
        if (!strcmp(argv[4], "nat") && !ipv6_nat_available) return 1;
        if (!strcmp(argv[4], "filter") && !ipv6_filter_available) return 1;
        return 0;
    }
    assert(!strcmp(argv[0], IP));
    if (!strcmp(argv[1], "-o")) {
        int idx = link_index(argv[5]);
        assert(idx);
        snprintf(out, cap, "%d: %s inet 192.168.%d.1/24 scope global\n", idx, argv[5], idx);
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
        assert(!strcmp(argv[4], "192.168.10.0/24") || !strcmp(argv[4], "192.168.11.0/24"));
    }
    return 0;
}

static void expect(int mask, const char *expected) {
    assert(update_sharing(-1, mask));
    assert(!strcmp(states, expected));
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
    cfg.ipv6_nat = cfg.ipv6_filter = true;
    assert(add_routes(false));
    assert(strstr(policy, "throw 192.168.0.0/16") && strstr(policy, DNS4 " dev " TUN_NAME));
    assert(add_routes(true));
    assert(strstr(policy, DNS6 " dev " TUN_NAME) && strstr(policy, "default dev " TUN_NAME));
    cfg.count = MAX_RANGES;
    for (unsigned i = 0; i < cfg.count; ++i)
        cfg.uid[i].first = cfg.uid[i].last = 2000000000U + 2*i;
    assert(dns_output(true) && dns_size > 240 * MAX_RANGES);
    ipv6_nat_available = false;
    assert(probe_table(IPT6, "nat") == TABLE_MISSING);
    cfg.ipv6_nat = false;
    dns_size = 0;
    assert(dns_output(true) && dns_size == 0);
    cfg.ipv6_nat = true;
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

    cfg.ipv6_nat = false;
    expect(3, "22");
    cfg.ipv6_nat = true;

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
    puts("Root route, DNS, sharing and rollback tests passed");
}
