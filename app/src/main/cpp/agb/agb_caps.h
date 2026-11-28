/*
 * AGB Capability Virtualization (ACV) registry, host side.
 *
 * Keeps three things apart:
 *   - what the physical driver really implements (and the host enables),
 *   - what the bridge reproduces with real operations on top of it,
 *   - what the guest advertises, which is the union of both only when the
 *     virtual path is implemented and verified.
 */
#ifndef AGB_CAPS_H
#define AGB_CAPS_H

#include <stdint.h>
#include <vulkan/vulkan.h>

#include "agb_protocol.h"

/* Operations covered by a virtual capability. */
#define AGB_ACV_SCOPE_SAMPLED     0x0001u
#define AGB_ACV_SCOPE_TRANSFER    0x0002u
#define AGB_ACV_SCOPE_MIPS        0x0004u
#define AGB_ACV_SCOPE_SRGB        0x0008u
#define AGB_ACV_SCOPE_VIEW        0x0010u
#define AGB_ACV_SCOPE_REPLACEMENT 0x0020u

#define AGB_ACV_SCOPE_BC (AGB_ACV_SCOPE_SAMPLED | AGB_ACV_SCOPE_TRANSFER | \
                          AGB_ACV_SCOPE_MIPS | AGB_ACV_SCOPE_SRGB | \
                          AGB_ACV_SCOPE_VIEW | AGB_ACV_SCOPE_REPLACEMENT)

/* Builds the report from the driver truth plus the verified virtual modules.
 * bc_mask uses AGB_BC_BIT_*; ext_flags uses AGB_XFEAT_*. */
void agb_caps_build(const VkPhysicalDeviceFeatures *native, uint32_t bc_mask,
                    uint32_t ext_flags, agb_acv_report *out);

/* One-line summary for logcat. */
void agb_caps_log(const agb_acv_report *report);

#endif /* AGB_CAPS_H */
