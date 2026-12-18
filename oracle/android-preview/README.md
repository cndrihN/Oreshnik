# Oreshnik Oracle Android browser preview

This service mirrors the **existing Redroid Android 16 device** on the Oracle VM. It does not create another emulator or install another Android runtime.

## What it provides

- Live Android screen streaming through the native ARM64 Debian scrcpy client (3.3.4) and its matching upstream Android server.
- Browser-based touch, mouse and keyboard input through noVNC.
- Two independent authentication layers: HTTP Basic authentication for the browser page/WebSocket and VNC authentication for device control.
- Automatic reconnect if the Android container or scrcpy process restarts.
- A public HTTPS address through a Cloudflare Quick Tunnel. No inbound Oracle firewall rule or public ADB/VNC port is required.

## Open the preview from any PC browser

After the **Oreshnik Oracle Android Web Preview** GitHub Actions workflow succeeds, open the HTTPS address shown in the workflow run summary.

The browser will prompt for HTTP Basic credentials:

- Username: `oreshnik`
- Password: retrieve the VM-generated browser password through your SSH account:

```bash
ssh -p <SSH_PORT> <SSH_USER>@<ORACLE_VM_HOST> \
  'sudo cat /opt/oreshnik/android-preview/browser-password'
```

After the page opens, noVNC asks for the separate VNC device-control password:

```bash
ssh -p <SSH_PORT> <SSH_USER>@<ORACLE_VM_HOST> \
  'sudo cat /opt/oreshnik/android-preview/access-password'
```

These passwords are generated on the Oracle VM, stored with mode `0600`, and never written to the repository or GitHub Actions logs.

## Service management (on the Oracle VM)

```bash
sudo docker ps --filter name=oreshnik-android-preview
sudo docker logs --tail 100 oreshnik-android-preview
sudo docker logs --tail 100 oreshnik-android-preview-https
sudo docker restart oreshnik-android-preview
sudo docker restart oreshnik-android-preview-https
sudo cat /opt/oreshnik/android-preview/public-url
sudo docker stop oreshnik-android-preview-https
```

Both containers use Docker's `unless-stopped` restart policy. The Cloudflare Quick Tunnel hostname is temporary; it changes if that tunnel container is recreated or restarted. The currently issued URL is written to `/opt/oreshnik/android-preview/public-url`.

## Security boundaries

- The Cloudflare tunnel makes an outbound encrypted connection from the VM and serves the preview over HTTPS.
- The browser reverse proxy and VNC server bind to loopback only; the browser reverse proxy challenges every page and WebSocket request for HTTP Basic credentials.
- The VNC session also requires its own password before control is granted.
- No inbound Docker port mapping is created. The Oracle firewall does not need ports 5555, 5900, 5901, 6081 or 6082 opened.
- The Android ADB endpoint remains loopback-only.
- The repository is public, so do not treat the random tunnel URL as a secret. HTTP Basic and VNC authentication are both enforced independently.
- A stable branded address such as `https://android-preview.example.com` requires a domain and a configured named Cloudflare Tunnel; the Quick Tunnel is the temporary no-domain option.
