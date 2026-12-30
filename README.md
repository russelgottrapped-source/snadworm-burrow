# SnadWorm Burrow

A private network for your own devices, without an account or a company in the middle.

- **Thumper**: the device that stays on and connects the others.
- **Soundworm**: a device that shares its internet with the others.
- **Service**: an app on one of your devices, at an address like `https://films.snadworm12345.scales`.

The finished programs are in `dist`.

## Install

**Windows**, in PowerShell from this folder:

    .\dist\burrow.exe -install

Burrow appears in the Start menu and starts with Windows. Sign in with your Windows password (a PIN does not work).
To remove it, stop Burrow under Settings, then use Windows Settings, Apps.

**Linux** with systemd (`burrow-linux`, or `burrow-linux-arm64` for a Raspberry Pi):

    sudo ./burrow-linux -install -login YOUR-NAME

Add `-podman` to run it as you, so the Podman page shows your own containers. To remove it: `sudo burrow -uninstall`.
Without a screen, open the page from another PC with the `ssh` line that the installer prints.

**Android 10 or newer**: copy `burrow.apk` to the phone and open it. Under Settings, "Keep running" uses Android's VPN mode.
Only one VPN app can run at a time, so Tailscale switches off meanwhile.

**Mac** (`burrow-mac`, or `burrow-mac-intel`): `./burrow-mac -install`. It builds, but has never run on a real Mac.

**iPhone**: there is no app. Building one needs a Mac, Xcode and an Apple developer account.

## First steps

1. On the device that is always on, choose "Make this device a Thumper". Write the owner code on paper.
2. Turn on connection mode there. On the other device choose "Look on this Wi-Fi" or type the address.
3. Check that both screens show the same code.
4. Make a recovery file under Settings, and keep it on another device.

The first time, Windows Firewall asks about Burrow. Allow it on private networks only.

## Away from home, without port forwarding

The Thumper needs a public name that passes connections on to it. Tailscale Funnel can do that. On the Thumper:

    tailscale funnel --bg --tcp=443 tcp://127.0.0.1:47800

Then add `YOUR-PC.YOUR-TAILNET.ts.net:443` after the home address, under Settings, Address.
This makes Burrow's door reachable from the whole internet. It only opens for devices you let in, but nobody outside this
project has checked that. The Funnel route itself has not been tried yet. To undo it: `tailscale funnel --tcp=443 off`.

## Limits

- Burrow carries services, files, and the web traffic of browsers and apps that use its proxy. It is not a full tunnel for everything.
- A linked network depends on one Thumper on each side, and other programs on that Thumper can reach the shared services too.
- On Windows, containers inside WSL stop when WSL does.
- The security has only been tested by its maker. Keep Tailscale for anything important.

## Building

    python build.py 5

The number is the Android version and must go up with each release. Keep `android/burrow.keystore` and
`android/burrow.keystore.password`, and never publish them: phones only accept updates signed with that key.

Tests: `go test .`
