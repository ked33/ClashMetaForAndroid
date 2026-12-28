#pragma once

#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>
#include <sys/types.h>
#include <net/if.h>

#define TUN_NAME "cmfa0"
#define MAX_RANGES 4096
#define IP "/system/bin/ip"
#define IPT "/system/bin/iptables"
#define IPT6 "/system/bin/ip6tables"
#define SETTINGS "/system/bin/settings"
#define LOG_TAG "CMFA-Root"
#define DNS4 "172.19.0.2"
#define DNS6 "fdfe:dcba:9876::2"
#define DNS_RETRY_PRIORITY 14558
#define DNS_LOOKUP_PRIORITY 14559

struct uid_range { uint32_t first, last; };
struct ip6_tables { bool nat, filter; };
struct config {
    bool ipv6, bypass, dns;
    struct ip6_tables ip6;
    unsigned count;
    struct uid_range uid[MAX_RANGES];
};
extern struct config cfg;
extern char table[12], replies[12];
extern char prefix[16];
extern bool route_conflict;

bool read_full(int fd, void *dst, size_t size);
bool send_full(int fd, const void *src, size_t size);
int execute(char *out, size_t cap, const char *input, const char *const argv[]);
int list_table(char *out, size_t cap, const char *tool, const char *type, const char *chain);
#define run(...) (execute(NULL, 0, NULL, (const char *const[]){__VA_ARGS__, NULL}) == 0)
#define capture(buf, ...) (execute(buf, sizeof(buf), NULL, (const char *const[]){__VA_ARGS__, NULL}) == 0)
bool restore(bool v6, const char *data);
int create_tun(void);
bool prepare_network(uid_t uid);
bool activate_routes(void);
enum dns_result { DNS_ERROR, DNS_LEGACY, DNS_READY };
enum dns_result install_dns_rules(bool v6, uint32_t id);
bool set_dns_retry(uint32_t id, const char *iface, bool enable);
bool update_dns_retry(const char *iface);
bool cleanup_network(void);
int watch_links(void);
int link_index(const char *iface);
int still_tethered(const char *iface, int index, int type);
bool watch_update(int fd);
bool update_sharing(int fd, int mask);
bool stop_sharing(void);
void recover_sharing(void);
bool pause_offload(const char *iface, int type);
bool resume_offload(int type);
bool client_rule(bool add, bool v6, const char *iface);
bool remove_chains(const char *suffix);
void *uid_server(void *arg);
