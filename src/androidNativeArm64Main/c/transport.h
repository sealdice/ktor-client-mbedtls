#pragma once
#include <stddef.h>

typedef struct transport transport;

transport *transport_create(void);
const char *transport_error(transport *io);
int transport_connect(transport *io, const char *host, const char *port, int connect_ms, int timeout_ms);
int transport_tls(transport *io, const char *host, const char *ca_path);
int transport_write(transport *io, const void *data, size_t length);
// Negative results distinguish I/O failure from a cancelled/expired wait.
#define TRANSPORT_WAIT (-2)
#define TRANSPORT_TIMEOUT (-3)
int transport_read(transport *io, void *data, size_t length, int wait_ms);
void transport_free(transport *io);
