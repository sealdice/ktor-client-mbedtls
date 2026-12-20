#include "transport.h"

#include <errno.h>
#include <netdb.h>
#include <poll.h>
#include <time.h>
#include <unistd.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>

#include <mbedtls/ctr_drbg.h>
#include <mbedtls/entropy.h>
#include <mbedtls/error.h>
#include <mbedtls/net_sockets.h>
#include <mbedtls/ssl.h>
#include <mbedtls/x509_crt.h>

extern const unsigned char ca_bundle[];
extern const size_t ca_bundle_len;

struct transport {
    mbedtls_net_context net;
    mbedtls_ssl_context ssl;
    mbedtls_ssl_config config;
    mbedtls_ctr_drbg_context rng;
    mbedtls_entropy_context entropy;
    mbedtls_x509_crt ca;
    int tls;
    char error[256];
};

transport *transport_create(void) {
    transport *io = calloc(1, sizeof(*io));
    if (!io) return NULL;
    mbedtls_net_init(&io->net);
    mbedtls_ssl_init(&io->ssl);
    mbedtls_ssl_config_init(&io->config);
    mbedtls_ctr_drbg_init(&io->rng);
    mbedtls_entropy_init(&io->entropy);
    mbedtls_x509_crt_init(&io->ca);
    return io;
}

void transport_free(transport *io) {
    mbedtls_ssl_free(&io->ssl);
    mbedtls_ssl_config_free(&io->config);
    mbedtls_ctr_drbg_free(&io->rng);
    mbedtls_entropy_free(&io->entropy);
    mbedtls_x509_crt_free(&io->ca);
    mbedtls_net_free(&io->net);
    free(io);
}

const char *transport_error(transport *io) {
    return io->error;
}

static int fail(transport *io, int code) {
    if (code == MBEDTLS_ERR_SSL_TIMEOUT) return TRANSPORT_TIMEOUT;
    mbedtls_strerror(code, io->error, sizeof(io->error));
    return -1;
}

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

// mbedtls_net_connect uses a blocking connect. Bound all address attempts to one deadline.
static int connect_address(const struct addrinfo *address, int64_t deadline) {
    int fd = socket(address->ai_family, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, address->ai_protocol);
    if (fd < 0) return -1;
    if (connect(fd, address->ai_addr, address->ai_addrlen) == 0) return fd;
    if (errno == EINPROGRESS) {
        struct pollfd poll_fd = { .fd = fd, .events = POLLOUT };
        for (;;) {
            int64_t remaining = deadline ? deadline - now_ms() : -1;
            if (deadline && remaining <= 0) break;
            int rc = poll(&poll_fd, 1, (int) remaining);
            if (rc < 0 && errno == EINTR) continue;
            int error;
            socklen_t len = sizeof(error);
            if (rc > 0 && !getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &len) && !error) return fd;
            break;
        }
    }
    close(fd);
    return -1;
}

int transport_connect(transport *io, const char *host, const char *port, int connect_ms, int timeout_ms) {
    struct addrinfo hints = { .ai_family = AF_UNSPEC, .ai_socktype = SOCK_STREAM };
    struct addrinfo *addresses;
    int rc = getaddrinfo(host, port, &hints, &addresses);
    if (rc) {
        snprintf(io->error, sizeof(io->error), "DNS: %s", gai_strerror(rc));
        return -1;
    }
    int64_t deadline = connect_ms ? now_ms() + connect_ms : 0;
    for (struct addrinfo *ai = addresses; ai; ai = ai->ai_next) {
        io->net.fd = connect_address(ai, deadline);
        if (io->net.fd >= 0 || (deadline && now_ms() >= deadline)) break;
    }
    freeaddrinfo(addresses);
    if (io->net.fd < 0) {
        if (deadline && now_ms() >= deadline) return TRANSPORT_TIMEOUT;
        return fail(io, MBEDTLS_ERR_NET_CONNECT_FAILED);
    }
    rc = mbedtls_net_set_block(&io->net);
    if (rc) return fail(io, rc);
    struct timeval tv = { timeout_ms / 1000, (timeout_ms % 1000) * 1000 };
    if (setsockopt(io->net.fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) ||
        setsockopt(io->net.fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv))) {
        snprintf(io->error, sizeof(io->error), "Socket timeout: %s", strerror(errno));
        return -1;
    }
    return 0;
}

// Never change SIGPIPE handling for the process embedding this engine.
static int send_bytes(void *context, const unsigned char *data, size_t size) {
    int fd = ((mbedtls_net_context *) context)->fd;
    ssize_t count = send(fd, data, size, MSG_NOSIGNAL);
    if (count >= 0) return (int) count;
    if (errno == EINTR) return MBEDTLS_ERR_SSL_WANT_WRITE;
    if (errno == EAGAIN || errno == EWOULDBLOCK) return MBEDTLS_ERR_SSL_TIMEOUT;
    return MBEDTLS_ERR_NET_SEND_FAILED;
}

// The sockets are blocking. EAGAIN here means SO_RCVTIMEO expired, including during a handshake.
static int receive_bytes(void *context, unsigned char *data, size_t size) {
    int fd = ((mbedtls_net_context *) context)->fd;
    ssize_t count = recv(fd, data, size, 0);
    if (count >= 0) return (int) count;
    if (errno == EINTR) return MBEDTLS_ERR_SSL_WANT_READ;
    if (errno == EAGAIN || errno == EWOULDBLOCK) return MBEDTLS_ERR_SSL_TIMEOUT;
    return MBEDTLS_ERR_NET_RECV_FAILED;
}

int transport_tls(transport *io, const char *host, const char *ca_path) {
    const unsigned char label[] = "android-native-https";
    int rc = mbedtls_ctr_drbg_seed(&io->rng, mbedtls_entropy_func, &io->entropy, label, sizeof(label) - 1);
    if (rc) return fail(io, rc);
    rc = ca_path ? mbedtls_x509_crt_parse_file(&io->ca, ca_path)
                 : mbedtls_x509_crt_parse(&io->ca, ca_bundle, ca_bundle_len);
    if (rc) return fail(io, rc);
    rc = mbedtls_ssl_config_defaults(&io->config, MBEDTLS_SSL_IS_CLIENT,
                                     MBEDTLS_SSL_TRANSPORT_STREAM, MBEDTLS_SSL_PRESET_DEFAULT);
    if (rc) return fail(io, rc);
    mbedtls_ssl_conf_authmode(&io->config, MBEDTLS_SSL_VERIFY_REQUIRED);
    mbedtls_ssl_conf_ca_chain(&io->config, &io->ca, NULL);
    mbedtls_ssl_conf_rng(&io->config, mbedtls_ctr_drbg_random, &io->rng);
    rc = mbedtls_ssl_setup(&io->ssl, &io->config);
    if (rc) return fail(io, rc);
    rc = mbedtls_ssl_set_hostname(&io->ssl, host);
    if (rc) return fail(io, rc);
    mbedtls_ssl_set_bio(&io->ssl, &io->net, send_bytes, receive_bytes, NULL);
    do {
        rc = mbedtls_ssl_handshake(&io->ssl);
    } while (rc == MBEDTLS_ERR_SSL_WANT_READ || rc == MBEDTLS_ERR_SSL_WANT_WRITE);
    if (rc) return fail(io, rc);
    if (mbedtls_ssl_get_verify_result(&io->ssl)) return fail(io, MBEDTLS_ERR_X509_CERT_VERIFY_FAILED);
    io->tls = 1;
    return 0;
}

int transport_write(transport *io, const void *data, size_t length) {
    const unsigned char *p = data;
    while (length) {
        int rc = io->tls ? mbedtls_ssl_write(&io->ssl, p, length)
                         : send_bytes(&io->net, p, length);
        if (rc == MBEDTLS_ERR_SSL_WANT_READ || rc == MBEDTLS_ERR_SSL_WANT_WRITE) continue;
        if (rc <= 0) return fail(io, rc);
        p += rc;
        length -= rc;
    }
    return 0;
}

int transport_read(transport *io, void *data, size_t length, int wait_ms) {
    // Revisit cancellation while waiting for a peer. TLS may already have buffered records.
    if (!io->tls || !mbedtls_ssl_check_pending(&io->ssl)) {
        struct pollfd pfd = { .fd = io->net.fd, .events = POLLIN };
        int ready = poll(&pfd, 1, wait_ms);
        if (!ready || (ready < 0 && errno == EINTR)) return TRANSPORT_WAIT;
        if (ready < 0) return fail(io, MBEDTLS_ERR_NET_POLL_FAILED);
    }
    int rc;
    do {
        rc = io->tls ? mbedtls_ssl_read(&io->ssl, data, length)
                     : receive_bytes(&io->net, data, length);
    } while (rc == MBEDTLS_ERR_SSL_WANT_READ || rc == MBEDTLS_ERR_SSL_WANT_WRITE);
    if (rc == MBEDTLS_ERR_SSL_PEER_CLOSE_NOTIFY) return 0;
    return rc < 0 ? fail(io, rc) : rc;
}
