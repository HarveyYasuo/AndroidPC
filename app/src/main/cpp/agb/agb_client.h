/*
 * AGB client: transport side of the bridge, shared by the Bionic self-test,
 * the glibc ICD and the glibc demo. Freestanding C (no libc headers) so the
 * same source builds for Bionic and aarch64-linux-gnu without a sysroot.
 */
#ifndef AGB_CLIENT_H
#define AGB_CLIENT_H

#include "agb_protocol.h"

typedef struct agb_client {
    int fd;
    int shm_fd;
    void *shm;
    unsigned long shm_size;
    int log;
} agb_client;

int agb_client_connect(agb_client *c, const char *path);
void agb_client_close(agb_client *c);

/*
 * Sends one request (optionally with `len` bytes of payload from `payload`)
 * and waits for the reply. `reply_buf`/`reply_cap` receive any reply payload.
 * Returns the protocol status (0 or negative), not the transport error.
 */
int agb_call(agb_client *c, uint32_t op,
             uint64_t a, uint64_t b, uint64_t cval, uint64_t d, uint64_t e, uint64_t f,
             const void *payload, uint32_t len,
             agb_rep *rep, void *reply_buf, uint32_t reply_cap);

void agb_log(agb_client *c, const char *text);
void agb_log_hex(agb_client *c, const char *label, uint64_t value);

#endif /* AGB_CLIENT_H */
