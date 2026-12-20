# Embedded Android X11 desktop

Oreshnik's primary Ubuntu desktop display is the embedded Java X11 server in the `:xserver` Gradle module. The server is hosted by an Android `ScreenView`, binds to loopback, and requires a per-session 128-bit `MIT-MAGIC-COOKIE-1` credential.

The module vendors [nwrkbiz/android-xserver](https://github.com/nwrkbiz/android-xserver), upstream commit `51e907880d4295ee3c381a593c738ca365c066fb`. Its upstream MIT license is preserved under `third_party/android-xserver/LICENSE`. Oreshnik's changes bind the TCP listener to `127.0.0.1`, enforce cookie authentication, and consolidate cursor glyph resources.

## Independent native X11 fallback

When the embedded server cannot host the Ubuntu desktop, Oreshnik offers **XServer XSDL** (Android package `x.org.server`) as an independent X.Org server. It is a separate Android app and must be installed from Google Play. Oreshnik starts it, waits for its local display listener on `127.0.0.1:6000`, then starts XFCE inside Ubuntu with `DISPLAY=127.0.0.1:0`.

This fallback uses X11 directly. It does not use TigerVNC, VNC/RFB, noVNC, websockify, or a browser-based remote desktop. XSDL is not bundled into Oreshnik. The XSDL application's graphics capabilities differ from the embedded backend; its published limitations include no hardware-accelerated OpenGL and no XRANDR support.

## Validation

The Android instrumentation suite validates the embedded display's cookie authentication, visible Android surface, XFCE startup and GUI application windows. An XSDL fallback session additionally requires XServer XSDL to be installed and its Android display Activity to remain open while Ubuntu connects. A successful Android build alone is not proof that either desktop backend works on the target device.
