#include "root.h"
#include <android/log.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/if_tun.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

struct config cfg;
static volatile sig_atomic_t interrupted;
static void stop(int sig) { (void)sig; interrupted = 1; }

bool read_full(int fd, void *dst, size_t size) {
    char *p = dst;
    while (size) {
        ssize_t n = read(fd, p, size);
        if (n < 0 && errno == EINTR && !interrupted) continue;
        if (n <= 0) return false;
        p += n;
        size -= n;
    }
    return true;
}

bool send_full(int fd, const void *src, size_t size) {
    const char *p = src;
    while (size) {
        ssize_t n = write(fd, p, size);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        p += n;
        size -= n;
    }
    return true;
}

// Run only the fixed Android tools selected by the helper. No shell or client commands.
static int execute_command(char *out, size_t cap, const char *input, const char *const argv[],
                           bool merge_errors) {
    if ((merge_errors && !out) || (out && (!cap || input))) return -1;
    int pipefd[2];
    if (pipe2(pipefd, O_CLOEXEC)) return -1;
    pid_t pid = fork();
    if (pid == 0) {
        int devnull = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (devnull < 0 || dup2(input ? pipefd[0] : devnull, STDIN_FILENO) < 0 ||
            dup2(out ? pipefd[1] : devnull, STDOUT_FILENO) < 0 ||
            dup2(merge_errors ? pipefd[1] : devnull, STDERR_FILENO) < 0) _exit(127);
        alarm(6);
        execv(argv[0], (char *const *)argv);
        _exit(127);
    }
    close(pipefd[input ? 0 : 1]);
    int fd = pipefd[input ? 1 : 0];
    if (pid < 0) { close(fd); return -1; }
    bool ok = true;
    if (input) ok = send_full(fd, input, strlen(input));
    if (out) {
        size_t used = 0;
        char buf[4096];
        ssize_t n;
        while ((n = read(fd, buf, sizeof(buf))) > 0) {
            size_t take = (size_t)n < cap - 1 - used ? (size_t)n : cap - 1 - used;
            memcpy(out + used, buf, take);
            used += take;
        }
        out[used] = 0;
        ok = n == 0;
    }
    close(fd);
    int status;
    while (waitpid(pid, &status, 0) < 0) if (errno != EINTR) return -1;
    return ok && WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

int execute(char *out, size_t cap, const char *input, const char *const argv[]) {
    return execute_command(out, cap, input, argv, false);
}

// Only table inspection needs stderr. Drain one bounded capture and never log its contents.
int list_table(char *out, size_t cap, const char *tool, const char *type, const char *chain) {
    const char *const args[] = {tool, "-w", "2", "-t", type, "-S", chain, NULL};
    return execute_command(out, cap, NULL, args, true);
}

int create_tun(void) {
    int flags = O_RDWR | O_CLOEXEC | O_NONBLOCK;
    int fd = open("/dev/tun", flags);
    if (fd < 0) fd = open("/dev/net/tun", flags);
    if (fd < 0) return -1;
    struct ifreq req = {.ifr_flags = IFF_TUN | IFF_NO_PI | IFF_TUN_EXCL};
    strcpy(req.ifr_name, TUN_NAME);
    if (ioctl(fd, TUNSETIFF, &req) < 0) {
        route_conflict = errno == EBUSY || errno == EEXIST;
        close(fd);
        return -1;
    }
    return fd;
}

static bool transfer(int socket, int tun) {
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(int))]; } ancillary = {0};
    struct iovec io = {.iov_base = (void *)"T", .iov_len = 1};
    struct msghdr message = {
        .msg_iov = &io, .msg_iovlen = 1,
        .msg_control = ancillary.bytes, .msg_controllen = sizeof(ancillary)
    };
    struct cmsghdr *h = CMSG_FIRSTHDR(&message);
    h->cmsg_level = SOL_SOCKET;
    h->cmsg_type = SCM_RIGHTS;
    h->cmsg_len = CMSG_LEN(sizeof(tun));
    memcpy(CMSG_DATA(h), &tun, sizeof(tun));
    return sendmsg(socket, &message, MSG_NOSIGNAL) == 1;
}

static int connect_app(const char *name, uid_t uid) {
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    size_t len = strlen(name);
    if (len >= sizeof(addr.sun_path) - 1 || strncmp(name, "cmfa-", 5)) return -1;
    memcpy(addr.sun_path + 1, name, len);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct ucred peer;
    socklen_t size = sizeof(peer);
    if (fd < 0 || connect(fd, (struct sockaddr *)&addr, offsetof(struct sockaddr_un, sun_path) + 1 + len) ||
        getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) || peer.uid != uid) {
        if (fd >= 0) close(fd);
        return -1;
    }
    return fd;
}

static bool read_config(int fd, uid_t uid) {
    uint32_t header[2];
    if (!read_full(fd, header, sizeof(header))) return false;
    unsigned flags = ntohl(header[0]);
    cfg.ipv6 = flags & 1;
    cfg.bypass = flags & 2;
    cfg.dns = flags & 4;
    cfg.count = ntohl(header[1]);
    if (flags > 7 || cfg.count > MAX_RANGES ||
        !read_full(fd, cfg.uid, sizeof(cfg.uid[0]) * cfg.count)) return false;
    for (unsigned i = 0; i < cfg.count; ++i) {
        struct uid_range *r = &cfg.uid[i];
        r->first = ntohl(r->first);
        r->last = ntohl(r->last);
        if (r->first > r->last || (r->first <= uid && r->last >= uid) ||
            r->first / 100000 != uid / 100000 || r->last / 100000 != uid / 100000 ||
            (i && cfg.uid[i-1].last >= r->first)) return false;
    }
    return true;
}

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

// Low two bits are the sharing mask. Bit 2 carries the default interface only
// when that link offers an IPv4 resolver alongside scoped IPv6 DNS.
static bool read_policy(int fd, uint8_t *mask, char *iface) {
    if (!read_full(fd, mask, 1) || *mask > 7) return false;
    iface[0] = 0;
    if (*mask & 4) {
        if (!cfg.dns || !cfg.count || !read_full(fd, iface, IFNAMSIZ) || !iface[0] || iface[IFNAMSIZ-1] ||
            !strcmp(iface, "lo") || !strcmp(iface, TUN_NAME)) return false;
        *mask &= 3;
    }
    return true;
}

struct status_icon {
    int fd;
    pid_t pid;
    int status;
};

// The parent owns the only writer. All network descriptors and the writer
// are close-on-exec, so ART only inherits the read end as its standard input.
static void start_status_icon(struct status_icon *icon, const char *const args[]) {
    int lifetime[2];
    if (pipe2(lifetime, O_CLOEXEC)) return;
    pid_t pid = fork();
    if (pid == 0) {
        int devnull = open("/dev/null", O_WRONLY | O_CLOEXEC);
        if (devnull < 0 || dup2(lifetime[0], STDIN_FILENO) < 0 ||
            dup2(devnull, STDOUT_FILENO) < 0 || dup2(devnull, STDERR_FILENO) < 0) _exit(127);
        execv(args[0], (char *const *)args);
        _exit(127);
    }
    close(lifetime[0]);
    if (pid < 0) {
        close(lifetime[1]);
        return;
    }
    icon->pid = pid;
    icon->fd = lifetime[1];
}

static void reap_status_icon(struct status_icon *icon, int timeout_ms) {
    int64_t deadline = now_ms() + timeout_ms;
    while (icon->pid > 0) {
        pid_t result = waitpid(icon->pid, &icon->status, WNOHANG);
        if (result > 0 || (result < 0 && errno != EINTR)) {
            icon->pid = 0;
            break;
        }
        if (now_ms() >= deadline) break;
        usleep(5000);
    }
}

static void serve(int fd, int monitor, uint8_t mask, struct status_icon *icon) {
    struct pollfd fds[] = {{fd, POLLIN, 0}, {monitor, POLLIN, 0}, {icon->fd, 0, 0}};
    int64_t next = 0;
    int retries = 0;
    if (!update_sharing(fd, mask)) return;
    while (!interrupted) {
        int64_t wait = next ? next - now_ms() : -1;
        if (next && wait <= 0) {
            if (!update_sharing(fd, mask)) break;
            next = retries-- > 0 ? now_ms() + 1200 : 0;
            continue;
        }
        if (poll(fds, 3, (int)wait) < 0) break;
        if (fds[2].revents) {
            // A ROM may reject the status-bar API. Keep routing independently.
            __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "Root status icon unavailable");
            fds[2].fd = -1;
            reap_status_icon(icon, 25);
        }
        if (fds[0].revents) {
            char iface[IFNAMSIZ];
            uint8_t updated;
            if (!read_policy(fd, &updated, iface) || !update_dns_retry(iface)) break;
            if (mask != updated) {
                mask = updated;
                if (!update_sharing(fd, mask)) break;
                next = 0;
            }
        }
        if (fds[1].revents && watch_update(monitor) && mask) {
            // Coalesce netd bursts. TetheredState can be published after the link address.
            if (!next || next > now_ms() + 200) next = now_ms() + 200;
            retries = 1;
        }
    }
}

int main(int argc, char **argv) {
    if ((argc != 3 && argc != 5) || geteuid() != 0) return 1;
    char *end;
    unsigned long uid = strtoul(argv[2], &end, 10);
    if (*end || uid < 10000 || uid > INT32_MAX) return 1;
    signal(SIGPIPE, SIG_IGN);
    struct sigaction action = {.sa_handler = stop};
    sigaction(SIGTERM, &action, NULL);
    sigaction(SIGHUP, &action, NULL);
    int fd = connect_app(argv[1], uid);
    int diag = connect_app(argv[1], uid);
    if (fd < 0 || diag < 0) return 1;
    struct timeval timeout = {.tv_sec = 15};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    if (!read_config(fd, uid)) return 1;
    int tun = create_tun();
    if (tun < 0) {
        if (route_conflict) send_full(fd, "C", 1);
        return 1;
    }
    int monitor = watch_links();
    struct status_icon icon = {.fd = -1};
    const char *icon_args[] = {
        "/system/bin/env", argv[3], "/system/bin/app_process", "/system/bin",
        "--nice-name=cmfa-root-status", "com.github.kr328.clash.service.root.RootStatusIcon",
        argc == 5 ? argv[4] : NULL, argv[2], NULL, NULL
    };
    pthread_t thread;
    uint8_t mask;
    char iface[IFNAMSIZ];
    const char *stage = "network preparation";
    if (monitor < 0 || !prepare_network(uid)) {
        if (route_conflict) send_full(fd, "C", 1);
        goto cleanup;
    }
    stage = "TUN transfer";
    if (pthread_create(&thread, NULL, uid_server, &diag) ||
        !transfer(fd, tun) || !read_policy(fd, &mask, iface)) goto cleanup;
    stage = "routing policy";
    if (!activate_routes() || !update_dns_retry(iface) || !send_full(fd, "R", 1)) goto cleanup;
    stage = NULL;
    if (argc == 5 && !strncmp(argv[3], "CLASSPATH=/", 11)) {
        start_status_icon(&icon, icon_args);
        if (icon.fd < 0) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "Cannot start Root status icon");
    }
    serve(fd, monitor, mask, &icon);
    if (icon.fd >= 0) close(icon.fd);
cleanup:
    if (stage) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "Failed during %s", stage);
    if (monitor >= 0) close(monitor);
    bool restored = stop_sharing();
    restored &= cleanup_network();
    close(tun);
    close(fd);
    // Keep the per-UID session lock during removal, but never block network rollback.
    reap_status_icon(&icon, 500);
    if (WIFSIGNALED(icon.status)) {
        // A killed client cannot run its finally block. Retry removal once.
        icon_args[sizeof(icon_args) / sizeof(icon_args[0]) - 2] = "remove";
        if (execute(NULL, 0, NULL, icon_args) != 0)
            __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "Cannot remove Root status icon");
    }
    if (!restored) return 2;
    return stage ? 1 : 0;
}
