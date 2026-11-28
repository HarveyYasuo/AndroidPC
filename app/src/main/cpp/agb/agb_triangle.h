/*
 * AGB triangle demo, guest side.
 *
 * Everything that defines the picture (vertex data, SPIR-V modules, render pass
 * and pipeline state, readback) is produced here in the guest and sent over
 * the AGB protocol; the host only executes Vulkan with the real driver.
 *
 * Built both for Bionic (in-app self test) and for glibc aarch64 (PRoot).
 */
#ifndef AGB_TRIANGLE_H
#define AGB_TRIANGLE_H

#include "agb_client.h"

int agb_render_triangle(agb_client *client, unsigned width, unsigned height,
                        const char *ppm_path, char *report, unsigned long report_cap);

#endif /* AGB_TRIANGLE_H */
