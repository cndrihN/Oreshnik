# Oreshnik Oracle Android browser preview

This service mirrors the **existing Redroid Android 16 device** on the Oracle VM. It does not create another emulator or install another Android runtime.

## What it provides

- Live Android screen streaming through scrcpy 4.0.
- Browser-based touch, mouse and keyboard input through noVNC.
- VNC-password-protected sessions.
- Automatic reconnect if the Android container or scrcpy process restarts.
- A public HTTPS address through a Cloudflare Quick Tunnel. No inbound Oracle firewall rule or public ADB/VNC port is required.

## Open the preview from any PC browser

After the **Oreshnik Oracle Android Web Preview** GitHub Actions workflow succeeds, open the HTTPS address shown in the workflow's run summary. The address uses a random `trycloudflare.com` hostname and is recreated when the tunnel container is redeployed or restarted.

The noVNC page automatically connects to the Android display. When it asks for a password, retrieve the VM-local VNC password through your authenticated SSH account:

```bash
ssh -p <SSH_PORT> <SSH_USER>@<ORACLE_VM_HOST> \
  'sudo cat /opt/oreshnik/android-preview/access-password'
```

Enter the returned password into the noVNC prompt. The password is generated on the VM, stored with mode `0600`, and never printed to GitHub Actions logs or saved in this repository.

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
- The noVNC gateway binds to `127.0.0.1:6081`; the VNC server binds to loopback and requires VNC authentication.
- No inbound Docker port mapping is created. The Oracle firewall does not need ports 5555, 5900, 5901 or 6081 opened.
- The Android ADB endpoint remains loopback-only.
- Treat the random HTTPS URL as private and do not share it publicly. The VNC password is still required to control the emulator.
- A stable branded address such as `https://android-preview.example.com` requires a domain and a configured named Cloudflare Tunnel; the Quick Tunnel is the temporary no-domain option.
