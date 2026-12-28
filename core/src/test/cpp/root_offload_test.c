// Synthetic netlink messages only. These tests never attach a kernel program.
#include <assert.h>
#include "../../main/cpp/root/offload.c"

bool read_full(int fd, void *buf, size_t size) { return read(fd, buf, size) == (ssize_t)size; }
bool send_full(int fd, const void *buf, size_t size) { return write(fd, buf, size) == (ssize_t)size; }
int still_tethered(const char *iface, int index, int type) {
    assert(!strcmp(iface, "wlan1") && index == 12 && type == 0);
    return 0;
}

static bool parse(struct snapshot *snapshot, const char *name, uint32_t flags, uint32_t id) {
    struct { struct nlmsghdr h; struct tcmsg tc; char data[512]; } msg = {
        .h = {.nlmsg_len = NLMSG_LENGTH(sizeof(struct tcmsg)), .nlmsg_type = RTM_NEWTFILTER},
        .tc = {.tcm_parent = INGRESS, .tcm_ifindex = 12, .tcm_handle = 1,
               .tcm_info = (2U << 16) | htons(ETH_P_IP)}
    };
    append(&msg.h, TCA_KIND, "bpf", 4);
    struct rtattr *opts = append(&msg.h, TCA_OPTIONS, NULL, 0);
    append(&msg.h, TCA_BPF_NAME, name, strlen(name)+1);
    append(&msg.h, TCA_BPF_ID, &id, sizeof(id));
    append(&msg.h, TCA_BPF_FLAGS, &flags, sizeof(flags));
    opts->rta_len = (char *)&msg + msg.h.nlmsg_len - (char *)opts;
    return parse_filter(&msg.h, snapshot, "wlan1");
}

int main(void) {
    struct snapshot snapshot = {0};
    const char *ipv4 = "prog_offload_schedcls_tether_upstream4_ether:[*fsobj]";
    assert(!parse(&snapshot, "prog_other_tether_upstream4_ether", TCA_BPF_FLAG_ACT_DIRECT, 42));
    assert(!parse(&snapshot, ipv4, 0, 42));
    assert(!parse(&snapshot, ipv4, TCA_BPF_FLAG_ACT_DIRECT, 0));
    assert(!snapshot.count);
    assert(parse(&snapshot, ipv4, TCA_BPF_FLAG_ACT_DIRECT, 42));
    assert(snapshot.count == 1 && save(0, &snapshot));
    assert(resume_offload(0) && access("tc-wifi", F_OK)); // No longer tethered.
    struct filter *filter = &snapshot.filters[0];
    filter->tc.tcm_info = (1U << 16) | htons(ETH_P_IPV6);
    assert(!known_program(filter));
    strcpy(filter->name, "prog_offload_schedcls_tether_upstream6_rawip:[*fsobj]");
    assert(known_program(filter));
    puts("Root offload identification and stale journal tests passed");
}
