// Bounded synthetic packet fixture for an isolated Android network namespace.
//
// Usage:
//   urt_packet_fixture ORIG_NAMESPACE relay IFACE
//   urt_packet_fixture ORIG_NAMESPACE udp-server BIND_IPV4 PORT
//   urt_packet_fixture ORIG_NAMESPACE udp-client SRC_IPV4 DST_IPV4 PORT MESSAGE

#define _GNU_SOURCE

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/if_tun.h>
#include <net/if.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define MAX_PAYLOAD 256U
#define MAX_PACKET 65535U
#define RELAY_TIMEOUT_MS 40000LL
#define SERVER_TIMEOUT_MS 35000LL
#define CLIENT_TIMEOUT_MS 3000LL

static volatile sig_atomic_t g_stop;

static void on_signal(int signo) {
    (void) signo;
    g_stop = 1;
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return -1;
    }
    return (int64_t) ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static int poll_timeout_ms(int64_t deadline_ms) {
    const int64_t now_ms = monotonic_ms();
    int64_t remaining;

    if (now_ms < 0) return 0;
    remaining = deadline_ms - now_ms;
    if (remaining <= 0) return 0;
    if (remaining > 2147483647LL) return 2147483647;
    return (int) remaining;
}

static void close_fd(int *fd) {
    if (*fd >= 0) {
        int result;
        do {
            result = close(*fd);
        } while (result != 0 && errno == EINTR);
        *fd = -1;
    }
}

static int set_nonblocking(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return -1;
    return fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

static int install_signal_handlers(void) {
    struct sigaction action;
    memset(&action, 0, sizeof(action));
    action.sa_handler = on_signal;
    sigemptyset(&action.sa_mask);
    if (sigaction(SIGINT, &action, NULL) != 0) return -1;
    if (sigaction(SIGTERM, &action, NULL) != 0) return -1;
    signal(SIGPIPE, SIG_IGN);
    return 0;
}

static int verify_isolated_namespace(const char *original_namespace) {
    char current_namespace[128];
    ssize_t length;

    if (original_namespace == NULL || *original_namespace == '\0') {
        fprintf(stderr, "original network namespace is required\n");
        return -1;
    }
    length = readlink("/proc/self/ns/net", current_namespace,
                      sizeof(current_namespace) - 1U);
    if (length < 0) {
        fprintf(stderr, "namespace readlink failed: %s\n", strerror(errno));
        return -1;
    }
    current_namespace[length] = '\0';
    if (strcmp(current_namespace, original_namespace) == 0) {
        fprintf(stderr, "refusing to run in original network namespace %s\n",
                original_namespace);
        return -1;
    }
    return 0;
}

static int parse_port(const char *text, uint16_t *port) {
    char *end = NULL;
    unsigned long value;

    if (text == NULL || *text == '\0') return -1;
    errno = 0;
    value = strtoul(text, &end, 10);
    if (errno != 0 || end == text || *end != '\0' || value == 0 || value > 65535UL) {
        return -1;
    }
    *port = (uint16_t) value;
    return 0;
}

static int parse_ipv4(const char *text, struct in_addr *address) {
    if (text == NULL || strcmp(text, "-") == 0) return -1;
    return inet_pton(AF_INET, text, address) == 1 ? 0 : -1;
}

static int open_udp_socket(void) {
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    if (set_nonblocking(fd) != 0) {
        close_fd(&fd);
        return -1;
    }
    return fd;
}

static int bind_udp(int fd, const struct in_addr *address, uint16_t port) {
    struct sockaddr_in local;
    memset(&local, 0, sizeof(local));
    local.sin_family = AF_INET;
    local.sin_addr = *address;
    local.sin_port = htons(port);
    return bind(fd, (const struct sockaddr *) &local, sizeof(local));
}

static int create_tun(const char *requested_name, char *actual_name, size_t actual_size) {
    struct ifreq ifr;
    int fd;

    if (requested_name == NULL || strlen(requested_name) >= IFNAMSIZ) {
        errno = EINVAL;
        return -1;
    }
    fd = open("/dev/net/tun", O_RDWR | O_CLOEXEC);
    if (fd < 0) return -1;
    memset(&ifr, 0, sizeof(ifr));
    ifr.ifr_flags = IFF_TUN | IFF_NO_PI;
    strncpy(ifr.ifr_name, requested_name, IFNAMSIZ - 1U);
    if (ioctl(fd, TUNSETIFF, &ifr) != 0) {
        close_fd(&fd);
        return -1;
    }
    if (set_nonblocking(fd) != 0) {
        close_fd(&fd);
        return -1;
    }
    if (actual_size == 0 || strlen(ifr.ifr_name) + 1U > actual_size) {
        close_fd(&fd);
        errno = ENAMETOOLONG;
        return -1;
    }
    strncpy(actual_name, ifr.ifr_name, actual_size - 1U);
    actual_name[actual_size - 1U] = '\0';
    return fd;
}

static int is_ipv4_packet(const unsigned char *packet, size_t length) {
    unsigned int ihl;
    unsigned int total_length;
    if (length < 20U || (packet[0] >> 4U) != 4U) {
        return 0;
    }
    ihl = (unsigned int) (packet[0] & 0x0fU) * 4U;
    total_length = ((unsigned int) packet[2] << 8U) | packet[3];
    if (ihl < 20U || ihl > length) return 0;
    if (total_length < ihl || total_length > length) return 0;
    return 1;
}

static int relay_loop(int tun_fd, const char *interface_name) {
    unsigned char packet[MAX_PACKET];
    uint64_t read_packets = 0;
    uint64_t write_packets = 0;
    uint64_t errors = 0;
    const int64_t start_ms = monotonic_ms();
    const int64_t deadline_ms = start_ms < 0 ? 0 : start_ms + RELAY_TIMEOUT_MS;

    printf("TUN_READY iface=%s\n", interface_name);
    fflush(stdout);
    while (!g_stop && monotonic_ms() >= 0 && monotonic_ms() < deadline_ms) {
        struct pollfd pfd = {tun_fd, POLLIN, 0};
        int poll_result;
        do {
            poll_result = poll(&pfd, 1, poll_timeout_ms(deadline_ms));
        } while (poll_result < 0 && errno == EINTR && !g_stop);
        if (poll_result < 0) {
            errors++;
            break;
        }
        if (poll_result == 0) break;
        if ((pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
            errors++;
            break;
        }
        if ((pfd.revents & POLLIN) == 0) continue;

        for (;;) {
            ssize_t length = read(tun_fd, packet, sizeof(packet));
            if (length < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
            if (length < 0 && errno == EINTR) continue;
            if (length < 0) {
                errors++;
                break;
            }
            read_packets++;
            if (length == 0 || !is_ipv4_packet(packet, (size_t) length)) {
                errors++;
                continue;
            }
            for (;;) {
                ssize_t written = write(tun_fd, packet, (size_t) length);
                if (written < 0 && errno == EINTR) continue;
                if (written != length) {
                    errors++;
                } else {
                    write_packets++;
                }
                break;
            }
        }
    }
    printf("TUN_STATS read=%llu written=%llu errors=%llu\n",
           (unsigned long long) read_packets,
           (unsigned long long) write_packets,
           (unsigned long long) errors);
    fflush(stdout);
    return errors == 0 ? 0 : 1;
}

static void print_peer(const struct sockaddr_in *peer) {
    char address[INET_ADDRSTRLEN];
    if (inet_ntop(AF_INET, &peer->sin_addr, address, sizeof(address)) == NULL) {
        strncpy(address, "?", sizeof(address));
        address[sizeof(address) - 1U] = '\0';
    }
    printf("UDP_SERVER_PEER addr=%s port=%u\n", address, ntohs(peer->sin_port));
}

static int server_loop(int fd) {
    unsigned char payload[MAX_PAYLOAD + 1U];
    uint64_t received = 0;
    uint64_t replied = 0;
    uint64_t errors = 0;
    const int64_t start_ms = monotonic_ms();
    const int64_t deadline_ms = start_ms < 0 ? 0 : start_ms + SERVER_TIMEOUT_MS;

    while (!g_stop && monotonic_ms() >= 0 && monotonic_ms() < deadline_ms && replied < 2U) {
        struct pollfd pfd = {fd, POLLIN, 0};
        int poll_result;
        do {
            poll_result = poll(&pfd, 1, poll_timeout_ms(deadline_ms));
        } while (poll_result < 0 && errno == EINTR && !g_stop);
        if (poll_result < 0) {
            errors++;
            break;
        }
        if (poll_result == 0) break;
        if ((pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
            errors++;
            break;
        }
        if ((pfd.revents & POLLIN) == 0) continue;

        for (;;) {
            struct sockaddr_in peer;
            socklen_t peer_length = sizeof(peer);
            ssize_t length = recvfrom(fd, payload, sizeof(payload), MSG_TRUNC,
                                      (struct sockaddr *) &peer, &peer_length);
            if (length < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
            if (length < 0 && errno == EINTR) continue;
            if (length < 0) {
                errors++;
                break;
            }
            if ((size_t) length > MAX_PAYLOAD) {
                errors++;
                continue;
            }
            received++;
            print_peer(&peer);
            for (;;) {
                ssize_t sent = sendto(fd, payload, (size_t) length, MSG_DONTWAIT,
                                      (const struct sockaddr *) &peer, peer_length);
                if (sent < 0 && errno == EINTR) continue;
                if (sent != length) {
                    errors++;
                } else {
                    replied++;
                }
                break;
            }
            if (replied >= 2U) break;
        }
    }
    printf("UDP_SERVER_STATS received=%llu replied=%llu errors=%llu\n",
           (unsigned long long) received,
           (unsigned long long) replied,
           (unsigned long long) errors);
    fflush(stdout);
    return replied > 0U && errors == 0 ? 0 : 1;
}

static int client_loop(int fd, const struct sockaddr_in *destination,
                       const unsigned char *message, size_t message_length) {
    unsigned char reply[MAX_PAYLOAD + 1U];
    const int64_t start_ms = monotonic_ms();
    const int64_t deadline_ms = start_ms < 0 ? 0 : start_ms + CLIENT_TIMEOUT_MS;
    ssize_t sent;

    do {
        sent = sendto(fd, message, message_length, MSG_DONTWAIT,
                      (const struct sockaddr *) destination, sizeof(*destination));
    } while (sent < 0 && errno == EINTR && !g_stop);
    if (sent != (ssize_t) message_length) {
        printf("UDP_CLIENT_RESULT success=0 reason=send\n");
        fflush(stdout);
        return 1;
    }

    while (!g_stop && monotonic_ms() >= 0 && monotonic_ms() < deadline_ms) {
        struct pollfd pfd = {fd, POLLIN, 0};
        int poll_result;
        do {
            poll_result = poll(&pfd, 1, poll_timeout_ms(deadline_ms));
        } while (poll_result < 0 && errno == EINTR && !g_stop);
        if (poll_result < 0) break;
        if (poll_result == 0) break;
        if ((pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) break;
        if ((pfd.revents & POLLIN) == 0) continue;

        for (;;) {
            struct sockaddr_in peer;
            socklen_t peer_length = sizeof(peer);
            ssize_t length = recvfrom(fd, reply, sizeof(reply), MSG_TRUNC,
                                      (struct sockaddr *) &peer, &peer_length);
            if (length < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
            if (length < 0 && errno == EINTR) continue;
            if (length < 0) break;
            if (peer.sin_addr.s_addr != destination->sin_addr.s_addr
                    || peer.sin_port != destination->sin_port
                    || (size_t) length > MAX_PAYLOAD) {
                continue;
            }
            printf("UDP_CLIENT_REPLY length=%zd payload=", length);
            (void) fwrite(reply, 1, (size_t) length, stdout);
            putchar('\n');
            if ((size_t) length == message_length
                    && memcmp(reply, message, message_length) == 0) {
                printf("UDP_CLIENT_RESULT success=1\n");
                fflush(stdout);
                return 0;
            }
            printf("UDP_CLIENT_RESULT success=0 reason=echo-mismatch\n");
            fflush(stdout);
            return 1;
        }
    }
    printf("UDP_CLIENT_RESULT success=0 reason=timeout\n");
    fflush(stdout);
    return 1;
}

static void usage(const char *program) {
    fprintf(stderr,
            "usage: %s ORIG_NAMESPACE relay IFACE\n"
            "       %s ORIG_NAMESPACE udp-server BIND_IPV4 PORT\n"
            "       %s ORIG_NAMESPACE udp-client SRC_IPV4 DST_IPV4 PORT MESSAGE\n",
            program, program, program);
}

int main(int argc, char **argv) {
    int fd = -1;
    int result = 1;

    if (argc < 3) {
        usage(argv[0]);
        return 2;
    }
    if (verify_isolated_namespace(argv[1]) != 0 || install_signal_handlers() != 0) {
        return 2;
    }

    if (strcmp(argv[2], "relay") == 0) {
        char actual_name[IFNAMSIZ];
        if (argc != 4) {
            usage(argv[0]);
            return 2;
        }
        fd = create_tun(argv[3], actual_name, sizeof(actual_name));
        if (fd < 0) {
            fprintf(stderr, "TUN open failed: %s\n", strerror(errno));
            return 1;
        }
        result = relay_loop(fd, actual_name);
    } else if (strcmp(argv[2], "udp-server") == 0) {
        struct in_addr bind_address;
        uint16_t port;
        if (argc != 5 || parse_ipv4(argv[3], &bind_address) != 0
                || parse_port(argv[4], &port) != 0) {
            usage(argv[0]);
            return 2;
        }
        fd = open_udp_socket();
        if (fd < 0 || bind_udp(fd, &bind_address, port) != 0) {
            fprintf(stderr, "UDP server setup failed: %s\n", strerror(errno));
            close_fd(&fd);
            return 1;
        }
        result = server_loop(fd);
    } else if (strcmp(argv[2], "udp-client") == 0) {
        struct in_addr source_address;
        struct in_addr destination_address;
        struct sockaddr_in destination;
        uint16_t port;
        size_t message_length;
        if (argc != 7 || (strcmp(argv[3], "-") != 0
                && parse_ipv4(argv[3], &source_address) != 0)
                || parse_ipv4(argv[4], &destination_address) != 0
                || parse_port(argv[5], &port) != 0) {
            usage(argv[0]);
            return 2;
        }
        message_length = strlen(argv[6]);
        if (message_length > MAX_PAYLOAD) {
            fprintf(stderr, "MESSAGE exceeds %u bytes\n", MAX_PAYLOAD);
            return 2;
        }
        fd = open_udp_socket();
        if (fd < 0) {
            fprintf(stderr, "UDP client socket failed: %s\n", strerror(errno));
            return 1;
        }
        if (strcmp(argv[3], "-") != 0 && bind_udp(fd, &source_address, 0) != 0) {
            fprintf(stderr, "UDP client bind failed: %s\n", strerror(errno));
            close_fd(&fd);
            return 1;
        }
        memset(&destination, 0, sizeof(destination));
        destination.sin_family = AF_INET;
        destination.sin_addr = destination_address;
        destination.sin_port = htons(port);
        result = client_loop(fd, &destination,
                             (const unsigned char *) argv[6], message_length);
    } else {
        usage(argv[0]);
        return 2;
    }

    close_fd(&fd);
    return result;
}
