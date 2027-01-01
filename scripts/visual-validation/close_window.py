#!/usr/bin/env python3
"""Send the normal window-close request on the visual runner's private, WM-less Xvfb."""
import ctypes as c
import os
import re
import subprocess


def close_minecraft():
    if not re.fullmatch(r":\d+", os.environ["DISPLAY"]):
        raise RuntimeError("Expected the visual runner's local display")
    tree = subprocess.check_output(["xwininfo", "-root", "-tree"], text=True)
    matches = re.findall(r'^\s*(0x[0-9a-f]+) "Minecraft[^"\n]*1\.20\.1[^"\n]*".*1280x720', tree, re.M)
    if not matches:
        return  # Alt+F4 already worked; the runner still verifies exit.
    if len(matches) != 1:
        raise RuntimeError("Ambiguous Minecraft window")
    x = c.CDLL("libX11.so.6")
    x.XOpenDisplay.restype = c.c_void_p
    display = c.c_void_p(x.XOpenDisplay(None))
    if not display.value:
        raise RuntimeError("Could not open the fixture display")
    try:
        # XClientMessageEvent sits in a union of 24 longs on Linux/X11.
        class Message(c.Structure):
            _fields_ = [("type", c.c_int), ("serial", c.c_ulong), ("send_event", c.c_int),
                        ("display", c.c_void_p), ("window", c.c_ulong), ("message_type", c.c_ulong),
                        ("format", c.c_int), ("data", c.c_long * 5), ("padding", c.c_long * 14)]
        event = Message(type=33, display=display, window=int(matches[0], 16), format=32)
        x.XInternAtom.restype = c.c_ulong
        event.message_type = x.XInternAtom(display, b"WM_PROTOCOLS", 1)
        event.data[0] = x.XInternAtom(display, b"WM_DELETE_WINDOW", 1)
        if not event.message_type or not event.data[0] or not x.XSendEvent(
                display, c.c_ulong(event.window), 0, c.c_long(0), c.byref(event)):
            raise RuntimeError("Could not request a normal Minecraft shutdown")
        x.XSync(display, 0)
    finally:
        x.XCloseDisplay(display)


if __name__ == "__main__":
    close_minecraft()
