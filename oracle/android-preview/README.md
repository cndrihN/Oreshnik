# Oreshnik Oracle Android browser preview

This service mirrors the **existing Redroid Android 16 device** on the Oracle VM. It does not create another emulator or install another Android runtime.

## What it provides

- Live Android screen streaming through scrcpy 4.0.
- Browser-based touch, mouse and keyboard input through noVNC.
- A password-protected VNC session.
- Automatic reconnect if the Android container or scrcpy process restarts.
- A loopback-only listener; neither ADB nor the preview web port is published to the public network.

The container uses its own ADB server on loopback port 5038 to reach Redroid at `127.0.0.1:5555`. It receives only the existing SSH deployment user's ADB key as a read-only mount. It does not mount Android data, provider credentials, or the host ADB server socket.

## Open the preview securely

Create an SSH local port forward from your computer to the Oracle VM:

```bash
ssh -N -L 6081:127.0.0.1:6081 -p <SSH_PORT> <SSH_USER>@<ORACLE_VM_HOST>
```

Keep that SSH session open, then open this address in your browser:

```text
http://127.0.0.1:6081/
```

When noVNC asks for a password, retrieve the VM-local VNC password through your authenticated SSH session:

```bash
ssh -p <SSH_PORT> <SSH_USER>@<ORACLE_VM_HOST> \
  'sudo cat /opt/oreshnik/android-preview/access-password'
```

The password file is owned by the SSH deployment account and has mode `0600`. The password is generated on the VM and is not written to GitHub Actions logs or this repository.

## Service management (on the Oracle VM)

```bash
sudo docker ps --filter name=oreshnik-android-preview
sudo docker logs --tail 100 oreshnik-android-preview
sudo docker restart oreshnik-android-preview
sudo docker stop oreshnik-android-preview
```

The container uses Docker's `unless-stopped` restart policy. To start it again after stopping:

```bash
sudo docker start oreshnik-android-preview
```

## Security boundaries

- The noVNC gateway binds to `127.0.0.1:6081` and the VNC server binds to loopback.
- No Docker port mapping is created; port 6081 is not exposed publicly.
- The viewer requires VNC authentication and an authenticated SSH tunnel.
- The Android ADB port remains on the existing loopback-only Redroid mapping.
- Do not add a public firewall rule for ports 5555, 5900, 5901 or 6081. A future public browser endpoint would need HTTPS and an independent authenticated reverse proxy.
