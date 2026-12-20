# Embedded Android X11 server

This module vendors the Java X11 server from [nwrkbiz/android-xserver](https://github.com/nwrkbiz/android-xserver), upstream commit `51e907880d4295ee3c381a593c738ca365c066fb`.

The upstream MIT license is preserved in this directory. Oreshnik modifications bind the X11 listener to loopback and require a per-session 128-bit `MIT-MAGIC-COOKIE-1` credential. Cursor glyph resource references were consolidated to the left-pointer asset to keep the embedded module compact.

This server implements a limited X11 extension set. It is an experimental native-display backend; XFCE compatibility, resizing, clipboard behavior and interactive use must be validated on Android before it replaces the existing VNC/noVNC fallback.
