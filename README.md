# Hoppla for Android (prototype)

*Hop into PSI from your phone.* The Android sibling of [Hoppla](https://github.com/swissfel/hoppla):
it logs in to the `hopx.psi.ch` gateway (password + MFA), keeps the required interactive "setup
connection" open, logs in to a cluster you have access to (default: Ra) through it, and lets you
browse PSI-internal pages in a built-in **PSI browser**.

> **Unofficial prototype, use at your own risk.** Not a PSI IT service; no warranty or support
> (see [LICENSE](LICENSE), MIT). It does not bypass any access rule: you need a PSI account, MFA and
> access rights to the cluster. hopx blocks your address for a while after failed or frequent logins.

## Install

1. On the phone, download **hoppla-android.apk** from the [releases page](https://github.com/swissfel/hoppla-android/releases) (newest first; while the repository is private, log in to GitHub first).
2. Open it. Android asks to allow installing apps from this source (your browser or file manager): allow it once.
3. Open **Hoppla**, enter your PSI user name, tap **Connect**, and answer the login dialogs:
   PSI password, then approve the MFA request (or type the code), then your password for the cluster.
   Typos are fine: each login allows 3 tries. Tick **Remember password on this phone** to skip the
   password next time (stored encrypted with the Android Keystore; *Forget saved passwords* removes them).
   MFA codes are never stored. After a failed login, *Connect* shows a short countdown, because hopx
   blocks addresses that log in too often.
4. When it shows **Connected**, tap **Open PSI browser**, or switch on **Use in all browsers** to open
   PSI pages in Chrome, Edge and other browsers (Android 10+; only PSI addresses go through the tunnel;
   Android asks once to allow Hoppla as a VPN).

**Home screen:** *Add launcher* puts icons on your home screen: *connect*, the *PSI browser*, or a single
page (e.g. a Jupyter address) in the PSI browser or in your own browser. Tapping one logs in first if needed.
Long-press the Hoppla icon for quick actions. Hoppla asks for each launcher's name before adding it, and
*Rename launchers* changes the name of one already on the home screen (most home screens cannot do that themselves).

If a page does not load, the PSI browser says why. A page that is "not available" may not exist under that
name inside PSI, or the service may be off; for internal certificates it asks whether to continue.

While connected, a notification keeps the connection alive (with a *Disconnect* button). *Disconnect* takes
effect at once, also when the network has changed meanwhile; the VPN part of *Use in all browsers* (key
symbol) always ends with the connection. Other apps can
use the HTTP proxy `127.0.0.1:8080` or the SOCKS5 proxy `127.0.0.1:1080` if they offer proxy settings.

**Port forwards** (optional): a web service that only listens on the host itself (`localhost`) is not
reachable through the proxies. *Port forwards* makes it a port on the phone: `8888 -> localhost:8888` opens
port 8888 on the phone to port 8888 of the last host in *Cluster* (`localhost` is that host; any other name
is resolved there too). Open it as `http://localhost:8888` in any browser, also without *Use in all browsers*;
web apps can be installed from there like from any secure page. Several: separate with commas.

**Route**: *Automatic* (default) first checks whether the first host in *Cluster* answers directly, for
example when the phone is on the PSI network, and then skips the gateway: no MFA, and no login that counts
against the gateway's limits. Otherwise it goes through the gateway as usual. *Gateway* or *Direct* fixes
the choice. The status shows which route was taken.

**Command on connect** (optional): a command run on the last host in *Cluster* once connected, e.g. a
script that starts the service a port forward leads to. It runs with a terminal, its output appears in
Hoppla's log, and it is stopped when you disconnect (like closing an ssh window). When it prints a link to
one of its own ports (`http://localhost:8888/...`, `http://web2.psi.ch:8097/...` or `http://0.0.0.0:8097/...`
— Hoppla asks the host what it calls itself), Hoppla shows an *Open* button for it and, with *Open links
from the command by themselves*, opens it in your browser. Many servers print their address twice, first
without and then with a login token: Hoppla takes the one with the token and waits two seconds for it
before opening; colours and other terminal escapes around the link are taken out, and a line the terminal
broke is put together again. If the link points to a port that is not in *Port forwards* (e.g. Jupyter took
8889 because 8888 was busy), Hoppla forwards that port by itself. A launcher for such a page
waits until the link has appeared, i.e. until the service is up.

Programs that open their page themselves instead of printing it (`jupyter lab`, `eco jupyterlab`, anything
calling Python's `webbrowser` or `xdg-open`) would open it in a browser on the host, where nobody sees it.
Hoppla therefore puts a browser stand-in in front of the command (`BROWSER` and an `xdg-open` of its own in
a temporary directory, removed on disconnect): what such a program wants to open — the address with the
token, the notebook, or the small page Jupyter writes and forwards from — becomes the link to open here.
If the Hoppla screen is not in front when the link appears (the command may need a minute to start),
Android does not let it open a browser, so it offers the page in a notification instead.

## Status

Prototype. Working: login flow (also against the simulated hopx), the setup connection, cluster login
through it, the in-app browser via HTTP proxy (CONNECT for https), SOCKS5 for other apps, pause between
login attempts, remembered passwords, 3 tries per login, home-screen launchers, "Use in all browsers"
(Android 10+), port forwards, a command on connect, a direct route inside the network. Not yet: Firefox (it ignores Android's proxy setting), saved cluster SSH keys.

## Development

```
./gradlew :app:assembleRelease          # APK in app/build/outputs/apk/release/
```
Needs JDK 17 and the Android SDK (platform 35). `core/` is plain Kotlin (no Android) with the tunnel,
proxies and rate limit; its tests run against the desktop project's simulated hopx:

```
(cd ../hoppla && python tools/fake_hopx.py &)       # needs paramiko
./gradlew :core:test -Dhoppla.fakeHop=127.0.0.1:2022
```

`.github/workflows/build.yml` runs these tests and builds the APK on every push. To release, raise
`versionName` (and `versionCode`) in `app/build.gradle.kts` and push to `main`: the workflow creates the
tag `vX.Y.Z` and the release itself. Pushing a `v*` tag by hand works too. Releases are signed with the
key in the repository secrets so updates install over older versions.

## License

MIT, see [LICENSE](LICENSE). Provided as is, without warranty or support; use at your own risk.
