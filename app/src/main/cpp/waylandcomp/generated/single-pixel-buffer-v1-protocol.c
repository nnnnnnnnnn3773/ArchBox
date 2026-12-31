/* Hand-written equivalent of wayland-scanner output for the
 * wp-single-pixel-buffer-v1 protocol (wayland-protocols, stable).
 * The manager creates plain 1x1 wl_buffer objects carrying a solid color. */

#include <stdbool.h>
#include <stdlib.h>
#include <stdint.h>
#include "wayland-util.h"

#ifndef __has_attribute
# define __has_attribute(x) 0  /* Compatibility with non-clang compilers. */
#endif

#if (__has_attribute(visibility) || defined(__GNUC__) && __GNUC__ >= 4)
#define WL_PRIVATE __attribute__ ((visibility("hidden")))
#else
#define WL_PRIVATE
#endif

extern const struct wl_interface wl_buffer_interface;

static const struct wl_interface *single_pixel_types[] = {
	NULL,
	&wl_buffer_interface,
	NULL,
	NULL,
	NULL,
	NULL,
};

static const struct wl_message wp_single_pixel_buffer_manager_v1_requests[] = {
	{ "destroy", "", single_pixel_types + 0 },
	{ "create_u32_rgba_buffer", "nuuuu", single_pixel_types + 1 },
};

WL_PRIVATE const struct wl_interface wp_single_pixel_buffer_manager_v1_interface = {
	"wp_single_pixel_buffer_manager_v1", 1,
	2, wp_single_pixel_buffer_manager_v1_requests,
	0, NULL,
};
