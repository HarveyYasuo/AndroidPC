/*
 * Minimal Xlib surface used by the AGB WSI.
 *
 * The guest ICD and its swapchain demo are built freestanding (`-nostdlib`,
 * `-nostdinc` against the NDK sysroot), so they do not have the X11
 * development headers. Only the handful of Xlib entry points and the public
 * XImage layout are declared here; the libraries themselves come from the
 * runtime rootfs (usr/lib/aarch64-linux-gnu), exactly like libvulkan.so.1.
 */
#ifndef AGB_X11_H
#define AGB_X11_H

#include <stddef.h>

typedef struct _XDisplay Display;
typedef struct _XImage XImage;
typedef struct _XGC *GC;
typedef struct _XVisual Visual;
typedef unsigned long Window;
typedef unsigned long Drawable;

/* Public XImage layout (X11/Xlib.h). Only the fields the blitter reads are
   used; the function table must stay in place so the offsets are correct. */
typedef struct _XImage {
    int width;
    int height;
    int xoffset;
    int format;
    char *data;
    int byte_order;
    int bitmap_unit;
    int bitmap_bit_order;
    int bitmap_pad;
    int depth;
    int bytes_per_line;
    int bits_per_pixel;
    unsigned long red_mask;
    unsigned long green_mask;
    unsigned long blue_mask;
    void *obdata;
    struct {
        XImage *(*create_image)(Display *, Visual *, unsigned int, int, int,
                                char *, unsigned int, unsigned int, int, int);
        int (*destroy_image)(XImage *);
        unsigned long (*get_pixel)(XImage *, int, int);
        int (*put_pixel)(XImage *, int, int, unsigned long);
        XImage *(*sub_image)(XImage *, int, int, unsigned int, unsigned int);
        int (*add_pixel)(XImage *, long);
    } f;
} XImage;

#define AGB_X_ZPIXMAP 2
#define AGB_X_ALL_PLANES 0xFFFFFFFFul

extern Display *XOpenDisplay(const char *name);
extern int XCloseDisplay(Display *display);
extern int XDefaultScreen(Display *display);
extern Visual *XDefaultVisual(Display *display, int screen);
extern int XDefaultDepth(Display *display, int screen);
extern Window XDefaultRootWindow(Display *display);
extern GC XCreateGC(Display *display, Drawable drawable, unsigned long mask, void *values);
extern int XFreeGC(Display *display, GC gc);
extern XImage *XCreateImage(Display *display, Visual *visual, unsigned int depth, int format,
                            int offset, char *data, unsigned int width, unsigned int height,
                            int bitmap_pad, int bytes_per_line);
extern int XPutImage(Display *display, Drawable drawable, GC gc, XImage *image,
                     int src_x, int src_y, int dest_x, int dest_y,
                     unsigned int width, unsigned int height);
extern XImage *XGetImage(Display *display, Drawable drawable, int x, int y,
                         unsigned int width, unsigned int height,
                         unsigned long plane_mask, int format);
extern int XFree(void *data);
extern int XFlush(Display *display);
extern int XSync(Display *display, int discard);
extern Window XCreateSimpleWindow(Display *display, Window parent, int x, int y,
                                  unsigned int width, unsigned int height,
                                  unsigned int border_width, unsigned long border,
                                  unsigned long background);
extern int XMapWindow(Display *display, Window window);
extern int XDestroyWindow(Display *display, Window window);
extern int XStoreName(Display *display, Window window, const char *name);
extern int XGetGeometry(Display *display, Drawable drawable, Window *root,
                        int *x, int *y, unsigned int *width, unsigned int *height,
                        unsigned int *border_width, unsigned int *depth);

#endif /* AGB_X11_H */
