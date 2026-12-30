# SnadWorm Burrow

**A private network that stitches your own devices together — no account, no company server, no subscription.**

Burrow lets your PCs, phones and little home servers talk to each other directly and privately, the way they could if they were all plugged into the same router — even when they're in different places. It's the same idea as Tailscale or Nebula, but it's self-contained: one small program, written from scratch in Go using only the standard library, with nothing phoning home to anyone.

---

## What problem does it solve?

Say you have a media server, a desktop, and a phone. You want the phone to open the media server from anywhere, send a file to the desktop, and maybe route its browsing through your home internet — without opening ports on your router, without a cloud account, and without trusting a third party to sit in the middle. Burrow does that. Every device runs the same program and they find each other, prove who they are with keys, and talk over encrypted connections.

Nobody else can read the traffic, and there is no central service that could be shut down, mine your data, or lock you out. The only thing that holds your network together is a device of **yours** that stays on.

---

## The pieces (and their names)

Burrow uses its own small vocabulary (the project's theme is *Dune*):

- **Thumper** — the device you leave switched on to connect everyone (a desktop, a Raspberry Pi, a home server). It keeps the member list and lets new devices in. You can run **two or more** Thumpers so that if one dies, the network keeps going; they sync with each other and a *backup* can be promoted to take over.
- **Soundworm** — a device that shares something outward: its **internet connection** (an exit, like a VPN out) and/or **ad‑blocking DNS**. Any device can be a Soundworm, a Thumper can be one too, and the exit and the ad‑blocker can be two different devices.
- **Service** — an app running on one device (a media server on port 8096, an LM Studio API on 1234, anything) that the others open at a web address like `https://movies.snadworm12345.scales`.
- **Owner code** — a long code shown **once**, on paper, when you first start a network. It is the root of trust: only it can appoint or remove Thumpers, and it also unlocks the recovery file. No device ever stores it.
- **Guest** — a device let in for a set number of days; its access expires on its own.

The `.scales` addresses look like `https://(service).snadworm(5 digits).scales`. The five digits are just your network's name, not a password.

---

## How it works (and why it's private)

- **Identity is a key, not a password.** Every device makes an Ed25519 key the first time it runs. Connections are **TLS 1.3 where both sides prove their key** — the certificate carries nothing but the key, and who a key belongs to lives in the signed member list. A device the owner never approved simply can't talk to the others.
- **Joining can't be faked.** When a new device joins, both screens show the same short **code**. Each side commits to a random number before seeing the other's, so the code can't be steered — if someone were sitting in the middle swapping keys, the two codes would differ and you'd tap *No*. (This is tested, and was verified live between two real devices.)
- **The member list is signed and tamper-proof.** Every change (who's in, which services exist, who has which role) is time‑stamped and signed by the Thumper that made it. A removal is remembered, so an old copy of the list can't resurrect a kicked‑out device. Roles (Thumper/backup) are signed with the **owner code**, so even a *stolen* Thumper can't appoint itself more power or un‑remove itself once the owner revokes it.
- **Reaching devices without port forwarding.** Devices behind the same Thumper are introduced to each other; when two can't connect directly, the Thumper relays the (still end‑to‑end encrypted) stream. For access from *outside* your home, Burrow accepts a public name that forwards to the Thumper — e.g. a Tailscale Funnel address — so you never have to open a port on your router.
- **The exit is honest about failure.** If the Soundworm you route through stops working, Burrow **pauses and asks you** — it never silently falls back to your real connection or switches to another exit behind your back.

Nothing in Burrow is trusted just because it *claims* to be part of your network; every message is checked against the signed list, and connections that lose their right to exist are cut immediately.

---

## Install

The built programs are in `dist/` after you run the build (see below). Pre‑built downloads are attached to the GitHub **Releases** page.

**Windows** — in PowerShell from this folder:

    .\dist\burrow.exe -install

It appears in the Start menu and starts with Windows. Sign in with your **Windows password** (a PIN won't work). To remove it, stop Burrow under Settings, then use Windows Settings → Apps.

**Linux** with systemd (`burrow-linux`, or `burrow-linux-arm64` for a Raspberry Pi):

    sudo ./burrow-linux -install -login YOUR-NAME

Add `-podman` to run it as you, so the Podman page shows your own containers. Remove it with `sudo burrow -uninstall`. With no screen, open the page from another PC using the `ssh` line the installer prints.

**Android 10+** — copy `burrow.apk` to the phone and open it. Under Settings, *"Keep running"* uses Android's VPN mode (so phone apps can reach services, the exit and the ad‑blocker). Only one VPN app runs at a time, so Tailscale switches off while it's on.

**Mac** (`burrow-mac`, or `burrow-mac-intel`) — `./burrow-mac -install`. It builds but has never been run on a real Mac.

**iPhone** — there is no app. Building one would need a Mac, Xcode and an Apple developer account.

## First steps

1. On the device that's always on, choose **"Make this device a Thumper"**. Write the owner code on paper.
2. Turn on connection mode there. On the other device choose **"Look on this Wi‑Fi"** or type the Thumper's address.
3. Check that **both screens show the same code**, then accept.
4. Make a **recovery file** under Settings and keep it on a different device.

The first time, Windows Firewall will ask about Burrow — allow it on **private** networks only.

## Away from home, without port forwarding

Give the Thumper a public name that forwards to it. Tailscale Funnel can do this:

    tailscale funnel --bg --tcp=443 tcp://127.0.0.1:47800

Then add `YOUR-PC.YOUR-TAILNET.ts.net:443` after the home address under Settings → Address. Undo it with `tailscale funnel --tcp=443 off`.

## Building

    python build.py 5

Needs Go; for the Android app also the Android SDK and a Java compiler. The number is the Android version and must go up with each release. The build creates `android/burrow.keystore` and `android/burrow.keystore.password` the first time — **keep them and never publish them**; phones only accept updates signed with that key. (They are git‑ignored in this repo for exactly that reason.)

Run the tests with:

    go test ./...

## Security status — please read

Burrow is **personal software, not audited by anyone outside this project.** The cryptography underneath is Go's standard TLS 1.3 and Ed25519, and the protocol has an automated test suite including adversarial "outsider" tests (an uninvited device is refused at every entry point, verified against the real binary). But that is not the same as a professional security review. **Don't rely on it for anything where a break would really hurt you** — keep a trusted tool like Tailscale for that. Use Burrow because you want to own the whole thing and depend on no outside service.

## License

MIT — see [LICENSE](LICENSE).
