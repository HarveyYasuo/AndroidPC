#include "agb_client.h"

/* Minimal kernel ABI declarations: identical on Android and glibc aarch64. */
#define AGB_AF_UNIX 1
#define AGB_SOCK_STREAM 1
#define AGB_SOL_SOCKET 1
#define AGB_SCM_RIGHTS 1
#define AGB_PROT_READ 1
#define AGB_PROT_WRITE 2
#define AGB_MAP_SHARED 1

extern int socket(int domain, int type, int protocol);
extern int connect(int fd, const void *addr, unsigned int len);
extern int close(int fd);
extern long send(int fd, const void *buf, unsigned long len, int flags);
extern long recv(int fd, void *buf, unsigned long len, int flags);
extern long sendmsg(int fd, const void *msg, int flags);
extern long recvmsg(int fd, void *msg, int flags);
extern void *mmap(void *addr, unsigned long len, int prot, int flags, int fd, long offset);
extern int munmap(void *addr, unsigned long len);
extern void *memset(void *dst, int value, unsigned long len);
extern void *memcpy(void *dst, const void *src, unsigned long len);
extern long write(int fd, const void *buf, unsigned long len);

struct agb_sockaddr_un {
    uint16_t sun_family;
    char sun_path[108];
};

struct agb_iovec {
    void *base;
    unsigned long len;
};

struct agb_msghdr {
    void *name;
    unsigned int namelen;
    struct agb_iovec *iov;
    unsigned long iovlen;
    void *control;
    unsigned long controllen;
    unsigned int flags;
};

struct agb_cmsghdr {
    unsigned long len;
    int level;
    int type;
};

#define AGB_CMSG_SPACE 24ul
#define AGB_CMSG_DATA 16ul

static unsigned long agb_strlen(const char *s) {
    unsigned long n = 0;
    if (!s) return 0;
    while (s[n]) n++;
    return n;
}

void agb_log(agb_client *c, const char *text) {
    if (!c || !c->log || !text) return;
    write(2, "[agb] ", 6);
    write(2, text, agb_strlen(text));
    write(2, "\n", 1);
}

void agb_log_hex(agb_client *c, const char *label, uint64_t value) {
    char buf[96];
    unsigned long n = 0;
    static const char digits[] = "0123456789ABCDEF";
    int shift;
    if (!c || !c->log) return;
    while (label && label[n] && n < 48) { buf[n] = label[n]; n++; }
    buf[n++] = '=';
    buf[n++] = '0';
    buf[n++] = 'x';
    for (shift = 60; shift >= 0; shift -= 4) {
        buf[n++] = digits[(value >> shift) & 0xF];
    }
    buf[n] = 0;
    agb_log(c, buf);
}

static int agb_send_all(int fd, const void *buf, unsigned long len) {
    const char *p = (const char *) buf;
    while (len > 0) {
        long n = send(fd, p, len, 0);
        if (n <= 0) return -1;
        p += n;
        len -= (unsigned long) n;
    }
    return 0;
}

static int agb_recv_all(int fd, void *buf, unsigned long len) {
    char *p = (char *) buf;
    while (len > 0) {
        long n = recv(fd, p, len, 0);
        if (n <= 0) return -1;
        p += n;
        len -= (unsigned long) n;
    }
    return 0;
}

int agb_client_connect(agb_client *c, const char *path) {
    struct agb_sockaddr_un addr;
    struct agb_msghdr msg;
    struct agb_iovec iov;
    struct agb_cmsghdr *cm;
    agb_req req;
    agb_rep rep;
    char control[AGB_CMSG_SPACE];
    unsigned long path_len;
    unsigned long addr_len;
    long n;
    int shm_fd = -1;

    if (!c || !path) return AGB_ERR_STATE;
    memset(c, 0, sizeof(*c));
    c->fd = -1;
    c->shm_fd = -1;

    path_len = agb_strlen(path);
    if (path_len + 1 > sizeof(addr.sun_path)) return AGB_ERR_STATE;

    c->fd = socket(AGB_AF_UNIX, AGB_SOCK_STREAM, 0);
    if (c->fd < 0) {
        c->fd = -1;
        return AGB_ERR_STATE;
    }
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AGB_AF_UNIX;
    if (path[0] == '@') {
        /* Abstract namespace: the address starts with a NUL byte and is not
           terminated, so the length passed to connect() is what delimits it. */
        memcpy(addr.sun_path + 1, path + 1, path_len - 1);
        addr_len = sizeof(addr.sun_family) + path_len;
    } else {
        memcpy(addr.sun_path, path, path_len + 1);
        addr_len = sizeof(addr);
    }
    if (connect(c->fd, &addr, (unsigned int) addr_len) != 0) {
        close(c->fd);
        c->fd = -1;
        return AGB_ERR_STATE;
    }

    memset(&req, 0, sizeof(req));
    req.op = AGB_OP_HELLO;
    req.a = AGB_PROTO_MAGIC;
    req.b = AGB_PROTO_VERSION;
    if (agb_send_all(c->fd, &req, sizeof(req)) != 0) goto fail;

    memset(&rep, 0, sizeof(rep));
    memset(control, 0, sizeof(control));
    memset(&msg, 0, sizeof(msg));
    iov.base = &rep;
    iov.len = sizeof(rep);
    msg.iov = &iov;
    msg.iovlen = 1;
    msg.control = control;
    msg.controllen = sizeof(control);
    n = recvmsg(c->fd, &msg, 0);
    if (n != (long) sizeof(rep)) goto fail;
    if (rep.status != AGB_OK) goto fail;

    if (msg.controllen >= sizeof(struct agb_cmsghdr)) {
        cm = (struct agb_cmsghdr *) control;
        if (cm->level == AGB_SOL_SOCKET && cm->type == AGB_SCM_RIGHTS &&
            cm->len >= sizeof(struct agb_cmsghdr) + sizeof(int)) {
            shm_fd = *(int *) ((char *) control + AGB_CMSG_DATA);
        }
    }
    if (shm_fd < 0) {
        agb_log(c, "no shared-memory fd received");
        goto fail;
    }
    if (rep.b < 1024 || rep.b > (64ul * 1024ul * 1024ul)) goto fail;

    c->shm_size = (unsigned long) rep.b;
    c->shm_fd = shm_fd;
    c->shm = mmap(0, c->shm_size, AGB_PROT_READ | AGB_PROT_WRITE, AGB_MAP_SHARED, shm_fd, 0);
    if (c->shm == (void *) -1) {
        c->shm = 0;
        goto fail;
    }
    close(shm_fd);
    c->shm_fd = -1;
    return AGB_OK;

fail:
    if (shm_fd >= 0) close(shm_fd);
    close(c->fd);
    c->fd = -1;
    return AGB_ERR_PROTOCOL;
}

void agb_client_close(agb_client *c) {
    if (!c) return;
    if (c->shm) {
        munmap(c->shm, c->shm_size);
        c->shm = 0;
    }
    if (c->fd >= 0) {
        close(c->fd);
        c->fd = -1;
    }
}

int agb_call(agb_client *c, uint32_t op,
             uint64_t a, uint64_t b, uint64_t c_, uint64_t d, uint64_t e, uint64_t f,
             const void *payload, uint32_t len,
             agb_rep *rep, void *reply_buf, uint32_t reply_cap) {
    agb_req req;
    agb_rep local;
    char discard[256];

    if (!c || c->fd < 0) return AGB_ERR_STATE;
    if (len > AGB_MAX_PAYLOAD) return AGB_ERR_RANGE;

    memset(&req, 0, sizeof(req));
    req.op = op;
    req.len = len;
    req.a = a;
    req.b = b;
    req.c = c_;
    req.d = d;
    req.e = e;
    req.f = f;
    if (agb_send_all(c->fd, &req, sizeof(req)) != 0) return AGB_ERR_PROTOCOL;
    if (len && payload && agb_send_all(c->fd, payload, len) != 0) return AGB_ERR_PROTOCOL;

    memset(&local, 0, sizeof(local));
    if (agb_recv_all(c->fd, &local, sizeof(local)) != 0) return AGB_ERR_PROTOCOL;
    if (local.len > AGB_MAX_PAYLOAD) return AGB_ERR_PROTOCOL;

    if (local.len) {
        if (reply_buf && reply_cap >= local.len) {
            if (agb_recv_all(c->fd, reply_buf, local.len) != 0) return AGB_ERR_PROTOCOL;
        } else {
            uint32_t left = local.len;
            while (left) {
                uint32_t chunk = left > sizeof(discard) ? (uint32_t) sizeof(discard) : left;
                if (agb_recv_all(c->fd, discard, chunk) != 0) return AGB_ERR_PROTOCOL;
                left -= chunk;
            }
        }
    }
    if (rep) *rep = local;
    return local.status;
}
