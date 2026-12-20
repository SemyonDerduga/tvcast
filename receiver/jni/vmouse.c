// A virtual mouse made through /dev/uinput, so Android shows its own system pointer
// exactly as for a USB mouse. Uses the legacy uinput_user_dev setup, which old TV kernels have.
#include <fcntl.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <linux/uinput.h>
#ifndef VMOUSE_PROBE
#include <jni.h>
#endif

static int emit(int fd, int type, int code, int value) {
    struct input_event ev;
    memset(&ev, 0, sizeof ev);
    ev.type = type; ev.code = code; ev.value = value;
    return write(fd, &ev, sizeof ev) == sizeof ev ? 0 : -1;
}

// Keys beyond the buttons: Back, Home, volume, play/pause and the D-pad. No letters, so Android
// never sees a keyboard appear (that would reconfigure the running app).
static const int KEYS[] = { BTN_LEFT, BTN_RIGHT, BTN_MIDDLE, KEY_BACK, KEY_HOMEPAGE,
    KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_MUTE, KEY_PLAYPAUSE,
    KEY_UP, KEY_DOWN, KEY_LEFT, KEY_RIGHT, KEY_SELECT };

static int vm_open(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -errno;
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_EVBIT, EV_REL);
    ioctl(fd, UI_SET_EVBIT, EV_SYN);
    for (unsigned i = 0; i < sizeof KEYS / sizeof *KEYS; i++) ioctl(fd, UI_SET_KEYBIT, KEYS[i]);
    ioctl(fd, UI_SET_RELBIT, REL_X);
    ioctl(fd, UI_SET_RELBIT, REL_Y);
    ioctl(fd, UI_SET_RELBIT, REL_WHEEL);
    ioctl(fd, UI_SET_RELBIT, REL_HWHEEL);
    struct uinput_user_dev d;
    memset(&d, 0, sizeof d);
    strncpy(d.name, "tvcast phone mouse", UINPUT_MAX_NAME_SIZE - 1);
    d.id.bustype = BUS_VIRTUAL; d.id.vendor = 0x7c45; d.id.product = 0x0001; d.id.version = 1;
    if (write(fd, &d, sizeof d) != sizeof d || ioctl(fd, UI_DEV_CREATE) < 0) { int e = errno; close(fd); return -e; }
    return fd;
}

#ifdef VMOUSE_PROBE
#include <stdio.h>
#include <stdlib.h>
int main(int argc, char **argv) {
    int fd = vm_open();
    if (fd < 0) { printf("open failed: %s\n", strerror(-fd)); return 1; }
    printf("created fd=%d\n", fd);
    int hold = argc > 1 ? atoi(argv[1]) : 3;
    if (argc > 2) { // move: probe <secs> <dx> <dy>
        for (int i = 0; i < 20; i++) { emit(fd, EV_REL, REL_X, atoi(argv[2])); emit(fd, EV_REL, REL_Y, argc > 3 ? atoi(argv[3]) : 0); emit(fd, EV_SYN, SYN_REPORT, 0); usleep(20000); }
    }
    sleep(hold);
    ioctl(fd, UI_DEV_DESTROY); close(fd);
    return 0;
}
#else
JNIEXPORT jint JNICALL Java_net_tvcast_receiver_VirtualMouse_open(JNIEnv *e, jclass c) { return vm_open(); }

JNIEXPORT void JNICALL Java_net_tvcast_receiver_VirtualMouse_close(JNIEnv *e, jclass c, jint fd) {
    if (fd >= 0) { ioctl(fd, UI_DEV_DESTROY); close(fd); }
}

// One report: relative move, wheel, and optionally a key change (code 0 = none).
JNIEXPORT jint JNICALL Java_net_tvcast_receiver_VirtualMouse_report(JNIEnv *e, jclass c, jint fd,
        jint dx, jint dy, jint wheel, jint hwheel, jint key, jint down) {
    int r = 0;
    if (dx) r |= emit(fd, EV_REL, REL_X, dx);
    if (dy) r |= emit(fd, EV_REL, REL_Y, dy);
    if (wheel) r |= emit(fd, EV_REL, REL_WHEEL, wheel);
    if (hwheel) r |= emit(fd, EV_REL, REL_HWHEEL, hwheel);
    if (key) r |= emit(fd, EV_KEY, key, down);
    r |= emit(fd, EV_SYN, SYN_REPORT, 0);
    return r;
}

// Scroll as if the pointer stood (dx, dy) further in, then put it back, in ONE write: the input
// reader then takes both reports in the same batch and the pointer is never drawn at the inner spot.
JNIEXPORT jint JNICALL Java_net_tvcast_receiver_VirtualMouse_scrollAt(JNIEnv *e, jclass c, jint fd,
        jint dx, jint dy, jint wheel, jint hwheel) {
    struct input_event ev[8];
    int n = 0;
    memset(ev, 0, sizeof ev);
#define PUT(t, k, v) do { ev[n].type = (t); ev[n].code = (k); ev[n].value = (v); n++; } while (0)
    if (dx) PUT(EV_REL, REL_X, dx);
    if (dy) PUT(EV_REL, REL_Y, dy);
    if (wheel) PUT(EV_REL, REL_WHEEL, wheel);
    if (hwheel) PUT(EV_REL, REL_HWHEEL, hwheel);
    PUT(EV_SYN, SYN_REPORT, 0);
    if (dx) PUT(EV_REL, REL_X, -dx * 3);
    if (dy) PUT(EV_REL, REL_Y, -dy * 3);
    PUT(EV_SYN, SYN_REPORT, 0);
#undef PUT
    ssize_t want = n * (ssize_t) sizeof ev[0];
    return write(fd, ev, want) == want ? 0 : -1;
}
#endif
