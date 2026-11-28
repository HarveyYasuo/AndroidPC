#ifndef AGB_HOST_H
#define AGB_HOST_H

#include "agb_protocol.h"

#ifdef __cplusplus
extern "C" {
#endif

int agb_host_start(const char *socket_path);
void agb_host_stop(void);
int agb_host_running(void);
int agb_host_physical_info(agb_physical_info *out);

#ifdef __cplusplus
}
#endif

#endif /* AGB_HOST_H */
